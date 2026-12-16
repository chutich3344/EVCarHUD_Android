"""Cây tiến trình thuộc Runner. Chỉ cấp stdin sau khi đã vào Windows Job."""
import ctypes as ct
import os
import signal
import subprocess as sp
import sys
import time

if os.name == "nt":
    from ctypes import wintypes as w

    class Limits(ct.Structure):
        _fields_ = [("process", ct.c_int64), ("job", ct.c_int64), ("flags", w.DWORD),
                    ("min", ct.c_size_t), ("max", ct.c_size_t), ("active", w.DWORD),
                    ("affinity", ct.c_size_t), ("priority", w.DWORD), ("scheduling", w.DWORD),
                    ("io", ct.c_uint64 * 6), ("memory", ct.c_size_t * 4)]

    class Accounting(ct.Structure):
        _fields_ = [("times", ct.c_int64 * 4), ("faults", w.DWORD), ("total", w.DWORD),
                    ("active", w.DWORD), ("terminated", w.DWORD)]

    kernel = ct.WinDLL("kernel32", use_last_error=True)

    def api(name, result, *args):
        fn = getattr(kernel, name)
        fn.restype, fn.argtypes = result, args
        return fn

    create = api("CreateJobObjectW", w.HANDLE, ct.c_void_p, w.LPCWSTR)
    assign = api("AssignProcessToJobObject", w.BOOL, w.HANDLE, w.HANDLE)
    configure = api("SetInformationJobObject", w.BOOL, w.HANDLE, ct.c_int, ct.c_void_p, w.DWORD)
    query = api("QueryInformationJobObject", w.BOOL, w.HANDLE, ct.c_int, ct.c_void_p, w.DWORD, ct.c_void_p)
    terminate = api("TerminateJobObject", w.BOOL, w.HANDLE, w.UINT)
    close = api("CloseHandle", w.BOOL, w.HANDLE)
    open_sync = api("OpenProcess", w.HANDLE, w.DWORD, w.BOOL, w.DWORD)
    wait_handle = api("WaitForSingleObject", w.DWORD, w.HANDLE, w.DWORD)

    def check(ok):
        if not ok:
            raise ct.WinError(ct.get_last_error())

    def stop_job(job):
        # ActiveProcesses can reach zero before Windows signals the process handles.
        handles = []
        try:
            count = 64
            while True:
                data = ct.create_string_buffer(8 + count * ct.sizeof(ct.c_size_t))
                if query(job, 3, data, ct.sizeof(data), None):
                    break
                if ct.get_last_error() != 234 or count >= 65536:
                    raise TreeBusy("Không đọc được danh sách tiến trình")
                count *= 2
            used = w.DWORD.from_buffer(data, 4).value
            for pid in (ct.c_size_t * used).from_buffer(data, 8):
                handle = open_sync(0x100000, False, pid)
                if handle:
                    handles.append(handle)
                elif ct.get_last_error() != 87:
                    raise TreeBusy("Không xác nhận được tiến trình con")
            check(terminate(job, 124))
            end = time.monotonic() + 10
            for handle in handles:
                if wait_handle(handle, max(0, int((end - time.monotonic()) * 1000))) != 0:
                    raise TreeBusy("Tiến trình con chưa thoát")
        finally:
            for handle in handles:
                close(handle)


class TreeBusy(RuntimeError):
    pass


# Reading one byte with os.read avoids buffering the prompt intended for the CLI.
_GATE = ("import os,subprocess,sys; "
         "sys.exit(subprocess.call(sys.argv[1:],stdin=sys.stdin,stdout=sys.stdout,stderr=sys.stderr,"
         "creationflags=getattr(subprocess,'CREATE_NO_WINDOW',0)) "
         "if os.read(0,1)==b'!' else 125)")


class Tree:
    def __init__(self, cmd, cwd, env, detached=False):
        self.job = None
        self.p = None
        flags = 0
        try:
            if os.name == "nt":
                self.job = create(None, None)
                check(self.job)
                info = Limits(flags=0x2000)  # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
                check(configure(self.job, 9, ct.byref(info), ct.sizeof(info)))
                flags = 0x208 if detached else sp.CREATE_NO_WINDOW
            self.p = sp.Popen([sys.executable, "-I", "-c", _GATE, *cmd], cwd=cwd, env=env,
                              creationflags=flags, start_new_session=os.name != "nt",
                              stdin=sp.PIPE, stdout=sp.DEVNULL if detached else sp.PIPE,
                              stderr=sp.DEVNULL if detached else sp.PIPE)
            if self.job:
                check(assign(self.job, int(self.p._handle)))
        except BaseException:
            if self.p:
                self.p.kill()
                self.p.wait(5)
                self._close_pipes()
            if self.job:
                close(self.job)
            raise

    def _close_pipes(self):
        for pipe in (self.p.stdin, self.p.stdout, self.p.stderr):
            if pipe:
                pipe.close()

    def active(self):
        if self.job:
            data = Accounting()
            check(query(self.job, 1, ct.byref(data), ct.sizeof(data), None))
            return data.active
        self.p.poll()
        try:
            os.killpg(self.p.pid, 0)
            return 1
        except ProcessLookupError:
            return 0

    def end_remaining(self):
        if self.active():
            if self.job:
                stop_job(self.job)
            else:
                os.killpg(self.p.pid, signal.SIGKILL)

    def stop(self):
        if not self.p:
            return
        try:
            self.end_remaining()
            self.p.wait(10)
            end = time.monotonic() + 10
            while self.active():
                if time.monotonic() > end:
                    raise TreeBusy("Cây tiến trình chưa dừng")
                time.sleep(.05)
        except (OSError, sp.TimeoutExpired) as exc:
            raise TreeBusy("Chưa xác nhận cây tiến trình đã dừng") from exc
        finally:
            if self.job:
                close(self.job)
                self.job = None
        self._close_pipes()
        self.p = None

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.stop()


def bounded(cmd, cwd, env, timeout=30, data=b""):
    with Tree(cmd, cwd, env) as tree:
        out, err = tree.p.communicate(b"!" + data, timeout)
        return sp.CompletedProcess(cmd, tree.p.returncode, out.decode("utf-8", "replace"),
                                   err.decode("utf-8", "replace"))
