"""Điều phối tuần tự. Một chủ ghi state, một worker CLI, một đường GitHub."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import datetime as dt
import json
import os
from pathlib import Path
import queue
import subprocess as sp
import tempfile
import threading
import time
import uuid

import adapters
from device import Device
from owned import TreeBusy
from remote import Github, apply_poll, report
from workspace import Workspace, atomic, load, iso, now


class Busy(RuntimeError):
    pass


@contextmanager
def owner(path):
    """Khóa kernel tự nhả khi tiến trình chết, cộng khóa tương thích V1 khi giữ cây Git."""
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a+b") as f:
        try:
            if os.name == "nt":
                import msvcrt
                f.seek(0)
                msvcrt.locking(f.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as ex:
            raise Busy from ex
        yield


@contextmanager
def working_lock(root):
    path = root / "lock"
    token = uuid.uuid4().hex
    tmp = root / (token + ".lock")
    prev = load(path, {})
    if path.exists():
        # Chỉ thu hồi khóa V2 dưới owner() sau khi Job cũ bị đóng. Không đoán khóa V1.
        if prev.get("v2") and not alive(prev["pid"]):
            path.rename(root / ("stale-" + token))
        else:
            raise Busy
    atomic(tmp, dict(pid=os.getpid(), since=iso(now()), v2=token))
    try:
        try:
            os.link(tmp, path)
        except FileExistsError as ex:
            raise Busy from ex
        yield
    finally:
        if load(path, {}).get("v2") == token:
            path.unlink()
        tmp.unlink(missing_ok=True)


def alive(pid):
    if os.name == "nt":
        from owned import open_sync, wait_handle, close, ct
        handle = open_sync(0x100000, False, pid)
        if not handle:
            return ct.get_last_error() != 87  # access denied vẫn coi như đang bận
        try:
            return wait_handle(handle, 0) != 0
        finally:
            close(handle)
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False


def other(a):
    return "claude" if a == "codex" else "codex"


def initial(w):
    old = load(w.v1 / "state.json", {})
    bridge = load(w.v1 / "bridge.json", {})
    gate = old.get("gate") or w.cfg["initial_gate"]
    remote = bridge.get("gate") or {}
    local_time = dt.datetime.fromisoformat(gate["since"]).timestamp() if gate.get("since") else 0
    if remote.get("since", 0) > local_time:
        gate = remote
    tasks = {}
    for n, t in bridge.get("tasks", {}).items():
        tasks[n] = dict(number=int(n), status=t["status"], stop=bool(t.get("stop")),
                        cycles=t.get("cycles", 0), visible=False, no_code=t.get("no_code", False))
    agents = {}
    for a in adapters.AGENTS:
        until = old.get("cooldown_until", {}).get(a)
        runs = [dt.datetime.fromisoformat(r["start"]).timestamp() for r in old.get("runs", [])
                if r["agent"] == a and r.get("kind", "run") == "run"]
        agents[a] = dict(until=dt.datetime.fromisoformat(until).timestamp() if until else 0, runs=runs)
    return dict(tasks=tasks, audit={str(i): "v1" for i in bridge.get("seen_comments", [])},
                agents=agents, gate=gate["state"], paused=bool(bridge.get("paused")),
                phase="idle", next=old.get("current_agent") or "codex", active=None, online=False)


def record(s, agent, result, info, cfg, clock):
    q = s["agents"][agent]
    if info:
        q["info"] = info
    if result == "pong":
        q["until"] = 0
        q["error"] = ""
        return
    if result in ("done", "blocked", "continue"):
        q.update(errors=0, until=0, error="")
        return
    n = min(q.get("errors", 0) + 1, 8)
    if result == "quota":
        # Chỉ dùng reset của chính lỗi lần này. Không suy ra hạn mức của AI kia.
        retry = info.get("reset", 0)
        if retry <= clock:
            retry = clock + min(6 * 3600, cfg["default_cooldown_min"] * 60 * 2 ** (n - 1))
        q.update(info=info, window=0)
    else:
        delay = 60 if result == "transient" else 300
        if result == "permission":
            delay = cfg["error_cooldown_min"] * 60
        retry = clock + min(3600, delay * 2 ** (n - 1))
    q.update(until=retry, error=result, errors=n)
    s.update(next=other(agent), switch_reason=result)


def choices(s, cfg, clock):
    a = s["next"]
    requested = s.get("switch")
    if requested:
        a = other(s.get("agent") or a)
        s.update(next=a, switch=False, switch_reason="switch")
    first = s["agents"][a]
    boundary = max(1, cfg["run_timeout_min"] - 15) * 60
    if not requested and first.get("window") and clock - first["window"] >= boundary:
        first["window"] = 0
        a = other(a)
        s.update(next=a, switch_reason="boundary")
    out = []
    for name in (a, other(a)):
        q = s["agents"][name]
        if q.get("window") and clock - q["window"] >= boundary:
            q["window"] = 0
        today = dt.date.fromtimestamp(clock)
        q["runs"] = [r for r in q["runs"] if dt.date.fromtimestamp(r) >= today]
        cap = cfg["max_runs_per_day"].get(name)
        if cap and len(q["runs"]) >= cap:
            q.update(error="cap", until=max(q["until"], dt.datetime.combine(
                today + dt.timedelta(days=1), dt.time()).timestamp()))
        if q["until"] <= clock:
            out.append(name)
    return out


def eligible(s, t):
    return (t.get("visible") and not t.get("stop") and not s.get("paused") and
            (s["gate"] in ("open", "develop") or t["no_code"]))


class Controller:
    def __init__(self, w, gh=None):
        self.w = w
        self.cfg = w.cfg
        self.gh = gh or Github(self.cfg["bridge"]["repo"], w.home)
        self.path = w.home / "control.json"
        self.s = load(self.path, None) or initial(w)
        self.s["online"] = False
        self.signals = queue.SimpleQueue()
        self.pool = ThreadPoolExecutor(2)
        self.net = None
        self.poll_at = self.beat_at = 0
        self.failures = 0
        self.tools = []
        self.cancel = threading.Event()

    def save(self):
        atomic(self.path, self.s)

    def beat(self, force=False):
        if force or time.monotonic() >= self.beat_at:
            self.beat_at = time.monotonic() + 10
            atomic(self.w.home / "LIVE.md", report(self.s, time.time()))

    def event(self, kind, tool=""):
        s = self.s
        if kind == "progress":
            s["progress"] = time.time()
            return
        if tool:
            if kind == "start":
                self.tools.append(tool)
            elif tool in self.tools:
                self.tools.remove(tool)
            s["tool"] = self.tools[-1] if self.tools else ""
            if tool in ("build", "test"):
                s[tool] = kind
        line = dict(time=iso(now()), event=kind, tool=tool, agent=s.get("agent"), issue=s.get("issue"),
                    phase=s["phase"], reason=s.get("reason"), next=s["next"])
        with (self.w.home / "events.jsonl").open("a", encoding="utf-8") as f:
            f.write(json.dumps(line) + "\n")
        self.beat(True)

    def phase(self, phase, reason="", n=None):
        s = self.s
        if n:
            s["issue"] = str(n)
        if (phase, reason) != (s["phase"], s.get("reason")) or n:
            s.update(phase=phase, reason=reason)
            if s.get("issue") in s["tasks"]:
                s["tasks"][s["issue"]]["notify"] = True
            self.save()
            self.event("phase")

    def network(self, force=False):
        s = self.s
        if self.net:
            future, n, status = self.net
            if not future.done():
                return
            self.net = None
            try:
                result = future.result()
                if n is None:
                    seen = set(s["audit"])
                    apply_poll(s, *result)
                    with (self.w.home / "audit.jsonl").open("a", encoding="utf-8") as f:
                        for cid in sorted(set(s["audit"]) - seen, key=int):
                            issue, cmd, at = s["audit"][cid]
                            f.write(json.dumps(dict(comment=int(cid), issue=issue, command=cmd, time=iso(
                                dt.datetime.fromtimestamp(at).astimezone()), state=s["tasks"][str(issue)]["status"],
                                paused=bool(s.get("paused")), gate=s["gate"])) + "\n")
                    s.update(online=True, last_poll=time.time())
                    self.failures = 0
                    self.poll_at = time.monotonic() + 45
                else:
                    s["tasks"][n].update(doc=result, sent=time.time(), published=status)
            except (OSError, sp.TimeoutExpired, ValueError, KeyError, TypeError):
                if n:
                    s["tasks"][n]["notify"] = True
                self.failures = min(5, self.failures + 1)
                self.poll_at = time.monotonic() + min(300, 15 * 2 ** self.failures)
                s["online"] = False
                self.event("offline")
            self.save()
        if force or time.monotonic() >= self.poll_at:
            self.net = (self.pool.submit(self.gh.poll), None, None)
        elif s["online"]:
            for n, t in s["tasks"].items():
                if not t.get("visible"):
                    continue
                live = t.get("live_until", 0) > time.time()
                due = time.time() - t.get("sent", 0) > (60 if live else 180)
                if t.get("notify") or (due and (live or n == s.get("issue"))):
                    status = t["status"]
                    label = status if t.get("published") != status else None
                    body = report(s, time.time()) + f"\n\nIssue #{int(n)} · **{status}**"
                    self.net = (self.pool.submit(self.gh.publish, n, t.get("doc"), body, label), n, status)
                    t["notify"] = False
                    break

    def pulse(self):
        while not self.signals.empty():
            self.event(*self.signals.get())
        self.beat()
        self.network()

    def sync(self):
        # Kiểm lại lệnh trước khi khởi chạy, kể cả khi chưa đến kỳ đọc tiếp.
        while self.net:
            self.pulse()
            time.sleep(.1)
        if not self.s["online"] and time.monotonic() < self.poll_at:
            return False
        self.network(force=True)
        while self.net:
            self.pulse()
            time.sleep(.1)
        return self.s["online"]

    def wait(self, fn, *args):
        future = self.pool.submit(fn, *args)
        try:
            while not future.done():
                self.pulse()
                time.sleep(.2)
            self.pulse()
        except BaseException:
            # Giữ khóa Git đến khi worker dừng cả cây, kể cả khi ghi nhịp tim lỗi.
            self.cancel.set()
            future.result()
            raise
        return future.result()

    def run_cli(self, a, cwd, prompt, seconds, probe=False):
        self.tools.clear()
        def emit(kind, tool):
            self.signals.put((kind, tool))
        result, info = self.wait(adapters.run, a, cwd, self.cfg, prompt, seconds, emit, probe,
                                 self.s.get("no_code", False), self.cancel)
        self.s["tool"] = ""
        record(self.s, a, result, info, self.cfg, time.time())
        self.save()
        return result

    def draining(self):
        return (self.w.home / "drain").exists()

    def recover(self):
        s = self.s
        if s.get("unsafe"):
            self.phase("blocked", "policy")
            return
        if s.get("active"):
            self.finish("interrupted")
            self.phase("recovered", "restart")

    def finish(self, outcome):
        s = self.s
        n = s["active"]
        t = s["tasks"][n]
        self.phase("checkpoint", outcome, n)
        safe, names = self.w.checkpoint(s, outcome)
        if not safe or self.w.violations(s["before"]["main"]):
            t.update(unsafe=True, status="blocked")
            s.update(unsafe=True, paused=True)
            outcome = "policy"
        elif t.get("stop") or outcome == "blocked" or t["cycles"] >= self.cfg["bridge"]["max_cycles_per_task"] and outcome != "done":
            t["status"] = "blocked"
            outcome = "stop" if t.get("stop") else "blocked" if outcome == "blocked" else "cap"
        elif outcome == "done":
            t["status"] = "testing"
        if safe and not s.get("unsafe") and not s["no_code"]:
            candidates = sorted(set(t.get("pending_apks", [])) | set(names))
            ready = [name for name in candidates if self.w.committed_apk(name)]
            t["pending_apks"] = [name for name in candidates if name not in ready]
            if t["pending_apks"] and outcome == "done":
                t["status"] = "blocked"
                outcome = "release"
            if s["head"] != s["before"]["head"] or ready:
                s["publish"] = dict(issue=n, head=s["head"], apks=ready)
        s.update(active=None, before=None)
        self.phase(t["status"] if t["status"] != "running" else "checkpoint", outcome, n)

    def publish(self):
        s = self.s
        pending = s.get("publish")
        if pending:
            n = pending["issue"]
            if time.time() < pending.get("retry", 0):
                return False
            why = "push"
            try:
                if not pending.get("pushed"):
                    if not self.wait(self.w.publish_git, pending["head"]):
                        raise RuntimeError("Git")
                    pending["pushed"] = True
                    self.save()
                why = "release"
                while pending["apks"]:
                    name = pending["apks"][0]
                    if not self.wait(self.w.publish_apk, name):
                        raise RuntimeError("Drive")
                    s["apk"] = pending["apks"].pop(0)
                    self.save()
            except (OSError, sp.TimeoutExpired, RuntimeError) as exc:
                if isinstance(exc, TreeBusy):
                    raise
                pending["retry"] = time.time() + 90
                self.phase("waiting", why, n)
                return False
            s["publish"] = None
            self.save()
        for n, t in s["tasks"].items():
            if t["status"] == "testing":
                t["status"] = "blocked" if t.get("stop") else "done"
                self.phase(t["status"], "", n)
        return True

    def next_issue(self):
        s = self.s
        for status in ("running", "queued"):
            for n, t in s["tasks"].items():
                if t["status"] == status and eligible(s, t):
                    return n

    def cycle(self):
        s = self.s
        if s.get("unsafe"):
            self.phase("blocked", "policy")
            return False
        if self.w.claim() or self.w.violations(None) or self.w.guard(s):
            self.phase("guard")
            return False
        if not self.publish():
            return False
        n = self.next_issue()
        if not n:
            if s.get("paused"):
                self.phase("paused")
            elif s["phase"] not in ("done", "blocked"):
                self.phase("idle")
            return False
        t = s["tasks"][n]
        for a in choices(s, self.cfg, time.time()):
            if a != s["next"]:
                s.update(next=a, switch_reason="fallback")
            s.update(agent=a, build="", test="", progress=None, tool="")
            self.phase("probe", "", n)
            with tempfile.TemporaryDirectory() as tmp:
                if self.run_cli(a, tmp, adapters.PROBE, self.cfg["probe_timeout_s"], True) != "pong":
                    self.phase("waiting", s["agents"][a]["error"], n)
                    continue
            break
        else:
            self.phase("waiting", s.get("reason", ""), n if s.get("issue") != n else None)
            return False
        device = Device(self.cfg["emulator"], self.w.repo)
        no_code = t["no_code"]
        try:
            if not t["no_code"]:
                self.phase("preparing", "", n)
                try:
                    self.wait(device.prepare)
                except (OSError, sp.TimeoutExpired):
                    self.phase("waiting", "emulator", n)
                    return False
            if (not self.sync() or self.draining() or not eligible(s, t) or s.get("switch") or no_code != t["no_code"]
                    or self.w.guard(s) or self.w.violations(None)):
                return False
            before = self.w.inventory()
            t.update(status="running", cycles=t["cycles"] + 1)
            s.update(active=n, before=before, no_code=t["no_code"], next=a)
            self.phase("running", "", n)
            q = s["agents"][a]
            start = time.time()
            q["runs"].append(start)
            q["window"] = q.get("window") or start
            minutes = max(1, self.cfg["run_timeout_min"] - int((start - q["window"]) / 60))
            self.save()
            task = self.w.issue_task(t)
            task += ("\nV2.0 giữ khóa, sở hữu emulator. Không mở emulator, không dừng emulator, không sửa Runner "
                     "đang chạy. Kiểm tra AVD trước khi dùng. Nếu cần mock GPS hãy tự thiết lập rồi hoàn nguyên. "
                     "Đọc .autorunner/v2/LIVE.md giữa các bước. Nếu có lệnh dừng, tạm dừng hoặc đổi AI, "
                     "kết thúc sớm tại checkpoint an toàn bằng TASK-CONTINUE.")
            if no_code:
                prompt = ("Auto Runner V2.0. Chỉ đọc. Không build, không chạy lệnh ghi, không commit. "
                          "Trả lời tiếng Việt. Kết thúc bằng TASK-DONE, TASK-CONTINUE hoặc TASK-BLOCKED: lý do.\n"
                          + task)
            else:
                prompt = self.w.prompt(a, now(), minutes, task).replace("Auto Runner V1.1", "Auto Runner V2.0")
            outcome = self.run_cli(a, self.w.repo, prompt, minutes * 60)
        finally:
            device.close()
        self.finish(outcome)
        return True

    def serve(self):
        s = self.s
        try:
            with working_lock(self.w.v1):
                self.recover()
            while not self.draining():
                self.pulse()
                if not s["online"]:
                    if self.failures:
                        self.phase("offline")
                else:
                    try:
                        with working_lock(self.w.v1):
                            if self.cycle():
                                self.sync()
                                continue
                    except Busy:
                        self.phase("guard")
                for _ in range(20):
                    self.pulse()
                    if self.draining():
                        break
                    time.sleep(.5)
            self.phase("halt")
            self.sync()
        except TreeBusy:
            s.update(unsafe=True, paused=True)
            self.phase("blocked", "policy")
            raise
        finally:
            self.pool.shutdown(wait=True)
