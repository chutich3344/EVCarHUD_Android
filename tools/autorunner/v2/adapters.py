"""Adapters CLI, không ghi stdout, stderr, đối số công cụ hay nội dung hội thoại."""
import datetime as dt
import json
import os
import queue
import re
import shutil
import subprocess as sp
import threading
import time

from owned import Tree, bounded

AGENTS = ("codex", "claude")
PROBE = "Reply only PONG. No tools. Do not read or modify files."
QUOTA = re.compile(
    r"(?:you(?:'ve| have) hit your |hit your |reached your )?(?:5[- ]hour |weekly |session |usage )limit"
    r"(?: reached| exceeded)?|you(?:'ve| have) hit your limit|insufficient_quota|quota exceeded|"
    r"usage_limit_reached|exceeded your (?:current )?quota|out of credits|credit balance is too low", re.I)
RESET = re.compile(r"(?:resets?|try again|available again)\s+(?:at |on )?"
                   r"(?:(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\s+\d{1,2},? "
                   r"(?:\d{4},? )?(?:at )?)?\d{1,2}(?::\d\d)?\s*(?:[ap]m)?"
                   r"(?:\s*\((?:Asia/Ho_Chi_Minh|UTC)\))?", re.I)
RELATIVE = re.compile(r"(?:resets?|try again|available again) in "
                      r"((?:\d{1,5}\s*(?:days?|hours?|hrs?|minutes?|mins?|seconds?|secs?|[dhms])\b[, ]*(?:and )?)+)", re.I)
TOOL_LIMITS = {"build": 45 * 60, "test": 90 * 60, "shell": 20 * 60, "tool": 20 * 60, "emulator": 45}


def environment(cfg):
    blocked = set(cfg["strip_env"])
    return {**{k: v for k, v in os.environ.items() if k.upper() not in blocked and
               not k.upper().startswith(("ANTHROPIC_", "OPENAI_", "AZURE_OPENAI_", "CLAUDE_CODE_USE_",
                                         "CLAUDE_CODE_OAUTH", "CODEX_API_", "GH_TOKEN", "GITHUB_TOKEN"))},
            "EVCARHUD_AUTORUNNER": "1", "PYTHONUTF8": "1"}


def command(agent, cwd, cfg, probe, read_only=False):
    exe = shutil.which(agent)
    if not exe:
        raise FileNotFoundError(agent)
    cmd = (["cmd.exe", "/d", "/c", exe] if exe.lower().endswith((".cmd", ".bat")) else [exe])
    if agent == "codex":
        args = (["--sandbox", "read-only", "--skip-git-repo-check", "--ephemeral"]
                if probe or read_only else ["--approve-for-me"])
        return cmd + ["exec", "--json", "--ignore-user-config", *args, "-C", str(cwd), "-"]
    args = (["--permission-mode", "plan", "--tools", "", "--disable-slash-commands"]
            if probe else ["--permission-mode", "plan", "--tools", "Read,Grep,Glob", "--disable-slash-commands"]
            if read_only else cfg["agents"]["claude"]["cmd"][4:])
    return cmd + ["-p", "--output-format", "stream-json", "--verbose", "--no-session-persistence",
                  "--setting-sources", "", "--strict-mcp-config", *args]


def authenticated(agent, cwd, cfg):
    cmd = command(agent, cwd, cfg, True)
    prefix = cmd[:cmd.index("exec" if agent == "codex" else "-p")]
    check = ["login", "status"] if agent == "codex" else ["auth", "status"]
    r = bounded(prefix + check, cwd, environment(cfg), 25)
    if r.returncode:
        return False
    if agent == "codex":
        return bool(re.search(r"(?im)^Logged in using ChatGPT\s*$", r.stdout + r.stderr))
    d = json.loads(r.stdout)
    return (d.get("loggedIn") and d.get("authMethod") == "claude.ai" and
            d.get("apiProvider") == "firstParty" and bool(d.get("subscriptionType")))


def reset_info(text, now):
    """Lưu phần khớp mẫu, không sao chép nguyên văn lỗi API."""
    # Codex 0.177: "try again at Dec 16th, 2026 2:13 AM." (giờ máy, thứ tự ngày có hậu tố).
    text = re.sub(r"\b(\d{1,2})(?:st|nd|rd|th)\b", r"\1", text)
    m = re.search(r"(?:limit reached\||resets?_at[\"': =]+)(\d{10})\b", text, re.I)
    if m:
        return int(m[1]), m[0]
    m = RELATIVE.search(text)
    if m:
        secs = sum(int(n) * dict(d=86400, h=3600, m=60, s=1)[u.lower()]
                   for n, u in re.findall(r"(\d+)\s*([dhms])", m[1], re.I))
        return now + secs, m[0].strip()
    m = RESET.search(text)
    if not m:
        return None, None
    hint = m[0].strip()
    tail = text[m.end():].lstrip()
    if tail.startswith("(") or re.match(r"(?:[A-Z]{2,5}\b|[+-]\d\d)", tail):
        return None, hint
    tz = (dt.timezone.utc if "(UTC)" in hint else
          dt.timezone(dt.timedelta(hours=7)) if "Asia/Ho_Chi_Minh" in hint else None)
    ref = dt.datetime.fromtimestamp(now, tz).astimezone(tz)
    clock = re.search(r"(\d{1,2})(?::(\d\d))?\s*([ap]m)?(?:\s*\(|$)", hint, re.I)
    if not clock or not (clock[2] or clock[3]):
        return None, hint
    hour = int(clock[1])
    if clock[3]:
        hour = hour % 12 + (12 if clock[3].lower() == "pm" else 0)
    try:
        target = ref.replace(hour=hour, minute=int(clock[2] or 0), second=0, microsecond=0)
        date = re.search(r"([A-Za-z]{3})[a-z]* (\d{1,2}),? (?:([0-9]{4}),? )?(?:at )?$", hint[:clock.start()])
        if date:
            month = "jan feb mar apr may jun jul aug sep oct nov dec".split().index(date[1].lower()) + 1
            target = target.replace(month=month, day=int(date[2]), year=int(date[3] or ref.year))
            if target < ref and not date[3] and month < ref.month:
                target = target.replace(year=ref.year + 1)
        elif target <= ref:
            target += dt.timedelta(days=1)
        return target.timestamp(), hint
    except ValueError:
        return None, hint


def category(name, cmd):
    if name.lower() not in ("bash", "powershell", "command_execution", "shell", "exec_command"):
        return "tool"
    if re.search(r"\bemulator(?:\.exe)?[\"']?\s+(?:-avd\b|@)|\bwait-process\b.*\bemulator\b", cmd, re.I):
        return "emulator"
    if re.search(r"gradlew|tools[/\\]build\.sh|assembleDebug", cmd, re.I):
        return "build"
    if re.search(r"probe\.py|unittest|instrument\b|ab\.sh|proto_ab|screenrecord|pytest", cmd, re.I):
        return "test"
    return "shell"


class Stream:
    def __init__(self, emit, limits=None):
        self.emit = emit
        self.limits = limits or TOOL_LIMITS
        self.active = {}
        self.errors = ""
        self.final = ""
        self.failed = self.rejected = False
        self.quota = {}
        self.structured = False

    def start(self, key, name, cmd):
        kind = category(str(name), str(cmd))
        self.active.setdefault(key, (kind, time.monotonic()))
        self.emit("start", kind)

    def finish(self, key, err):
        kind, _ = self.active.pop(key, ("tool", 0))
        self.emit("fail" if err else "finish", kind)

    def deadline(self):
        for kind, start in self.active.values():
            if time.monotonic() - start > self.limits[kind]:
                return "foreground_emulator" if kind == "emulator" else "timeout_" + kind

    def feed(self, raw, stderr=False):
        if stderr:
            self.errors = (self.errors + raw)[-8192:]
            return
        try:
            d = json.loads(raw)
        except ValueError:
            return
        if not isinstance(d, dict):
            return
        t = d.get("type")
        i = d.get("item") or {}
        if t == "rate_limit_event":
            info = d.get("rate_limit_info") or {}
            kind = info.get("rateLimitType")
            if kind in ("five_hour", "seven_day", "seven_day_opus", "seven_day_sonnet"):
                self.quota["scope"] = kind
            stamp = info.get("resetsAt")
            if isinstance(stamp, (int, float)) and 1e9 <= stamp < 1e10:
                self.quota["reset"] = stamp
            if info.get("status") == "rejected":
                self.rejected = True
            self.emit("quota_info", "")
        elif t in ("turn.failed", "error") or (t == "result" and d.get("is_error")):
            self.errors = (self.errors + json.dumps(d))[-16384:]
            self.failed = t != "error" or self.failed
        elif t == "result":
            self.final = str(d.get("result", ""))
            self.structured = True
        elif t == "item.completed" and i.get("type") == "agent_message":
            self.final = str(i.get("text", ""))
            self.structured = True
        elif t in ("item.started", "item.completed") and i.get("type") in (
                "command_execution", "mcp_tool_call", "file_change", "web_search", "dynamic_tool_call"):
            if t.endswith("started"):
                self.start(i.get("id"), i["type"], i.get("command", ""))
            else:
                self.finish(i.get("id"), i.get("exit_code") or i.get("status") == "failed")
        elif t in ("assistant", "user"):
            for block in (d.get("message") or {}).get("content", []):
                if not isinstance(block, dict):
                    continue
                if block.get("type") == "tool_use":
                    self.start(block.get("id"), block.get("name"), (block.get("input") or {}).get("command", ""))
                elif block.get("type") == "tool_result":
                    self.finish(block.get("tool_use_id"), block.get("is_error"))
        elif t not in ("thread.started", "turn.started", "turn.completed", "system"):
            return
        self.emit("progress", "")

    def result(self, code, probe):
        if self.rejected or self.failed or code or (not self.structured and self.errors):
            m = QUOTA.search(self.errors)
            if self.rejected or m:
                stamp, hint = reset_info(self.errors, time.time())
                if stamp:
                    self.quota["reset"] = stamp
                if hint:
                    self.quota["hint"] = hint
                self.quota["signal"] = m[0] if m else "rejected"
                if re.search(r"weekly|seven_day", self.errors, re.I):
                    self.quota["scope"] = "seven_day"
                return "quota"
            if re.search(r"permission|denied|unauthorized|forbidden|not logged in|401|403", self.errors, re.I):
                return "permission"
            if re.search(r"429|5\d\d\b|overloaded|rate.?limit|temporar|network|connection|timed out", self.errors, re.I):
                return "transient"
            return "crash"
        if not self.structured:
            return "protocol"
        if probe:
            return "pong" if self.final.strip().upper() == "PONG" else "protocol"
        marker = (self.final.strip().splitlines() or [""])[-1].strip()
        if marker.startswith("TASK-BLOCKED:"):
            return "blocked"
        return {"TASK-DONE": "done", "TASK-CONTINUE": "continue"}.get(marker, "protocol")


def stream(cmd, cwd, env, prompt, timeout, emit, probe=False, limits=None, cancel=None):
    events = queue.Queue(128)
    parser = Stream(emit, limits)
    end = time.monotonic() + timeout
    stopped = threading.Event()

    def read(pipe, err):
        while not stopped.is_set():
            line = pipe.readline(2 << 20)
            item = (err, line.decode("utf-8", "replace")) if line else None
            while not stopped.is_set():
                try:
                    events.put(item, timeout=.2)
                    break
                except queue.Full:
                    continue
            if not line:
                break

    def send(pipe):
        try:
            with pipe:
                pipe.write(b"!" + prompt.encode("utf-8"))
        except (OSError, ValueError):
            pass

    with Tree(cmd, cwd, env) as tree:
        p = tree.p
        for pipe, err in ((p.stdout, False), (p.stderr, True)):
            threading.Thread(target=read, args=(pipe, err), daemon=True).start()
        threading.Thread(target=send, args=(p.stdin,), daemon=True).start()
        eof, exited = 0, None
        try:
            while True:
                if cancel and cancel.is_set():
                    return "interrupted", {}
                if time.monotonic() >= end:
                    return "timeout", {}
                if p.poll() is not None:
                    if exited is None:
                        exited = time.monotonic()
                        # A grandchild can keep stdout open past the CLI exit.
                        tree.end_remaining()
                    if eof == 2 or time.monotonic() - exited > 3:
                        return parser.result(p.returncode, probe), parser.quota
                elif why := parser.deadline():
                    return why, {}
                try:
                    msg = events.get(timeout=.15)
                except queue.Empty:
                    continue
                if msg is None:
                    eof += 1
                else:
                    parser.feed(msg[1], msg[0])
        finally:
            stopped.set()


def run(agent, cwd, cfg, prompt, timeout, emit, probe=False, read_only=False, cancel=None):
    try:
        if not authenticated(agent, cwd, cfg):
            return "permission", {}
        return stream(command(agent, cwd, cfg, probe, read_only), cwd, environment(cfg),
                      prompt, timeout, emit, probe, cancel=cancel)
    except sp.TimeoutExpired:
        return "timeout", {}
    except (FileNotFoundError, PermissionError):
        return "permission", {}
    except (OSError, ValueError, TypeError, AttributeError):
        return "protocol", {}
