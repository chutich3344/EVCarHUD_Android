#!/usr/bin/env python3
"""EVCarHUD Auto Runner V1.1 · lõi điều phối (AUTO_RUNNER.ps1 gọi file này).

Mỗi "tick" (Task Scheduler, 15 phút một lần và khi đăng nhập):
  khóa độc quyền / watchdog -> phục hồi phiên bị ngắt -> phát hành APK mới lên Drive
  -> kiểm tra tạm dừng, cổng nghiệm thu, người đang làm -> chọn AI theo hạn mức
  -> gọi thử (xác nhận hạn mức thật sự còn) -> chạy một chu kỳ ≤ 4 giờ 45 phút
  -> snapshot WIP, kiểm tra quy tắc, ghi chú bàn giao -> phát hành APK.

Hai AI không bao giờ chạy cùng lúc (khóa file + chỉ một tiến trình con). AI không push; Runner push
nhánh làm việc (fast-forward, sau khi quét bí mật) để chủ dự án xem code trên GitHub. Không merge,
không mua credits: xóa API key khỏi môi trường để CLI chỉ dùng gói thuê bao.
"""
from __future__ import annotations

import argparse
import ctypes
import datetime as dt
import fnmatch
import hashlib
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from bridge import Bridge, redact, summary_of, task_marker  # noqa: E402
DEFAULT_REPO = HERE.parent.parent
VERSION = "1.1"
PROBE_PROMPT = "Chỉ trả lời đúng một từ: PONG. Không đọc, không chạy lệnh, không sửa file nào."

# ================================================================ tiện ích


def now() -> dt.datetime:
    return dt.datetime.now().astimezone()


def iso(t: dt.datetime | None) -> str | None:
    return t.isoformat(timespec="seconds") if t else None


def parse_iso(s: str | None) -> dt.datetime | None:
    return dt.datetime.fromisoformat(s) if s else None


def pid_alive(pid: int | None) -> bool:
    if not pid or pid <= 0:
        return False
    if os.name != "nt":
        try:
            os.kill(pid, 0)
            return True
        except OSError:
            return False
    k = ctypes.windll.kernel32
    h = k.OpenProcess(0x1000, False, int(pid))  # PROCESS_QUERY_LIMITED_INFORMATION
    if not h:
        return False
    code = ctypes.c_ulong()
    ok = k.GetExitCodeProcess(h, ctypes.byref(code))
    k.CloseHandle(h)
    return bool(ok) and code.value == 259  # STILL_ACTIVE


def kill_tree(pid: int | None) -> None:
    if not pid:
        return
    if os.name == "nt":
        subprocess.run(["taskkill", "/PID", str(pid), "/T", "/F"], capture_output=True)
    else:
        try:
            os.killpg(pid, 9)
        except OSError:
            pass


def sha256(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


# ================================================================ hạn mức

LIMIT_RE = re.compile(
    r"usage limit|rate.?limit|hit your (?:usage |session |weekly )?limit|limit reached|limit (?:will )?resets?|"
    r"insufficient_quota|quota exceeded|exceeded your (?:current )?quota|credit balance is too low|"
    r"out of (?:extra usage|credits)|purchase (?:more )?credits|429 Too Many Requests",
    re.I,
)
_UNIT = r"(?:days?|d|hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)"
_IN_RE = re.compile(r"(?:try again|resets?|available again)\s+in\s+((?:\d+\s*" + _UNIT + r"\b[\s,]*(?:and\s+)?)+)", re.I)
_UNIT_RE = re.compile(r"(\d+)\s*(" + _UNIT + r")\b", re.I)
_AT_RE = re.compile(
    r"(?:try again|resets?|available again)\s+(?:at\s+|on\s+)?(?:[A-Z][a-z]{2,8}\s+\d{1,2},?\s+(?:\d{4}\s+)?)?"
    r"(\d{1,2})(?::(\d{2}))?\s*([ap]\.?m\.?)?",
    re.I,
)
_EPOCH_RE = re.compile(r"limit reached\|(\d{10})", re.I)


def is_limit(text: str) -> bool:
    return bool(LIMIT_RE.search(text or ""))


def parse_reset(text: str, ref: dt.datetime | None = None) -> dt.datetime | None:
    """Thời điểm hạn mức mở lại theo thông báo của CLI; None nếu không đọc chắc được."""
    ref = ref or now()
    m = _EPOCH_RE.search(text)
    if m:
        return dt.datetime.fromtimestamp(int(m.group(1))).astimezone()
    m = _IN_RE.search(text)
    if m:
        secs = sum(int(n) * {"d": 86400, "h": 3600, "m": 60, "s": 1}[u.lower()[0]]
                   for n, u in _UNIT_RE.findall(m.group(1)))
        if secs:
            return ref + dt.timedelta(seconds=secs)
    m = _AT_RE.search(text)
    if m:
        h, mi = int(m.group(1)), int(m.group(2) or 0)
        ap = (m.group(3) or "").lower().replace(".", "")
        if not ap and m.group(2) is None:
            return None  # một con số trần, không đủ chắc
        if ap == "pm" and h < 12:
            h += 12
        if ap == "am" and h == 12:
            h = 0
        if h > 23 or mi > 59:
            return None
        t = ref.replace(hour=h, minute=mi, second=0, microsecond=0)
        return t if t > ref else t + dt.timedelta(days=1)
    return None


def classify(code: int | None, timed_out: bool, output: str) -> str:
    """ok | limit | timeout | error. Chỉ coi là hết hạn mức khi CLI báo thất bại, tránh nhận nhầm
    chữ 'rate limit' trong phần tóm tắt công việc."""
    if timed_out:
        return "timeout"
    tail = output[-8000:]
    failed = code != 0
    if not failed:
        i = tail.rfind("\n{")
        try:  # claude --output-format json in một đối tượng ở cuối
            j = json.loads(tail[i + 1:] if i >= 0 else tail[tail.find("{"):])
            if j.get("is_error"):
                failed = True
                tail = f"{j.get('result', '')}\n{tail}"
        except (ValueError, AttributeError):
            pass
    if failed and is_limit(tail):
        return "limit"
    return "error" if failed else "ok"


# ================================================================ quét bí mật


SECRET_RE = re.compile(
    r"AIza[0-9A-Za-z_\-]{35}|-----BEGIN [A-Z ]*PRIVATE KEY-----|client_secret\"?\s*[:=]|"
    r"(?:access[_.]?key[_.]?(?:id|secret)|api[_.]?key|apikey)\s*[\"']?\s*[:=]\s*[\"']?[A-Za-z0-9_\-]{20,}",
    re.I,
)
TEXT_EXT = {".md", ".txt", ".log", ".html", ".htm", ".json", ".csv", ".xml"}
FORBIDDEN_NAMES = re.compile(r"(^|[\\/])(local\.properties|here(\..*)?\.local\.js|rclone\.conf|.*\.keystore|.*\.jks)$", re.I)


def local_secret_values(repo: Path) -> list[str]:
    """Giá trị thật trong các file khóa cục bộ, để chắc chắn không lọt vào tài liệu upload."""
    vals = []
    for rel in ("android/local.properties", "www/here.local.js"):
        p = repo / rel
        if p.exists():
            for m in re.finditer(r"[=:]\s*[\"']?([A-Za-z0-9_\-+/]{16,})", p.read_text(encoding="utf-8", errors="replace")):
                v = m.group(1)
                if not re.fullmatch(r"[A-Za-z]:?[\\/].*|[a-z_]+", v):
                    vals.append(v)
    return vals


def secret_problems(files: list[Path], secrets: list[str]) -> list[str]:
    bad = []
    for f in files:
        if FORBIDDEN_NAMES.search(str(f)):
            bad.append(f"{f.name}: tên file bị cấm")
            continue
        if f.suffix.lower() not in TEXT_EXT:
            continue
        t = f.read_text(encoding="utf-8", errors="replace")
        if SECRET_RE.search(t) or any(s in t for s in secrets):
            bad.append(f"{f.name}: có chuỗi giống khóa/bí mật")
    return bad


# ================================================================ runner


class Runner:
    def __init__(self, repo: Path, cfg_path: Path | None = None, home: Path | None = None):
        self.repo = Path(repo).resolve()
        self.cfg = json.loads((cfg_path or HERE / "config.json").read_text(encoding="utf-8"))
        self.home = Path(home or os.environ.get("AUTORUNNER_HOME") or self.repo / ".autorunner")
        (self.home / "logs").mkdir(parents=True, exist_ok=True)
        self.state_path = self.home / "state.json"
        self.state = self._load_state()
        self.bridge = Bridge(self.home, self.cfg, log=self.log)

    # ---------------------------------------------------------- trạng thái, nhật ký

    def _load_state(self) -> dict:
        base = {"gate": dict(self.cfg.get("initial_gate", {"state": "open"})), "paused": None, "claim": None,
                "current_agent": None, "cooldown_until": {}, "last_probe": {}, "errors": {}, "runs": [],
                "releases": {}}
        if self.state_path.exists():
            base.update(json.loads(self.state_path.read_text(encoding="utf-8")))
        return base

    def save(self) -> None:
        tmp = self.state_path.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.state, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp, self.state_path)

    def log(self, msg: str, level: str = "INFO") -> None:
        line = f"{iso(now())} {level:5} {msg}"
        with open(self.home / "runner.log", "a", encoding="utf-8") as f:
            f.write(line + "\n")
        if level in ("WARN", "ERROR"):
            with open(self.home / "errors.log", "a", encoding="utf-8") as f:
                f.write(line + "\n")
        try:
            print(line, flush=True)
        except (UnicodeEncodeError, OSError, ValueError):
            pass

    # ---------------------------------------------------------- khóa độc quyền + watchdog

    def lock_info(self) -> dict:
        try:
            return json.loads((self.home / "lock").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return {}

    def lock(self) -> bool:
        p = self.home / "lock"
        for _ in range(2):
            try:
                fd = os.open(p, os.O_CREAT | os.O_EXCL | os.O_WRONLY)
                os.write(fd, json.dumps({"pid": os.getpid(), "since": iso(now())}).encode())
                os.close(fd)
                return True
            except FileExistsError:
                info = self.lock_info()
                if pid_alive(info.get("pid")):
                    return False
                self.log(f"gỡ khóa của pid {info.get('pid')} (tiến trình đã dừng)", "WARN")
                p.unlink(missing_ok=True)
        return False

    def update_lock(self, **kw) -> None:
        info = self.lock_info()
        info.update(kw)
        (self.home / "lock").write_text(json.dumps(info), encoding="utf-8")

    def unlock(self) -> None:
        info = self.lock_info()
        if info.get("pid") == os.getpid():
            (self.home / "lock").unlink(missing_ok=True)

    def watchdog(self) -> str:
        """Gọi khi khóa đang bị giữ: báo nhịp tim, dừng phiên quá hạn hoặc treo."""
        info = self.lock_info()
        agent, child, started = info.get("agent"), info.get("child"), parse_iso(info.get("started"))
        if not agent or not started:
            self.log(f"đang bận (pid {info.get('pid')}, không chạy AI)")
            return "busy"
        mins = (now() - started).total_seconds() / 60
        lp = Path(info.get("log", ""))
        idle = (time.time() - lp.stat().st_mtime) / 60 if lp.exists() else 0
        limit = self.cfg["run_timeout_min"] + 15
        if mins > limit:
            self.log(f"watchdog: {agent} chạy {mins:.0f} phút > {limit}, dừng cưỡng bức", "WARN")
            kill_tree(child)
            return "killed"
        warn = self.cfg.get("hang_warn_min", 90)
        if idle > warn and not pid_alive(child):
            self.log(f"watchdog: tiến trình AI {child} đã mất nhưng runner chưa kết thúc", "WARN")
        elif idle > warn:
            self.log(f"watchdog: {agent} không ghi log {idle:.0f} phút (có thể đang build/test dài)", "WARN")
        else:
            self.log(f"{agent} đang chạy {mins:.0f} phút, log cập nhật {idle:.0f} phút trước")
        return "busy"

    # ---------------------------------------------------------- git

    def git(self, *args: str, check: bool = True, strip: bool = True) -> str:
        r = subprocess.run(["git", "-C", str(self.repo), *args], capture_output=True, text=True,
                           encoding="utf-8", errors="replace")
        if check and r.returncode:
            raise RuntimeError(f"git {' '.join(args)}: {r.stderr.strip()}")
        return r.stdout.strip() if strip else r.stdout

    def branch(self) -> str:
        return self.git("rev-parse", "--abbrev-ref", "HEAD")

    def dirty(self) -> list[str]:
        out = self.git("status", "--porcelain", "--untracked-files=no", strip=False)
        return [l[3:] for l in out.splitlines() if len(l) > 3]

    def snapshot(self, tag: str) -> str | None:
        """Lưu thay đổi dở dang vào refs/autorunner/<tag>, không đụng working tree."""
        if not self.dirty():
            return None
        sha = self.git("stash", "create", f"autorunner {tag}")
        if sha:
            self.git("update-ref", f"refs/autorunner/{tag}", sha)
        return sha or None

    def ref_sha(self, ref: str) -> str | None:
        return self.git("rev-parse", "--verify", "--quiet", ref, check=False) or None

    # ---------------------------------------------------------- kiểm tra an toàn

    def recent_activity(self) -> tuple[str, float] | None:
        """File được sửa trong quiet_minutes gần nhất: có người hoặc AI tương tác đang làm."""
        quiet = self.cfg.get("quiet_minutes", 20) * 60
        if quiet <= 0:
            return None
        pats = self.cfg.get("activity_ignore", [])
        limit = time.time() - quiet
        best = None
        for root, dirs, files in os.walk(self.repo):
            rel = os.path.relpath(root, self.repo).replace("\\", "/")
            rel = "" if rel == "." else rel + "/"
            dirs[:] = [d for d in dirs if not any(fnmatch.fnmatch(rel + d, p) or fnmatch.fnmatch(d, p) for p in pats)]
            for fn in files:
                if any(fnmatch.fnmatch(rel + fn, p) or fnmatch.fnmatch(fn, p) for p in pats):
                    continue
                try:
                    m = os.path.getmtime(os.path.join(root, fn))
                except OSError:
                    continue
                if m > limit and (best is None or m > best[1]):
                    best = (rel + fn, m)
        return best

    def violations(self, main_before: str | None) -> list[str]:
        bad = []
        b = self.branch()
        if b != self.cfg["work_branch"]:
            bad.append(f"nhánh hiện tại {b}, cần {self.cfg['work_branch']}")
        main = self.cfg.get("main_branch", "main")
        if main_before is not None and self.ref_sha(main) != main_before:
            bad.append(f"nhánh {main} cục bộ đã bị thay đổi")
        tracked = self.git("ls-files", "--", *self.cfg.get("protected_paths", []), check=False)
        if tracked:
            bad.append(f"file cấm được git theo dõi: {tracked}")
        return bad

    # ---------------------------------------------------------- chọn AI và hạn mức

    def runs_today(self, agent: str) -> int:
        today = now().date().isoformat()
        return sum(1 for r in self.state["runs"]
                   if r["agent"] == agent and r["start"][:10] == today and r.get("kind", "run") == "run")

    def available(self, agent: str) -> tuple[bool, str]:
        cu = parse_iso(self.state["cooldown_until"].get(agent))
        if cu and cu > now():
            return False, f"chờ hạn mức tới {cu:%H:%M %d/%m}"
        cap = self.cfg.get("max_runs_per_day", {}).get(agent)
        if cap is not None and self.runs_today(agent) >= cap:
            return False, f"đủ {cap} chu kỳ hôm nay"
        if not shutil.which(self.cfg["agents"][agent]["cmd"][0]):
            return False, "không tìm thấy CLI"
        return True, ""

    def order(self) -> list[str]:
        order = list(self.cfg["agents_order"])
        cur = self.state.get("current_agent")
        if self.cfg.get("policy") == "alternate" and self.state["runs"]:
            last = self.state["runs"][-1]["agent"]
            if last in order:
                i = order.index(last)
                order = order[i + 1:] + order[:i + 1]
        elif cur in order:
            order.remove(cur)
            order.insert(0, cur)
        return order

    def set_cooldown(self, agent: str, text: str, ref: dt.datetime, why: str) -> dt.datetime:
        until = parse_reset(text[-8000:], ref)
        guessed = until is None
        if guessed:  # không đọc được giờ reset: chờ rồi kiểm tra lại, không giả định đã reset
            until = ref + dt.timedelta(minutes=self.cfg["default_cooldown_min"])
        self.state["cooldown_until"][agent] = iso(until)
        self.log(f"{agent} {why}; thử lại sau {until:%H:%M %d/%m}{' (ước lượng, sẽ gọi thử)' if guessed else ''}", "WARN")
        return until

    def probe(self, agent: str) -> str:
        """Gọi một lời nhắc rất rẻ để xác nhận hạn mức thật sự còn trước khi giao cả chu kỳ."""
        lp = self.home / "logs" / f"{now():%Y%m%d-%H%M%S}-probe-{agent}.log"
        spec = self.cfg["agents"][agent]
        code, to, text = self.launch(spec.get("probe_cmd", spec["cmd"]), PROBE_PROMPT, lp,
                                     self.cfg.get("probe_timeout_s", 240), agent)
        out = classify(code, to, text)
        if out == "ok" and "PONG" not in text.upper():
            out = "error"
        self.state["last_probe"][agent] = {"time": iso(now()), "result": out}
        if out == "limit":
            self.set_cooldown(agent, text, now(), "hết hạn mức (gọi thử)")
        elif out != "ok":
            self.state["errors"][agent] = self.state["errors"].get(agent, 0) + 1
            if self.state["errors"][agent] >= 2:
                self.state["cooldown_until"][agent] = iso(now() + dt.timedelta(minutes=self.cfg["error_cooldown_min"]))
            self.log(f"gọi thử {agent} thất bại ({out}, exit {code}), xem {lp}", "WARN")
        self.save()
        return out

    def choose(self) -> tuple[str | None, dict]:
        why = {}
        for a in self.order():
            ok, reason = self.available(a)
            if not ok:
                why[a] = reason
                continue
            res = self.probe(a)
            if res == "ok":
                return a, why
            why[a] = f"gọi thử: {res}"
        return None, why

    # ---------------------------------------------------------- chạy AI

    def env(self) -> dict:
        e = dict(os.environ)
        for k in self.cfg.get("strip_env", []):
            e.pop(k, None)
        e["EVCARHUD_AUTORUNNER"] = "1"
        return e

    def launch(self, cmd_tpl: list[str], prompt: str, log_path: Path, timeout_s: float,
               agent: str) -> tuple[int | None, bool, str]:
        cmd = [c.replace("{repo}", str(self.repo)) for c in cmd_tpl]
        cmd[0] = shutil.which(cmd[0]) or cmd[0]
        if cmd[0].lower().endswith((".cmd", ".bat")):
            cmd = ["cmd.exe", "/d", "/s", "/c", *cmd]
        flags = (subprocess.CREATE_NEW_PROCESS_GROUP | 0x08000000) if os.name == "nt" else 0
        with open(log_path, "w", encoding="utf-8", errors="replace") as out:
            out.write(f"# {agent} {iso(now())}\n# cmd: {' '.join(cmd)}\n")
            out.flush()
            p = subprocess.Popen(cmd, cwd=self.repo, stdin=subprocess.PIPE, stdout=out, stderr=subprocess.STDOUT,
                                 env=self.env(), creationflags=flags, start_new_session=os.name != "nt")
            self.update_lock(child=p.pid, log=str(log_path))
            try:
                p.stdin.write(prompt.encode("utf-8"))
                p.stdin.close()
            except OSError:
                pass
            timed_out = False
            try:
                code = p.wait(timeout=timeout_s)
            except subprocess.TimeoutExpired:
                timed_out = True
                kill_tree(p.pid)
                try:
                    code = p.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    code = None
        return code, timed_out, log_path.read_text(encoding="utf-8", errors="replace")

    def prompt(self, agent: str, start: dt.datetime, minutes: int, task: str) -> str:
        tpl = (HERE / "prompt.md").read_text(encoding="utf-8")
        note_p = self.home / "handoff_note.md"
        others = [a.capitalize() for a in self.cfg["agents_order"] if a != agent]
        return tpl.format(
            agent=agent.capitalize(), other=", ".join(others), branch=self.cfg["work_branch"], task=task,
            note=note_p.read_text(encoding="utf-8") if note_p.exists() else "(chưa có)",
            start=start.strftime("%H:%M %d/%m/%Y"),
            code_until=(start + dt.timedelta(minutes=max(minutes - 15, 1))).strftime("%H:%M"),
            hard_stop=(start + dt.timedelta(minutes=minutes)).strftime("%H:%M"),
            minutes=minutes)

    # ---------------------------------------------------------- emulator

    def ensure_emulator(self) -> str:
        em = self.cfg.get("emulator") or {}
        if not em.get("ensure"):
            return "không yêu cầu"
        sdk = Path(os.path.expandvars(em.get("sdk", r"%LOCALAPPDATA%\Android\Sdk")))
        adb = str(sdk / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb"))
        serial = em.get("serial", "emulator-5554")

        def sh(*a, t=30):
            try:
                return subprocess.run([adb, "-s", serial, *a], capture_output=True, text=True, timeout=t).stdout.strip()
            except (OSError, subprocess.TimeoutExpired):
                return ""

        if sh("shell", "getprop", "sys.boot_completed") != "1":
            exe = sdk / "emulator" / ("emulator.exe" if os.name == "nt" else "emulator")
            if not exe.exists():
                return "không có emulator"
            flags = (0x00000008 | 0x00000200) if os.name == "nt" else 0  # DETACHED | NEW_GROUP
            subprocess.Popen([str(exe), "-avd", em["avd"], "-port", serial.split("-")[-1], "-no-window",
                              "-no-snapshot", "-no-audio", "-gpu", em.get("gpu", "host")],
                             stdout=open(self.home / "emulator.log", "a"), stderr=subprocess.STDOUT,
                             stdin=subprocess.DEVNULL, creationflags=flags)
            for _ in range(60):
                time.sleep(5)
                if sh("shell", "getprop", "sys.boot_completed") == "1":
                    break
            else:
                return "khởi động quá 5 phút"
        for c in (["appops", "set", "com.android.shell", "android:mock_location", "allow"],
                  ["cmd", "location", "providers", "add-test-provider", "gps", "--supportsBearing", "--supportsSpeed"],
                  ["cmd", "location", "providers", "set-test-provider-enabled", "gps", "true"],
                  ["cmd", "location", "providers", "set-test-provider-location", "gps", "--location",
                   em.get("gps", "10.77657,106.70121"), "--accuracy", "5"]):
            sh("shell", *c)
        return "sẵn sàng"

    # ---------------------------------------------------------- phát hành APK lên Drive

    @staticmethod
    def version_of(name: str) -> tuple[int, int, int] | None:
        m = re.match(r"LANE-R(\d+)\.(\d+)-(\d+)-", name)
        return tuple(int(x) for x in m.groups()) if m else None  # type: ignore[return-value]

    def new_apks(self) -> list[Path]:
        rel = self.cfg.get("release", {})
        since = self.version_of(f"HERE-{rel.get('since', 'R0.0')}-0-") or (0, 0, 0)
        out = []
        for p in sorted((self.repo / "artifacts").glob(rel.get("pattern", "LANE-R*-test.apk"))):
            v = self.version_of(p.name)
            done = self.state["releases"].get(p.name, {})
            if v and v[:2] >= since[:2] and not done.get("link") and not done.get("uploaded") \
                    and time.time() - p.stat().st_mtime > 60:
                out.append(p)
        return out

    def verify_signature(self, apk: Path) -> tuple[bool, str]:
        bt = sorted((Path(os.path.expandvars(self.cfg.get("emulator", {}).get("sdk", r"%LOCALAPPDATA%\Android\Sdk")))
                     / "build-tools").glob("*/apksigner*"))
        signer = next((str(p) for p in reversed(bt) if p.suffix.lower() in (".bat", "") ), None)
        if not signer:
            return False, "không tìm thấy apksigner"
        env = self.env()
        jh = os.path.expandvars(self.cfg.get("java_home", ""))
        if jh and Path(jh).exists():
            env["JAVA_HOME"] = jh
            env["PATH"] = str(Path(jh) / "bin") + os.pathsep + env.get("PATH", "")
        cmd = ["cmd.exe", "/d", "/c", signer] if signer.lower().endswith(".bat") else [signer]
        r = subprocess.run([*cmd, "verify", "--verbose", str(apk)], capture_output=True, text=True, env=env,
                           encoding="utf-8", errors="replace", timeout=300)
        ok = r.returncode == 0 and "Verified using v2 scheme (APK Signature Scheme v2): true" in r.stdout
        return ok, (r.stdout + r.stderr).strip()

    def changelog(self, ver: str) -> str:
        lines = self.git("log", "--format=%h%x09%ad%x09%s", "--date=short", "-200").splitlines()
        rel_re = re.compile(r"^R(\d+\.\d+)\b")
        out, inside = [], False
        for l in lines:  # mới -> cũ: lấy commit của phiên bản và các commit tài liệu theo sau nó
            h, d, s = (l.split("\t") + ["", ""])[:3]
            m = rel_re.match(s)
            if m and m.group(1) == ver:
                inside = True
                out.append(f"- `{h}` {d} {s}")
                continue
            if m and inside:
                break
            if not inside and not m:
                out.append(f"- `{h}` {d} {s}")
            elif not inside and m:
                out = []
        return "\n".join(out) if inside else "- (không tìm thấy commit R{} trong 200 commit gần nhất)".format(ver)

    def package(self, apk: Path) -> tuple[Path, dict]:
        """Thư mục phát hành cục bộ: APK, SHA256, CHANGELOG, HANDOFF, báo cáo kiểm thử, minh chứng."""
        major, minor, build = self.version_of(apk.name)
        ver = f"{major}.{minor}"
        name = f"R{ver} ({build})"
        d = self.home / "releases" / name
        if d.exists():
            shutil.rmtree(d)
        (d / "evidence").mkdir(parents=True)
        (d / "tests").mkdir()
        sha = sha256(apk)
        ok, sig = self.verify_signature(apk)
        if not ok:
            raise RuntimeError(f"chữ ký APK không hợp lệ: {sig[-300:]}")
        shutil.copyfile(apk, d / apk.name)
        if sha256(d / apk.name) != sha:
            raise RuntimeError("SHA-256 bản sao không khớp")
        (d / "SHA256.txt").write_text(f"{sha}  {apk.name}\n{apk.stat().st_size} byte\n\n{sig}\n", encoding="utf-8")
        ho = self.repo / f"HANDOFF_R{ver}.md"
        if ho.exists():
            shutil.copyfile(ho, d / ho.name)
        (d / "CHANGELOG.md").write_text(f"# EVCarHUD R{ver} (build {build})\n\n{self.changelog(ver)}\n", encoding="utf-8")
        ev_dir = self.repo / "artifacts" / f"R{major}{minor}"
        cap = self.cfg.get("release", {}).get("evidence_cap_mb", 60) * 1 << 20
        used, ev_count, tests = 0, 0, []
        if ev_dir.exists():
            for f in sorted(ev_dir.rglob("*")):
                if not f.is_file():
                    continue
                relp = f.relative_to(ev_dir)
                ext = f.suffix.lower()
                if ext in (".png", ".jpg", ".jpeg", ".webp", ".mp4", ".webm", ".gif") and len(relp.parts) == 1:
                    if used + f.stat().st_size <= cap:
                        shutil.copyfile(f, d / "evidence" / f.name)
                        used += f.stat().st_size
                        ev_count += 1
                elif ext in (".txt", ".log", ".md", ".html") and f.stat().st_size < 4 << 20 and len(relp.parts) <= 2:
                    target = d / "tests" / "_".join(relp.parts)
                    shutil.copyfile(f, target)
                    tests.append(target.name)
        rep = [f"# Báo cáo kiểm thử R{ver} (build {build})", "",
               f"Nguồn: `artifacts/R{major}{minor}` và `HANDOFF_R{ver}.md`. Kết quả chi tiết, PASS/FAIL/NOT TESTED và",
               "phân biệt Emulator / điện thoại thật nằm trong HANDOFF.", "",
               f"- Chữ ký v2: hợp lệ (apksigner)", f"- SHA-256: `{sha}`",
               f"- Ảnh/video minh chứng: {ev_count} file ({used / 1048576:.1f} MB) trong `evidence/`",
               f"- Nhật ký/kết quả kiểm thử: {len(tests)} file trong `tests/`", ""]
        rep += [f"  - {t}" for t in tests]
        if ho.exists():
            txt = ho.read_text(encoding="utf-8", errors="replace")
            m = re.search(r"^## Kết quả.*?(?=^## |\Z)", txt, re.S | re.M)
            if m:
                rep += ["", m.group(0).strip()]
        (d / "TEST_REPORT.md").write_text("\n".join(rep) + "\n", encoding="utf-8")
        files = [f for f in d.rglob("*") if f.is_file()]
        bad = secret_problems(files, local_secret_values(self.repo))
        if bad:
            raise RuntimeError("chặn upload vì nghi lộ bí mật: " + "; ".join(bad))
        return d, {"version": f"R{ver}", "build": build, "sha256": sha, "size": apk.stat().st_size,
                   "folder": name, "evidence": ev_count, "tests": len(tests)}

    def rclone_exe(self) -> str | None:
        exe = os.path.expandvars(self.cfg["release"].get("rclone", "rclone"))
        found = shutil.which(exe)
        if found:
            return found
        pkgs = Path(os.path.expandvars(r"%LOCALAPPDATA%\Microsoft\WinGet\Packages"))
        hits = sorted(pkgs.glob("Rclone.Rclone*/rclone-*/rclone.exe")) if pkgs.exists() else []
        return str(hits[-1]) if hits else None

    def rclone(self, *args: str, timeout: int = 3600) -> subprocess.CompletedProcess:
        exe = self.rclone_exe()
        if not exe:
            raise RuntimeError("chưa cài rclone")
        return subprocess.run([exe, *args], capture_output=True, text=True, encoding="utf-8",
                              errors="replace", timeout=timeout)

    @staticmethod
    def drive_desktop_root() -> Path | None:
        """Thư mục gốc Google Drive for Desktop (G:\\My Drive, …\\Drive của tôi)."""
        import string
        for letter in "GHIJKLMNOPQRSTUVWXYZDEF":
            for name in ("My Drive", "Drive của tôi", "Mi unidad"):
                p = Path(f"{letter}:\\") / name
                try:
                    if p.is_dir():
                        return p
                except OSError:
                    continue
        return None

    def backend(self) -> tuple[str, str | None]:
        rel = self.cfg.get("release", {})
        b = rel.get("backend", "none")
        if b == "auto":
            root = self.drive_desktop_root()
            return ("folder", str(root)) if root else ("rclone", None)
        if b == "folder":
            f = os.path.expandvars(rel.get("folder", "auto"))
            if f == "auto":
                root = self.drive_desktop_root()
                return "folder", str(root) if root else None
            return "folder", f
        return b, None

    @staticmethod
    def drive_cloud_id(dest: Path, base: Path | None = None) -> str | None:
        """ID Drive thật của file đã đồng bộ xong qua Google Drive for Desktop (đọc metadata cục bộ, chỉ đọc).

        Khi còn đang upload, DriveFS ghi id dạng `local-N` và kích thước 0: trả None."""
        base = base or Path(os.path.expandvars(r"%LOCALAPPDATA%\Google\DriveFS"))
        try:
            size = dest.stat().st_size
        except OSError:
            return None
        for db in sorted(base.glob("*/metadata_sqlite_db")):
            try:
                c = sqlite3.connect(f"file:{db.as_posix()}?mode=ro", uri=True, timeout=10)
            except sqlite3.Error:
                continue
            try:
                rows = c.execute("select stable_id, id from items where local_title = ? and file_size = ? and trashed = 0 "
                                 "and is_tombstone = 0", (dest.name, size)).fetchall()
                for sid, cid in rows:
                    parents = [t for (t,) in c.execute(
                        "select i.local_title from stable_parents p join items i on i.stable_id = p.parent_stable_id "
                        "where p.item_stable_id = ?", (sid,))]
                    if dest.parent.name in parents and cid and not cid.startswith("local"):
                        return cid
            except sqlite3.Error:
                continue
            finally:
                c.close()
        return None

    def resolve_links(self) -> list[str]:
        """APK đã chép vào Drive for Desktop: lấy link thật khi đồng bộ xong."""
        msgs = []
        for name, e in self.state["releases"].items():
            if e.get("uploaded") and not e.get("link") and e.get("local_file"):
                fid = self.drive_cloud_id(Path(e["local_file"]))
                if fid:
                    e.update(link=f"https://drive.google.com/file/d/{fid}/view", drive_id=fid, synced=iso(now()))
                    msgs.append(f"Drive đồng bộ xong {name} -> {e['link']}")
        if msgs:
            self.save()
            self.write_latest()
            for m in msgs:
                self.log(m)
        return msgs

    def announce_releases(self) -> None:
        """Bình luận link APK lên Issue đang chạy khi phát hành, mỗi bản một lần."""
        changed = False
        for name, e in self.state["releases"].items():
            if not e.get("link") or e.get("announced"):
                continue
            n = e.get("issue")
            if n:
                self.bridge.safe_comment(n, f"📦 **{e['version']} (build {e['build']})** đã lên Google Drive (riêng tư)\n\n"
                                            f"- APK: {e['link']}\n- SHA-256: `{e['sha256']}` · {e['size']:,} byte · chữ ký v2 hợp lệ\n"
                                            f"- Thư mục: `{self.cfg['release']['root']}/{e['folder']}` (CHANGELOG, HANDOFF, "
                                            f"TEST_REPORT, minh chứng)".replace(",", "."))
            e["announced"] = True
            changed = True
        if changed:
            self.save()

    def drive_ready(self) -> tuple[bool, str]:
        rel = self.cfg.get("release", {})
        b, folder = self.backend()
        if b == "folder":
            ok = bool(folder) and Path(folder).exists()
            return ok, "" if ok else "Google Drive for Desktop chưa đăng nhập (chưa thấy thư mục My Drive)"
        if b != "rclone":
            return False, "chưa cấu hình backend Drive"
        if not self.rclone_exe():
            return False, "chưa cài rclone"
        r = self.rclone("listremotes", timeout=60)
        name = rel["remote"].rstrip(":")
        if f"{name}:" not in r.stdout.split():
            return False, f"chưa xác thực Google Drive (chưa có rclone remote '{name}')"
        t = self.rclone("lsjson", f"{name}:", "--max-depth", "1", "--dirs-only", timeout=120)
        if t.returncode:
            err = t.stderr.strip().splitlines()[-1:] or ["?"]
            return False, f"Google Drive chưa sẵn sàng: {err[0][-200:]}"
        return True, ""

    def publish(self) -> list[str]:
        rel = self.cfg.get("release", {})
        backend, folder = self.backend()
        msgs = self.resolve_links()
        apks = self.new_apks()
        running = next((t["number"] for t in self.bridge.tasks() if t["status"] in ("running", "testing")), None)
        ready, why = self.drive_ready() if apks else (True, "")
        for apk in apks:
            entry = self.state["releases"].setdefault(apk.name, {})
            if not ready:
                if entry.get("pending") != why:
                    msgs.append(f"{apk.name}: chờ upload, {why}")
                entry["pending"] = why
                continue
            entry.pop("pending", None)
            if running and not entry.get("issue"):
                entry["issue"] = running
            try:
                local, meta = self.package(apk)
                entry.update(meta)
                if backend == "rclone":
                    remote = f"{rel['remote'].rstrip(':')}:{rel['root']}/{meta['folder']}"
                    r = self.rclone("copy", str(local), remote, "--checksum", "--retries", "3")
                    if r.returncode:
                        raise RuntimeError(r.stderr.strip()[-500:])
                    c = self.rclone("check", str(local), remote, "--one-way", "--checksum")
                    if c.returncode:
                        raise RuntimeError("kiểm tra sau upload thất bại: " + c.stderr.strip()[-500:])
                    j = self.rclone("lsjson", f"{remote}/{apk.name}", "--hash", "--original")
                    info = json.loads(j.stdout or "[]")
                    if not info or not info[0].get("ID"):
                        raise RuntimeError("không lấy được ID file APK trên Drive")
                    fid = info[0]["ID"]
                    md5_local = hashlib.md5(apk.read_bytes()).hexdigest()
                    if (info[0].get("Hashes") or {}).get("md5", md5_local) != md5_local or info[0]["Size"] != meta["size"]:
                        raise RuntimeError("kích thước/MD5 trên Drive không khớp")
                    entry.update(link=f"https://drive.google.com/file/d/{fid}/view", drive_path=remote)
                elif backend == "folder":
                    dest = Path(folder) / rel["root"] / meta["folder"]
                    shutil.copytree(local, dest, dirs_exist_ok=True)
                    if sha256(dest / apk.name) != meta["sha256"]:
                        raise RuntimeError("SHA-256 trên thư mục đồng bộ không khớp")
                    entry.update(uploaded=True, local_file=str(dest / apk.name), drive_path=str(dest))
                    fid = self.drive_cloud_id(dest / apk.name)
                    if fid:
                        entry.update(link=f"https://drive.google.com/file/d/{fid}/view", drive_id=fid, synced=iso(now()))
                else:
                    continue
                entry.update(time=iso(now()), error=None)
                msgs.append(f"đã phát hành {apk.name} -> {entry.get('link') or entry['local_file'] + ' (Drive đang đồng bộ)'}")
                self.write_latest()
            except Exception as ex:  # noqa: BLE001
                entry["error"] = str(ex)[:500]
                msgs.append(f"phát hành {apk.name} lỗi: {ex}")
                self.log(f"phát hành {apk.name} lỗi: {ex}", "ERROR")
            self.save()
        for m in msgs:
            if "lỗi" not in m:
                self.log(m)
        return msgs

    def write_latest(self) -> None:
        done = [(Runner.version_of(n), n, e) for n, e in self.state["releases"].items() if e.get("link")]
        if not done:
            return
        v, name, e = max(done)
        rel = self.cfg.get("release", {})
        txt = "\n".join([
            "# EVCarHUD 3D MAP · Phiên bản mới nhất", "",
            f"- Phiên bản: **{e['version']}** (build {e['build']})",
            f"- APK: [{name}]({e['link']})",
            f"- Thư mục: `{rel.get('root')}/{e['folder']}` (APK, CHANGELOG, HANDOFF, SHA256, TEST_REPORT, evidence)",
            f"- SHA-256: `{e['sha256']}` · {e['size']:,} byte · chữ ký v2 hợp lệ".replace(",", "."),
            f"- Upload lúc: {e['time']}",
            "- File riêng tư: chỉ chủ tài khoản Drive mở được link. APK debug chứa khóa HERE cục bộ, không chia sẻ công khai.",
            "", "## Các bản trước", ""]
            + [f"- {x[2]['version']} ({x[2]['build']}): {x[2]['link']}" for x in sorted(done, reverse=True)[1:10]]) + "\n"
        p = self.repo / "LATEST_RELEASE.md"
        p.write_text(txt, encoding="utf-8")
        b, folder = self.backend()
        if b == "rclone":
            r = self.rclone("copyto", str(p), f"{rel['remote'].rstrip(':')}:{rel['root']}/LATEST_RELEASE.md", timeout=300)
            if r.returncode:
                self.log("upload LATEST_RELEASE.md lỗi: " + r.stderr.strip()[-300:], "ERROR")
        elif b == "folder" and folder:
            shutil.copyfile(p, Path(folder) / rel["root"] / "LATEST_RELEASE.md")

    # ---------------------------------------------------------- cổng phát triển

    def gate(self) -> dict:
        """Cổng hiệu lực: lệnh mới nhất giữa máy (accept/develop/hold) và GitHub (/develop, /hold).

        state: open (đã nghiệm thu), develop (chủ repo cho phát triển tiếp, CHƯA nghiệm thu), hold."""
        local = dict(self.state["gate"])
        remote = self.bridge.gate()
        lt = parse_iso(local.get("since")).timestamp() if local.get("since") else 0
        if remote and remote.get("since", 0) >= lt:
            return {**local, "state": remote["state"], "source": f"GitHub #{remote.get('issue')} ({remote.get('by')})",
                    "reason": remote.get("reason") or local.get("reason") if remote["state"] == "hold" else
                    remote.get("reason") or "chủ repo cho phép phát triển tiếp khi chưa nghiệm thu điện thoại"}
        return {**local, "source": "máy"}

    @staticmethod
    def gate_open(g: dict) -> bool:
        return g.get("state") in ("open", "develop")

    def gate_text(self, g: dict | None = None) -> str:
        g = g or self.gate()
        acc = self.state["gate"].get("accepted")
        st = {"open": "MỞ (đã nghiệm thu)", "develop": "MỞ để phát triển (chưa nghiệm thu điện thoại)",
              "hold": "ĐÓNG"}.get(g.get("state"), g.get("state"))
        return (f"{st} · nguồn {g.get('source', 'máy')}" + (f" · {g['reason']}" if g.get("reason") else "")
                + f" · nghiệm thu điện thoại thật: {acc or 'CHƯA'}")

    def progress_report(self) -> str:
        s = self.state
        info = self.lock_info()
        running = info.get("agent") and pid_alive(info.get("pid"))
        lines = [f"📊 **Tiến độ Auto Runner V{VERSION}** · {now():%H:%M %d/%m/%Y}", ""]
        if running:
            st = parse_iso(info.get("started"))
            hard = st + dt.timedelta(minutes=self.cfg["run_timeout_min"]) if st else None
            lines.append(f"- Đang chạy: **{info['agent'].capitalize()}** từ {st:%H:%M}" + (f", dừng cứng {hard:%H:%M}" if hard else ""))
        else:
            lines.append("- Đang chạy: không có chu kỳ AI")
        lines.append(f"- Cổng: {self.gate_text()}")
        paused = s.get("paused") or self.bridge.paused()
        lines.append(f"- Tạm dừng: {paused or 'không'} · STOP trên máy: {'có' if (self.home / 'stop').exists() else 'không'}")
        for a in self.cfg["agents_order"]:
            cu = parse_iso(s["cooldown_until"].get(a))
            lines.append(f"- {a.capitalize()}: " + (f"chờ hạn mức tới {cu:%H:%M %d/%m}" if cu and cu > now() else "sẵn sàng")
                         + f" · hôm nay {self.runs_today(a)} chu kỳ")
        q = [t for t in self.bridge.tasks() if t["status"] in ("queued", "running", "testing")]
        lines += ["", "**Hàng đợi**"] + ([f"- #{t['number']} {t['title'][:70]} · {t['status'].upper()} · {t.get('cycles', 0)} chu kỳ"
                                         for t in q] or ["- (trống)"])
        lines += ["", "**Chu kỳ gần đây**"] + ([f"- {r['start'][5:16].replace('T', ' ')} {r['agent']} → {r['outcome']}"
                                                f" ({r.get('minutes', '…')} phút, {r.get('commits', 0)} commit)"
                                                for r in s["runs"][-6:][::-1]] or ["- (chưa có)"])
        try:
            log = self.git("log", "--format=%h %s", "-6")
            lines += ["", f"**Commit mới nhất** (`{self.cfg['work_branch']}`)"] + [f"- `{l}`" for l in log.splitlines()]
        except RuntimeError:
            pass
        rels = [(self.version_of(n) or (0, 0, 0), n, e) for n, e in s["releases"].items()]
        lines += ["", "**APK trên Google Drive**"] + ([f"- {e.get('version', n)} ({e.get('build', '?')}): "
                                                     + (e.get("link") or ("đang đồng bộ lên Drive" if e.get("uploaded")
                                                                          else f"chưa upload ({e.get('error') or e.get('pending')})"))
                                                     for _, n, e in sorted(rels, reverse=True)[:5]] or ["- (chưa có)"])
        return "\n".join(lines)

    def answer_status(self) -> None:
        for n in self.bridge.take_status_requests():
            self.bridge.safe_comment(n, redact(self.progress_report(), local_secret_values(self.repo)))
            self.log(f"bridge: đã trả lời /status trên #{n}")

    # ---------------------------------------------------------- push nhánh làm việc

    def safe_push(self) -> str:
        """Push fast-forward nhánh làm việc sau khi quét bí mật trong phần chưa push. Không bao giờ force."""
        pc = self.cfg.get("push") or {}
        if not pc.get("enabled"):
            return "tắt"
        br, remote = self.cfg["work_branch"], pc.get("remote", "origin")
        if self.branch() != br:
            return f"bỏ qua: đang ở nhánh {self.branch()}"
        f = subprocess.run(["git", "-C", str(self.repo), "fetch", remote, br], capture_output=True, text=True,
                           encoding="utf-8", errors="replace", timeout=300)
        upstream = self.ref_sha(f"{remote}/{br}") if f.returncode == 0 else None
        if not upstream:  # không đối chiếu được thì không push (không quét được phần mới)
            self.log(f"push: không fetch được {remote}/{br}: {f.stderr.strip()[-200:]}", "WARN")
            return "không fetch được"
        if self.git("rev-parse", "HEAD") == upstream:
            return "không có commit mới"
        if subprocess.run(["git", "-C", str(self.repo), "merge-base", "--is-ancestor", upstream, "HEAD"]).returncode:
            self.log(f"push: {remote}/{br} có commit không nằm trong HEAD, không push (không force)", "WARN")
            return "lệch nhánh"
        rng = f"{upstream}..HEAD"
        names = self.git("diff", "--name-only", upstream, "HEAD")
        bad = [n for n in names.splitlines() if FORBIDDEN_NAMES.search(n) or re.search(
            r"^artifacts/.*\.apk$|^android/\.idea/|^node_modules/|\.bak$|^\.autorunner/", n)]
        patch = self.git("log", "-p", "--format=", rng, strip=False)
        secrets = local_secret_values(self.repo)
        added = "\n".join(l for l in patch.splitlines() if l.startswith("+"))
        if bad or SECRET_RE.search(added) or any(v in added for v in secrets):
            why = f"file cấm {bad[:5]}" if bad else "nghi có khóa/bí mật trong commit"
            self.log(f"push bị chặn: {why}", "ERROR")
            return f"chặn: {why}"
        r = subprocess.run(["git", "-C", str(self.repo), "push", remote, f"HEAD:refs/heads/{br}"], capture_output=True,
                           text=True, encoding="utf-8", errors="replace", timeout=600)
        if r.returncode:
            self.log("push lỗi: " + r.stderr.strip()[-300:], "WARN")
            return "lỗi"
        self.log(f"đã push {br} ({len(self.git('rev-list', rng).splitlines())} commit)")
        return "đã push"

    # ---------------------------------------------------------- vòng điều phối

    def recover(self) -> None:
        """Phiên bị ngắt (mất điện, STOP, runner chết): đánh dấu, snapshot WIP, ghi bàn giao."""
        for r in self.state["runs"]:
            if r.get("outcome") == "running":
                r.update(outcome="interrupted", end=iso(now()))
                wip = self.snapshot(f"wip-recovered-{now():%Y%m%d-%H%M%S}")
                r["wip"] = wip
                self.write_note(r["agent"], "interrupted", r, "", self.order()[0])
                self.log(f"phục hồi: phiên {r['agent']} bắt đầu {r['start']} bị ngắt, WIP {wip[:7] if wip else '-'}", "WARN")
        self.save()

    def poll_bridge(self) -> None:
        try:
            self.bridge.poll()
        except Exception as ex:  # noqa: BLE001
            self.log(f"bridge lỗi: {ex!r}", "ERROR")

    def tick(self) -> str:
        if not self.lock():
            res = self.watchdog()
            self.poll_bridge()  # chỉ xếp hàng, không ngắt chu kỳ đang build/test
            self.answer_status()
            self.write_status(f"đang bận: {res}")
            return res
        try:
            self.recover()
            self.publish()
            self.poll_bridge()
            self.announce_releases()
            self.answer_status()
            return self._tick()
        except Exception as ex:  # noqa: BLE001
            self.log(f"lỗi runner: {ex!r}", "ERROR")
            self.write_status(f"lỗi runner: {ex}")
            return "crash"
        finally:
            self.unlock()

    def _tick(self) -> str:
        s = self.state
        if (self.home / "stop").exists():
            return self._idle("stopped", "đã STOP_AUTO; chạy START_AUTO để tiếp tục")
        if s.get("paused"):
            return self._idle("paused", f"tạm dừng: {s['paused']}")
        claim = s.get("claim")
        if claim and (not claim.get("pid") or pid_alive(claim.get("pid"))):
            return self._idle("claimed", f"{claim['who']} đang giữ working tree từ {claim['since']}")
        rp = self.bridge.paused()
        if rp:
            return self._idle("paused", f"tạm dừng từ GitHub: {rp}")
        g = self.gate()
        gate_open = self.gate_open(g)
        issue = self.bridge.next_task(gate_open)
        if not issue and not gate_open:
            return self._idle("hold", f"cổng đóng: {g.get('reason', '')}")
        if not issue and g.get("state") == "develop" and not self.cfg.get("develop_runs_default_task"):
            return self._idle("idle", "cổng develop mở, hàng đợi GitHub trống: chờ Issue `auto-dev`")
        act = self.recent_activity()
        if act:
            return self._idle("active", f"có file vừa sửa {int((time.time() - act[1]) / 60)} phút trước ({act[0]}), chờ yên tĩnh")
        if self.branch() != self.cfg["work_branch"]:
            return self._pause(f"working tree ở nhánh {self.branch()}, cần {self.cfg['work_branch']}")
        bad = self.violations(None)
        if bad:
            return self._pause("; ".join(bad))
        agent, why = self.choose()
        if not agent:
            nxt = min((parse_iso(v) for v in s["cooldown_until"].values() if v), default=None)
            return self._idle("quota", "không AI nào khả dụng: " + "; ".join(f"{k}: {v}" for k, v in why.items())
                              + (f"; thử lại sớm nhất {nxt:%H:%M %d/%m}" if nxt else ""))
        if issue:
            return self.run_agent(agent, self.issue_task(issue), self.cfg["run_timeout_min"], issue=issue)
        task = s["gate"].get("task") or self.cfg.get("default_task")
        return self.run_agent(agent, task, self.cfg["run_timeout_min"])

    @staticmethod
    def issue_task(t: dict) -> str:
        txt = f"GitHub Issue #{t['number']}: {t['title']}\n{t.get('url') or ''}\n\n{t.get('body') or ''}".strip()
        if t.get("no_code"):
            txt += ("\n\nNhãn no-code: KHÔNG sửa, tạo hay xóa file nào được git theo dõi, không commit, không build APK. "
                    "Chỉ đọc, chạy kiểm tra và ghi kết quả vào .autorunner/.")
        return txt

    def tracked_state(self) -> tuple[str, str]:
        return self.git("rev-parse", "HEAD"), self.git("diff", "HEAD", strip=False)

    def _idle(self, code: str, msg: str) -> str:
        self.log(msg)
        self.write_status(msg)
        return code

    def _pause(self, reason: str) -> str:
        self.state["paused"] = reason
        self.save()
        self.log(f"TẠM DỪNG: {reason}", "ERROR")
        self.write_status(f"TẠM DỪNG: {reason}")
        return "paused"

    def run_agent(self, agent: str, task: str, minutes: int, kind: str = "run", issue: dict | None = None) -> str:
        s = self.state
        start = now()
        tracked0 = self.tracked_state()
        if issue:
            n = issue["number"]
            if issue["status"] == "queued":
                self.bridge.update(n, started_at=time.time(), tracked0=list(tracked0))
            issue = self.bridge.update(n, status="running", cycles=issue.get("cycles", 0) + 1)
            self.bridge.mark(n, "running", f"🏃 **RUNNING** · chu kỳ {issue['cycles']} · {agent.capitalize()} bắt đầu "
                             f"{start:%H:%M %d/%m}, dừng cứng {start + dt.timedelta(minutes=minutes):%H:%M}.")
        stamp = start.strftime("%Y%m%d-%H%M%S")
        head0 = self.git("rev-parse", "HEAD")
        main0 = self.ref_sha(self.cfg.get("main_branch", "main"))
        pre = self.snapshot(f"pre-{stamp}")
        emu = self.ensure_emulator()
        log_path = self.home / "logs" / f"{stamp}-{agent}.log"
        self.update_lock(agent=agent, started=iso(start), log=str(log_path))
        self.log(f"bắt đầu chu kỳ {agent} ({kind}, ≤ {minutes} phút, HEAD {head0[:7]}, emulator {emu}"
                 f"{', snapshot ' + pre[:7] if pre else ''})")
        s["current_agent"] = agent
        rec = {"agent": agent, "kind": kind, "start": iso(start), "head_before": head0, "outcome": "running",
               "log": str(log_path)}
        s["runs"].append(rec)
        s["runs"] = s["runs"][-200:]
        self.save()
        self.write_status(f"{agent} đang chạy từ {start:%H:%M}, dừng cứng {start + dt.timedelta(minutes=minutes):%H:%M}")

        code, timed_out, text = self.launch(self.cfg["agents"][agent]["cmd"], self.prompt(agent, start, minutes, task),
                                            log_path, minutes * 60, agent)
        outcome = classify(code, timed_out, text)
        if (self.home / "stop").exists() and outcome != "ok":
            outcome = "stopped"
        end = now()
        head1 = self.git("rev-parse", "HEAD")
        commits = self.git("log", "--oneline", f"{head0}..{head1}") if head1 != head0 else ""
        wip = self.snapshot(f"wip-{stamp}")
        rec.update(end=iso(end), outcome=outcome, exit=code, head_after=head1,
                   minutes=round((end - start).total_seconds() / 60, 1), wip=wip,
                   commits=len(commits.splitlines()) if commits else 0)

        nxt = agent
        other = next((a for a in self.cfg["agents_order"] if a != agent), agent)
        if outcome == "limit":
            self.set_cooldown(agent, text, end, "hết hạn mức giữa chu kỳ")
            s["errors"][agent] = 0
            nxt = other
        elif outcome == "error":
            s["errors"][agent] = s["errors"].get(agent, 0) + 1
            if s["errors"][agent] >= 2:
                s["cooldown_until"][agent] = iso(end + dt.timedelta(minutes=self.cfg["error_cooldown_min"]))
                nxt = other
            self.log(f"{agent} kết thúc lỗi (exit {code}), xem {log_path}", "WARN")
        else:
            s["errors"][agent] = 0
        s["current_agent"] = nxt
        self.save()

        bad = self.violations(main0)
        self.write_note(agent, outcome, rec, commits, nxt)
        self.log(f"kết thúc {agent}: {outcome} sau {rec['minutes']} phút, exit {code}, {rec['commits']} commit, "
                 f"WIP {wip[:7] if wip else '-'}; tiếp theo {nxt}")
        self.publish()
        if not bad and commits:
            rec["push"] = self.safe_push()
            self.save()
        if issue:
            self.finish_issue(issue, agent, outcome, text, commits, bad, nxt)
        self.announce_releases()
        if bad:
            return self._pause("; ".join(bad))
        self.write_status(f"chu kỳ {agent} kết thúc: {outcome}; AI tiếp theo {nxt}")
        return outcome

    def finish_issue(self, issue: dict, agent: str, outcome: str, text: str, commits: str, bad: list, nxt: str) -> None:
        n = issue["number"]
        cur = self.bridge.snapshot()["tasks"][str(n)]
        marker, reason = task_marker(text)
        secrets = local_secret_values(self.repo)
        summary = redact(summary_of(text), secrets)
        clog = "\n".join(f"- `{c}`" for c in commits.splitlines()[:15]) or "- (không có commit mới)"
        if bad:
            self.bridge.mark(n, "blocked", "⛔ **BLOCKED** · vi phạm quy tắc an toàn, Runner đã tạm dừng: " + "; ".join(bad))
            return
        if cur.get("stop"):
            self.bridge.mark(n, "blocked", f"⏹ **BLOCKED** theo lệnh `/stop`. Chu kỳ {agent.capitalize()} đã kết thúc "
                             f"({outcome}); việc dở được lưu snapshot `refs/autorunner/wip-*`.\n\nCommit:\n{clog}")
            return
        if outcome == "ok" and marker == "done":
            self.bridge.mark(n, "testing", "🧪 **TESTING** · kiểm tra quy tắc, chữ ký APK, upload Google Drive…")
            problems = []
            if cur.get("no_code"):
                t0 = tuple(cur.get("tracked0") or ())
                if t0 and tuple(self.tracked_state()) != t0:
                    problems.append("nhiệm vụ no-code nhưng file được git theo dõi đã thay đổi")
            since = cur.get("started_at", 0)
            links, errs = [], []
            for name, e in self.state["releases"].items():
                apk = self.repo / "artifacts" / name
                if apk.exists() and apk.stat().st_mtime >= since:
                    if e.get("link"):
                        links.append(f"- **{e['version']} ({e['build']})**: {e['link']} · SHA-256 `{e['sha256'][:16]}…`")
                    elif e.get("uploaded"):
                        links.append(f"- **{e['version']} ({e['build']})**: Drive đang đồng bộ, link sẽ được bình luận khi xong")
                    else:
                        errs.append(f"{name}: {e.get('error') or e.get('pending') or 'chưa phát hành'}")
            if errs:
                problems.append("APK chưa phát hành được: " + "; ".join(errs))
            if problems:
                self.bridge.mark(n, "blocked", "⛔ **BLOCKED** · " + "; ".join(problems) + f"\n\n<details><summary>Tóm tắt AI</summary>\n\n{summary}\n</details>")
                return
            body = (f"✅ **DONE** · {agent.capitalize()}, {cur.get('cycles', 1)} chu kỳ.\n\n**Commit**\n{clog}\n\n**APK (Google Drive, riêng tư)**\n"
                    + ("\n".join(links) if links else "- Không có APK mới trong nhiệm vụ này.")
                    + f"\n\n<details><summary>Tóm tắt của AI</summary>\n\n{summary}\n</details>")
            self.bridge.mark(n, "done", body, close=True)
            return
        if marker == "blocked" and outcome == "ok":
            self.bridge.mark(n, "blocked", f"⛔ **BLOCKED** · {agent.capitalize()} báo: {reason or 'xem tóm tắt'}\n\n{summary}")
            return
        cap = self.cfg.get("bridge", {}).get("max_cycles_per_task", 24)
        if cur.get("cycles", 0) >= cap:
            self.bridge.mark(n, "blocked", f"⛔ **BLOCKED** · đã dùng {cap} chu kỳ mà chưa xong. Cần người xem lại.")
            return
        why = {"limit": f"{agent.capitalize()} hết hạn mức; trạng thái đã lưu, {nxt.capitalize()} tiếp quản khi khả dụng",
               "timeout": "hết 4 giờ 45 phút của chu kỳ; WIP đã lưu, chu kỳ sau tiếp tục",
               "error": "CLI báo lỗi; thử lại ở chu kỳ sau", "stopped": "STOP_AUTO trên máy",
               "ok": "AI báo còn việc (TASK-CONTINUE)"}.get(outcome, outcome)
        self.bridge.mark(n, "running", f"🔁 Chu kỳ {cur.get('cycles')} kết thúc: {why}.\n\nCommit:\n{clog}"
                         + (f"\n\n<details><summary>Tóm tắt của AI</summary>\n\n{summary}\n</details>" if summary else ""))

    # ---------------------------------------------------------- bàn giao và báo cáo

    def write_note(self, agent: str, outcome: str, rec: dict, commits: str, nxt: str) -> None:
        reason = {"ok": "kết thúc bình thường", "limit": "hết hạn mức giữa chừng, chuyển AI",
                  "timeout": f"chạm giới hạn {self.cfg['run_timeout_min']} phút, bị dừng cứng",
                  "error": "CLI báo lỗi", "stopped": "người dùng STOP_AUTO",
                  "interrupted": "bị ngắt (mất điện/khởi động lại/runner dừng)"}.get(outcome, outcome)
        dirty = self.dirty()
        lines = [f"Chu kỳ trước: {agent.capitalize()}, {rec['start']} → {rec.get('end')}, {reason}.",
                 f"Commit mới trong chu kỳ: {len(commits.splitlines()) if commits else 0}",
                 *(f"  {c}" for c in commits.splitlines()[:20])]
        if dirty:
            lines += [f"Working tree còn {len(dirty)} file sửa dở chưa commit (bản sao: refs/autorunner/{'wip-…'}):",
                      *(f"  {d}" for d in dirty[:30]),
                      "Đọc `git diff`, hoàn thành hoặc hoàn tác có chủ đích, build và kiểm thử trước khi commit."]
        else:
            lines.append("Working tree sạch.")
        lines.append(f"AI kế tiếp: {nxt.capitalize()}.")
        (self.home / "handoff_note.md").write_text("\n".join(lines) + "\n", encoding="utf-8")

    def write_status(self, headline: str) -> None:
        s = self.state
        rows = [f"# EVCarHUD Auto Runner V{VERSION}", "", f"Cập nhật: {iso(now())}", "", f"**{headline}**", "",
                f"- Cổng phát triển: {self.gate_text()}",
                f"- Tạm dừng: {s.get('paused') or 'không'} · STOP: {'có' if (self.home / 'stop').exists() else 'không'}",
                f"- AI ưu tiên kế tiếp: {s.get('current_agent') or self.cfg['agents_order'][0]}"]
        for a in self.cfg["agents_order"]:
            cu = parse_iso(s["cooldown_until"].get(a))
            st = f"chờ hạn mức tới {cu:%H:%M %d/%m}" if cu and cu > now() else "chưa thấy giới hạn"
            lp = s["last_probe"].get(a)
            rows.append(f"- {a}: {st}; hôm nay {self.runs_today(a)} chu kỳ"
                        + (f"; gọi thử gần nhất {lp['time'][11:16]} → {lp['result']}" if lp else ""))
        rows += ["", "## Chu kỳ gần đây", ""]
        rows += [f"- {r['start'][:16]} {r['agent']} [{r.get('kind', 'run')}] → {r['outcome']} "
                 f"({r.get('minutes', '…')} phút, {r.get('commits', 0)} commit)" for r in s["runs"][-10:][::-1]] or ["- (chưa có)"]
        rows += ["", "## Phát hành", ""]
        for n, e in list(s["releases"].items())[-8:]:
                rows.append(f"- {n}: " + (e.get("link") or ("Drive đang đồng bộ" if e.get("uploaded")
                                                       else f"chưa upload ({e.get('error') or e.get('pending')})")))
        (self.home / "STATUS.md").write_text("\n".join(rows) + "\n", encoding="utf-8")


# ================================================================ git hooks

PRE_COMMIT = r"""#!/bin/sh
# EVCarHUD Auto Runner: chặn commit vào main và file cấm
b=$(git rev-parse --abbrev-ref HEAD)
case "$b" in main|master) echo "EVCarHUD: không commit trực tiếp vào $b" >&2; exit 1;; esac
bad=$(git diff --cached --name-only --diff-filter=ACMR | grep -E '(^|/)local\.properties$|^www/here(\..*)?\.local\.js$|^artifacts/.*\.apk$|^android/\.idea/|^node_modules/|\.bak$|^\.autorunner/|rclone\.conf$')
if [ -n "$bad" ]; then echo "EVCarHUD: không commit file cấm:" >&2; echo "$bad" >&2; exit 1; fi
exit 0
"""

PRE_PUSH = r"""#!/bin/sh
# EVCarHUD Auto Runner: chặn push vào main, xóa nhánh và force push
z=0000000000000000000000000000000000000000
while read lref lsha rref rsha; do
  case "$rref" in refs/heads/main|refs/heads/master) echo "EVCarHUD: không push vào ${rref#refs/heads/}" >&2; exit 1;; esac
  [ "$lsha" = "$z" ] && { echo "EVCarHUD: không xóa nhánh từ xa $rref" >&2; exit 1; }
  if [ "$rsha" != "$z" ] && ! git merge-base --is-ancestor "$rsha" "$lsha" 2>/dev/null; then
    echo "EVCarHUD: từ chối force push vào $rref" >&2; exit 1
  fi
done
exit 0
"""


def install_hooks(repo: Path) -> list[str]:
    hooks = Path(subprocess.run(["git", "-C", str(repo), "rev-parse", "--git-path", "hooks"],
                                capture_output=True, text=True).stdout.strip())
    if not hooks.is_absolute():
        hooks = repo / hooks
    hooks.mkdir(parents=True, exist_ok=True)
    done = []
    for name, body in (("pre-commit", PRE_COMMIT), ("pre-push", PRE_PUSH)):
        p = hooks / name
        if p.exists() and "EVCarHUD Auto Runner" not in p.read_text(encoding="utf-8", errors="replace"):
            p.rename(p.with_name(name + ".before-autorunner"))
        p.write_text(body, encoding="utf-8", newline="\n")
        p.chmod(0o755)
        done.append(str(p))
    return done


# ================================================================ CLI


def main(argv: list[str] | None = None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    ap = argparse.ArgumentParser(description="EVCarHUD Auto Runner")
    ap.add_argument("--repo", default=str(DEFAULT_REPO))
    ap.add_argument("--config")
    sub = ap.add_subparsers(dest="cmd", required=True)
    for n in ("tick", "poll", "status", "publish", "probe-agents", "install-hooks", "resume", "release", "start", "stop"):
        sub.add_parser(n)
    a = sub.add_parser("accept"); a.add_argument("version"); a.add_argument("--task")
    h = sub.add_parser("hold"); h.add_argument("reason", nargs="+")
    dv = sub.add_parser("develop", help="mở cổng phát triển khi CHƯA nghiệm thu điện thoại"); dv.add_argument("reason", nargs="*")
    sub.add_parser("report", help="in báo cáo tiến độ như lệnh /status")
    p = sub.add_parser("pause"); p.add_argument("reason", nargs="+")
    c = sub.add_parser("claim"); c.add_argument("who"); c.add_argument("--pid", type=int)
    y = sub.add_parser("cycle", help="một chu kỳ ngắn với nhiệm vụ chỉ định (chạy thử), bỏ qua cổng")
    y.add_argument("agent"); y.add_argument("--minutes", type=int, default=20); y.add_argument("--task-file", required=True)
    args = ap.parse_args(argv)

    r = Runner(Path(args.repo), Path(args.config) if args.config else None)
    s = r.state
    if args.cmd == "tick":
        print(r.tick())
    elif args.cmd == "status":
        info = r.lock_info()
        r.write_status("đang chạy " + info["agent"] if info.get("agent") and pid_alive(info.get("pid")) else "trạng thái")
        print((r.home / "STATUS.md").read_text(encoding="utf-8"))
    elif args.cmd == "poll":
        print("\n".join(r.bridge.poll(force=True)) or "không có sự kiện mới")
    elif args.cmd == "publish":
        if not r.lock():
            print("busy"); return 1
        try:
            print("\n".join(r.publish()) or "không có APK mới cần phát hành")
        finally:
            r.unlock()
    elif args.cmd == "report":
        print(r.progress_report())
    elif args.cmd == "develop":
        s["gate"] = {"state": "develop", "accepted": s["gate"].get("accepted"), "since": iso(now()), "task": s["gate"].get("task"),
                     "reason": " ".join(args.reason) or "chủ dự án cho phép phát triển tiếp khi chưa nghiệm thu điện thoại"}
        r.save(); r.log(f"cổng develop: {s['gate']['reason']} (nghiệm thu điện thoại: {s['gate']['accepted'] or 'CHƯA'})")
    elif args.cmd == "accept":
        s["gate"] = {"state": "open", "accepted": args.version, "since": iso(now()), "task": args.task or s["gate"].get("task")}
        r.save(); r.log(f"cổng mở: người dùng nghiệm thu {args.version}; nhiệm vụ {s['gate']['task'] or r.cfg.get('default_task')}")
    elif args.cmd == "hold":
        s["gate"] = {"state": "hold", "reason": " ".join(args.reason), "since": iso(now()), "task": s["gate"].get("task"),
                     "accepted": s["gate"].get("accepted")}
        r.save(); r.log(f"cổng đóng: {s['gate']['reason']}")
    elif args.cmd == "pause":
        s["paused"] = " ".join(args.reason); r.save(); r.log(f"tạm dừng: {s['paused']}")
    elif args.cmd == "resume":
        s["paused"] = None; r.save(); r.log("tiếp tục sau tạm dừng")
    elif args.cmd == "claim":
        s["claim"] = {"who": args.who, "pid": args.pid, "since": iso(now())}; r.save(); r.log(f"{args.who} giữ working tree")
    elif args.cmd == "release":
        s["claim"] = None; r.save(); r.log("trả working tree")
    elif args.cmd == "start":
        (r.home / "stop").unlink(missing_ok=True); r.log("START_AUTO")
    elif args.cmd == "stop":
        (r.home / "stop").write_text(iso(now()) or "", encoding="utf-8")
        info = r.lock_info()
        if info.get("child") and pid_alive(info.get("pid")):
            r.log(f"STOP_AUTO: dừng {info.get('agent') or 'tiến trình'} pid {info['child']}", "WARN")
            kill_tree(info["child"])
        else:
            r.log("STOP_AUTO: không có chu kỳ nào đang chạy")
    elif args.cmd == "install-hooks":
        print("\n".join(install_hooks(r.repo)))
    elif args.cmd == "probe-agents":
        if not r.lock():
            print("busy"); return 1
        try:
            for agent in r.cfg["agents_order"]:
                t0 = time.time()
                res = r.probe(agent)
                print(f"{agent}: {res} ({time.time() - t0:.0f}s)")
        finally:
            r.unlock()
    elif args.cmd == "cycle":
        if not r.lock():
            print("busy"); return 1
        try:
            if r.recent_activity() and r.cfg.get("quiet_minutes", 0) > 0:
                print("có người đang sửa working tree, không chạy"); return 1
            if r.probe(args.agent) != "ok":
                print(f"{args.agent} không khả dụng: {s['last_probe'][args.agent]}"); return 1
            task = Path(args.task_file).read_text(encoding="utf-8")
            print(r.run_agent(args.agent, task, args.minutes, kind="test"))
        finally:
            r.unlock()
    return 0


if __name__ == "__main__":
    sys.exit(main())
