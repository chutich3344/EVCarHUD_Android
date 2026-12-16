"""VF7 riêng. Không dùng adb emu kill, taskkill hoặc PID tìm theo tên."""
import os
from pathlib import Path
import socket
import subprocess as sp
import time

from owned import Tree, bounded


class Device:
    def __init__(self, cfg, cwd):
        self.cfg, self.cwd = cfg, cwd
        self.sdk = Path(os.path.expandvars(cfg["sdk"]))
        self.serial = cfg["serial"]
        self.tree = None
        self.server = None

    def ensure_adb(self, deadline):
        # Nếu adb tự khởi động server bên trong một Job ngắn, đóng Job sẽ mất server.
        while time.monotonic() < deadline:
            try:
                with socket.create_connection(("127.0.0.1", 5037), timeout=1):
                    return
            except OSError:
                if self.server is None:
                    self.server = Tree([str(self.sdk / "platform-tools/adb.exe"), "nodaemon", "server"],
                                       self.cwd, dict(os.environ), detached=True)
                    with self.server.p.stdin as pipe:
                        pipe.write(b"!")
                time.sleep(.2)
        raise TimeoutError("ADB server")

    def adb(self, *args, deadline):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("ADB")
        try:
            r = bounded([str(self.sdk / "platform-tools/adb.exe"), *args],
                        self.cwd, dict(os.environ), min(10, remaining))
        except sp.TimeoutExpired as ex:
            raise TimeoutError("ADB") from ex
        return r.stdout.strip() if not r.returncode else ""

    def ready(self, deadline):
        if self.adb("-s", self.serial, "shell", "getprop", "sys.boot_completed", deadline=deadline) != "1":
            return False
        name = self.adb("-s", self.serial, "emu", "avd", "name", deadline=deadline)
        if not name or name.splitlines()[0].strip() != self.cfg["avd"]:
            raise PermissionError("AVD khác")
        return self.adb("-s", self.serial, "shell", "pm", "path", "android",
                        deadline=deadline).startswith("package:")

    def prepare(self, timeout=300):
        if not self.cfg.get("ensure"):
            return
        deadline = time.monotonic() + timeout
        self.ensure_adb(min(deadline, time.monotonic() + 15))
        devices = self.adb("devices", deadline=deadline)
        if not devices.startswith("List of devices attached"):
            raise ConnectionError("ADB")
        present = any(line.split()[:1] == [self.serial] for line in devices.splitlines())
        if not present:
            cmd = [str(self.sdk / "emulator/emulator.exe"), "-avd", self.cfg["avd"], "-port",
                   self.serial.split("-")[1], "-no-window", "-no-snapshot", "-no-audio",
                   "-gpu", self.cfg["gpu"]]
            self.tree = Tree(cmd, self.cwd, dict(os.environ), detached=True)
            with self.tree.p.stdin as pipe:
                pipe.write(b"!")
        while time.monotonic() < deadline:
            if self.tree and not self.tree.active():
                raise ConnectionError("VF7")
            if self.ready(deadline):
                return
            time.sleep(min(3, max(0, deadline - time.monotonic())))
        raise TimeoutError("VF7")

    def close(self):
        try:
            if self.tree:
                self.tree.stop()
                self.tree = None
        finally:
            if self.server:
                self.server.stop()
                self.server = None
