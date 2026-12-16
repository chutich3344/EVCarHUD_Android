"""Điểm vào V2.0. monitor và check chỉ đọc."""
import argparse
import datetime as dt
import os
from pathlib import Path
import sys
import tempfile
import time

from control import Busy, Controller, initial, owner, working_lock
from workspace import Workspace, atomic, load, now, iso
import adapters

REPO = Path(__file__).resolve().parents[3]
V1 = REPO / ".autorunner"
HOME = V1 / "v2"


def monitor(home, once=False):
    path = home / "LIVE.md"
    while True:
        if path.is_file():
            age = max(0, time.time() - path.stat().st_mtime)
            title = "MẤT NHỊP" if age > 60 else "Tín hiệu gần nhất"
            message = f"{title} · {int(age)} s trước\n" + path.read_text(encoding="utf-8")
        else:
            message = "Chưa có nhịp V2.0. V1.1 dùng STATUS_AUTO.cmd."
        print(message, flush=True)
        if once:
            return
        time.sleep(10)


def preflight(repo, root):
    if any((root / n).exists() for n in ("lock", "bridge.lock", "stop")):
        raise Busy("Còn khóa hoặc STOP V1")
    state = load(root / "state.json", {})
    if state.get("claim") or state.get("paused") or any(
            r["outcome"] == "running" for r in state.get("runs", [])):
        raise Busy("Chưa bàn giao V1")
    if any(t["status"] in ("running", "testing")
           for t in load(root / "bridge.json", {}).get("tasks", {}).values()):
        raise Busy("Còn Issue V1 chưa kết thúc")
    if any(r.get("uploaded") and not r.get("link") for r in state.get("releases", {}).values()):
        raise Busy("Đợi Drive V1")
    if not (repo / "tools/autorunner/config.json").is_file():
        raise Busy("Sai thư mục")


def migrate(w):
    if w.violations(None) or w.claim() or w.dirty():
        raise Busy("Sai nhánh, có thay đổi hoặc có người giữ cây")
    prev = load(w.v1 / "state.json", {})
    state = initial(w)
    if (w.home / "control.json").exists():
        if not (w.home / "rolled-back").exists():
            raise Busy("V2 đã được khởi tạo")
        archive = w.home / ("control-" + str(time.time_ns()) + ".json")
        (w.home / "control.json").rename(archive)
    atomic(w.home / "state.json", dict(releases=prev.get("releases", {})))
    atomic(w.home / "control.json", state)
    atomic(w.home / "private-drive.confirmed", iso(now()))
    for p in ("drain", "rolled-back"):
        (w.home / p).unlink(missing_ok=True)


def export(w):
    """Chuyển ngược khi cả hai lịch đang tắt. Không xuất nội dung AI, không tải tệp."""
    s = load(w.home / "control.json", {})
    if (not (w.home / "drain").is_file() or s.get("phase") != "halt" or s.get("active")
            or s.get("publish") or s.get("unsafe") or w.claim() or w.dirty()):
        raise Busy("Chưa dừng an toàn")
    old = load(w.v1 / "state.json", {})
    bridge = load(w.v1 / "bridge.json", {})
    archive = w.home / ("rollback-" + str(time.time_ns()))
    atomic(archive / "state.json", old)
    atomic(archive / "bridge.json", bridge)
    bridge["paused"] = "V2 /pause" if s.get("paused") else None
    bridge["seen_comments"] = sorted(map(int, s["audit"]))
    bridge["gate"] = dict(state=s["gate"], since=time.time(), by="V2", reason="V2 rollback")
    for n, t in s["tasks"].items():
        previous = bridge.setdefault("tasks", {}).setdefault(n, {})
        previous.update({k: t[k] for k in ("number", "body", "title", "url", "cycles",
                                           "no_code", "status", "stop") if k in t})
        previous.setdefault("queued_at", time.time())
    old["current_agent"] = s["next"]
    old["cooldown_until"] = {a: iso(dt.datetime.fromtimestamp(q["until"]).astimezone())
                             for a, q in s["agents"].items() if q["until"]}
    old["releases"] = w.state["releases"]
    atomic(w.v1 / "state.json", old)
    atomic(w.v1 / "bridge.json", bridge)
    atomic(w.home / "rolled-back", iso(now()))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["monitor", "once", "check", "migrate", "export", "serve", "smoke"])
    action = parser.parse_args().action
    if action in ("monitor", "once"):
        return monitor(HOME, action == "once")
    if action in ("check", "migrate", "export"):
        preflight(REPO, V1)
        if action == "check":
            return
    if action == "smoke":
        cfg = load(REPO / "tools/autorunner/config.json", {})
        for a in adapters.AGENTS:
            with tempfile.TemporaryDirectory() as tmp:
                result, info = adapters.run(a, tmp, cfg, adapters.PROBE, 90, lambda *_: None, True)
            print(a, result, info)
        return
    if os.name != "nt" or os.getenv("EVCARHUD_V2_LAUNCH") != "scheduler":
        raise Busy("Dùng AUTO_RUNNER_V2.ps1 trên Windows")
    with owner(HOME / "owner"):
        if action == "serve":
            if ((HOME / "drain").exists() or not (HOME / "control.json").is_file()
                    or (HOME / "rolled-back").exists()):
                return
            return Controller(Workspace(REPO)).serve()
        with working_lock(V1):
            w = Workspace(REPO)
            if action == "migrate":
                migrate(w)
            else:
                export(w)


if __name__ == "__main__":
    try:
        main()
    except Busy as e:
        print("Bận hoặc chưa đủ điều kiện.", str(e))
        sys.exit(2)
