"""Kho Git, checkpoint cục bộ và phát hành tương thích V1.1."""
import fnmatch
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import sys
import tempfile
import time
import uuid

from owned import bounded

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from runner import (Runner, SECRET_RE, FORBIDDEN_NAMES, local_secret_values, now, iso, sha256)

APK = re.compile(r"LANE-R(\d+)\.(\d+)-(\d+)-test\.apk")
BLOCK = re.compile(r"(^|/)(artifacts|\.idea|node_modules|\.autorunner|\.git)(/|$)|\.(bak|apk)$", re.I)


def atomic(path, data):
    path.parent.mkdir(exist_ok=True, parents=True)
    tmp = path.with_name(uuid.uuid4().hex + ".tmp")
    with tmp.open("x", encoding="utf-8") as f:
        f.write(data if isinstance(data, str) else json.dumps(data, ensure_ascii=False, indent=2))
        f.flush()
        os.fsync(f.fileno())
    for attempt in range(5):
        try:
            os.replace(tmp, path)
            return
        except PermissionError:
            if attempt == 4:
                raise
            time.sleep(.1)


def load(path, default):
    return json.loads(path.read_bytes()) if path.exists() else default


def drive_match(path, digest, base=None):
    """DriveFS thật, có chủ sở hữu, đúng cha, kích thước và chuỗi MD5 trong metadata."""
    base = base or Path(os.path.expandvars(r"%LOCALAPPDATA%\Google\DriveFS"))
    hits = set()
    for db in base.glob("*/metadata_sqlite_db"):
        con = sqlite3.connect(f"file:{db.as_posix()}?mode=ro", uri=True, timeout=5)
        try:
            rows = con.execute(
                """SELECT f.id FROM items f JOIN stable_parents p ON p.item_stable_id=f.stable_id
                   JOIN items d ON d.stable_id=p.parent_stable_id
                   WHERE f.local_title=? AND f.file_size=? AND d.local_title=?
                   AND f.trashed=0 AND f.is_tombstone=0 AND f.is_owner=1 AND d.is_owner=1
                   AND d.trashed=0 AND d.is_tombstone=0 AND NOT coalesce(f.team_drive_stable_id,0)
                   AND instr(cast(f.proto as blob),?)>0""",
                (path.name, path.stat().st_size, path.parent.name, digest.encode("ascii")))
            for (fid,) in rows:
                if fid and not fid.startswith("local") and re.fullmatch("[A-Za-z0-9_-]{12,}", fid):
                    hits.add(fid)
        finally:
            con.close()
    return next(iter(hits)) if len(hits) == 1 else None


class Workspace(Runner):
    def __init__(self, repo):
        self.v1 = repo / ".autorunner"
        super().__init__(repo, home=self.v1 / "v2")
        self.env_git = {**os.environ, "GIT_TERMINAL_PROMPT": "0", "GCM_INTERACTIVE": "never"}

    def git(self, *args, check=True, strip=True):
        r = bounded(["git", "-c", "core.quotepath=false", *args], self.repo, self.env_git,
                    300 if args[0] in ("fetch", "push") else 60)
        if check and r.returncode:
            raise RuntimeError("Git " + args[0])
        return r.stdout.strip() if strip else r.stdout

    def claim(self):
        state = load(self.v1 / "state.json", {})
        return bool(state.get("claim") or state.get("paused") or (self.v1 / "stop").exists())

    def recent(self):
        patterns = self.cfg["activity_ignore"]
        cutoff = time.time() - self.cfg["quiet_minutes"] * 60
        recent = {}
        for root, dirs, files in os.walk(self.repo):
            rel = Path(root).relative_to(self.repo)
            def ignore(name):
                return any(fnmatch.fnmatch(name, p) or fnmatch.fnmatch((rel / name).as_posix(), p)
                           for p in patterns)
            dirs[:] = [d for d in dirs if not ignore(d)]
            for name in files:
                if not ignore(name):
                    f = rel / name
                    try:
                        stat = (self.repo / f).stat()
                    except FileNotFoundError:
                        continue
                    if stat.st_mtime > cutoff:
                        recent[f.as_posix()] = [stat.st_mtime_ns, stat.st_size]
        return recent

    def guard(self, state):
        if self.claim():
            return True
        prior = state.get("runner_edits", {})
        return any(prior.get(k) != v for k, v in self.recent().items())

    def apks(self):
        return {p.name: p.stat().st_size for p in (self.repo / "artifacts").glob("LANE-R*-test.apk")
                if APK.fullmatch(p.name)}

    def inventory(self):
        # Không ghi nội dung diff/khóa vào JSON, không đẩy snapshot lên GitHub.
        raw = self.git("status", "--porcelain=v1", "-z", "--untracked-files=all", strip=False)
        return dict(branch=self.branch(), head=self.git("rev-parse", "HEAD"),
                    main=self.ref_sha(self.cfg["main_branch"]), files=raw.rstrip("\0").split("\0") if raw else [],
                    diff=hashlib.sha256(self.git("diff", "HEAD", "--binary", strip=False).encode()).hexdigest(),
                    apks=self.apks())

    def checkpoint(self, state, outcome):
        before = state["before"]
        inv = self.inventory()
        changed = sorted(set(inv["apks"]) - set(before["apks"]))
        safe = (inv["branch"] == self.cfg["work_branch"] and before["main"] == inv["main"] and
                all(inv["apks"].get(k) == size for k, size in before["apks"].items()))
        if state["no_code"]:
            safe = safe and inv == before
        key = uuid.uuid4().hex
        snapshot = self.snapshot("wip-v2-" + key) if safe else None
        recent = self.recent()
        # Chỉ nhận các file có thay đổi Git trong phiên giữ khóa, giữ guard cho file khác.
        committed = self.git("diff", "--name-only", "-z", before["head"], inv["head"], strip=False).split("\0")
        touched = set(committed) | {v[3:] for v in set(inv["files"]) - set(before["files"])}
        own = state.get("runner_edits", {})
        if not self.claim() and outcome != "interrupted":
            state["runner_edits"] = {k: v for k, v in recent.items() if k in touched or own.get(k) == v}
        notes = sorted(self.repo.glob("HANDOFF_*.md"), key=lambda x: x.stat().st_mtime)
        cp = dict(**inv, issue=int(state["active"]), agent=state["agent"], outcome=outcome,
                  tracked_snapshot=snapshot, new_apks=changed, test=state.get("test") or "NOT TESTED",
                  build=state.get("build") or "NOT TESTED", time=iso(now()),
                  next_action="Đọc git diff, kiểm tệp mới và tiếp tục Issue theo HANDOFF nếu còn việc",
                  handoff=notes[-1].name if notes else None, progress="AUTO_PROGRESS.md")
        atomic(self.home / "checkpoints" / (key + ".json"), cp)
        atomic(self.home / "handoff_note.md",
               f"Checkpoint {key} · #{cp['issue']} · {cp['agent']} · {outcome}\n"
               f"HEAD {inv['head']} · {len(inv['files'])} mục Git, gồm tệp chưa theo dõi. "
               f"Xem .autorunner/v2/checkpoints/{key}.json tại máy.\n"
               f"Build {cp['build']} · test {cp['test']} · {cp['handoff']} · AUTO_PROGRESS.md\n"
               f"{cp['next_action']}. Giữ nguyên tệp chưa theo dõi của người dùng.\n")
        state.update(head=inv["head"], checkpoint=key)
        return safe, changed

    def publish_git(self, head):
        if not self.cfg["push"].get("enabled"):
            return True
        branch = self.cfg["work_branch"]
        if self.branch() != branch or branch in ("main", "master") or head != self.git("rev-parse", "HEAD"):
            return False
        remote = self.cfg["push"]["remote"]
        url = self.git("remote", "get-url", "--push", remote)
        if url.removesuffix(".git") not in ("https://github.com/" + self.cfg["bridge"]["repo"],
                                           "git@github.com:" + self.cfg["bridge"]["repo"]):
            return False
        self.git("fetch", remote, branch)
        base = self.git("rev-parse", "FETCH_HEAD")
        if base == head:
            return True
        if self.git("merge-base", base, head) != base:
            return False
        span = base + ".." + head
        names = self.git("log", "--no-renames", "--name-only", "--format=", span).splitlines()
        if any(BLOCK.search(f) or FORBIDDEN_NAMES.search(f) for f in names):
            return False
        patch = self.git("log", "--no-renames", "--format=%B", "-p", span)
        if (SECRET_RE.search(patch) or any(v in patch for v in local_secret_values(self.repo))
                or "Binary files " in patch or self.git("rev-list", "--merges", span)):
            return False
        self.git("push", remote, head + ":refs/heads/" + branch)
        return True

    def verify_signature(self, apk):
        sdk = Path(os.path.expandvars(self.cfg["emulator"]["sdk"]))
        jar = sorted((sdk / "build-tools").glob("*/lib/apksigner.jar"))[-1]
        java = Path(self.cfg["java_home"]) / "bin/java.exe"
        r = bounded([str(java), "-jar", str(jar), "verify", "--verbose", str(apk)], self.repo, self.env(), 180)
        return not r.returncode and "Verified using v2 scheme (APK Signature Scheme v2): true" in r.stdout, r.stdout

    def committed_apk(self, name):
        m = APK.fullmatch(name)
        if not m:
            return False
        version = f"R{m[1]}.{m[2]}"
        if not any(line.startswith(version + " ") for line in self.git("log", "-200", "--format=%s").splitlines()):
            return False
        for doc in (f"HANDOFF_{version}.md", "AUTO_PROGRESS.md"):
            if not self.ref_sha("HEAD:" + doc) or self.git("diff", "HEAD", "--", doc):
                return False
        return True

    def publish_apk(self, name):
        # Dùng Drive Desktop của phiên Windows hiện tại, không chuyển sang tài khoản khác.
        match = APK.fullmatch(name)
        backend, folder = self.backend()
        if not match or backend != "folder" or not folder:
            return False
        root = Path(folder) / self.cfg["release"]["root"]
        if not root.is_dir() or not (self.home / "private-drive.confirmed").exists():
            return False
        a, b, build = match.groups()
        apk = self.repo / "artifacts" / name
        if not self.committed_apk(name) or apk.is_symlink() or not apk.is_file():
            return False
        dest = root / f"R{a}.{b} ({int(build)})"
        path = dest / name
        if not path.exists():
            # V1 package() tái tạo thư mục đầu ra. Cô lập trong thư mục mới, không chạm bản cũ.
            with tempfile.TemporaryDirectory(dir=self.home) as tmp:
                original = self.home
                try:
                    self.home = Path(tmp)
                    bundle, meta = self.package(apk)
                finally:
                    self.home = original
                dest.mkdir(exist_ok=True)
                for f in sorted(bundle.rglob("*"), key=lambda p: p.name == name):
                    if not f.is_file():
                        continue
                    target = dest / f.relative_to(bundle)
                    target.parent.mkdir(parents=True, exist_ok=True)
                    if not target.exists():
                        with target.open("xb") as out, f.open("rb") as src:
                            shutil.copyfileobj(src, out)
                    if sha256(target) != sha256(f):
                        raise FileExistsError("Trùng phiên bản khác checksum")
        else:
            if not self.verify_signature(apk)[0] or not all((dest / f).is_file() for f in
                    ("SHA256.txt", "TEST_REPORT.md", "CHANGELOG.md", f"HANDOFF_R{a}.{b}.md")):
                return False
            meta = dict(version=f"R{a}.{b}", build=int(build), size=apk.stat().st_size,
                        folder=dest.name, sha256=sha256(apk))
        if sha256(path) != meta["sha256"]:
            raise FileExistsError("Checksum Drive")
        with apk.open("rb") as f:
            fid = drive_match(path, hashlib.file_digest(f, "md5").hexdigest())
        if not fid:
            return False
        meta.update(link=f"https://drive.google.com/file/d/{fid}/view", time=iso(now()))
        self.state["releases"][name] = meta
        self.write_latest()
        atomic(self.state_path, self.state)
        return True
