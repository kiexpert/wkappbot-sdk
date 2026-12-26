"""Windows half of snapshot.sh: idle | save <apps.json> | restore <apps.json> | --selftest
Python ctypes because the last-input time and window rectangles are user32 calls (no command-line tool gives them)."""
import ctypes, json, ntpath, os, subprocess, sys, time
from ctypes import wintypes

SKIP = {n.lower() for n in ("chrome", "explorer", "cloudflared", "python", "powershell", "pwsh", "bash", "Runner.Worker",
        "Runner.Listener", "tvnserver", "conhost", "WindowsTerminal", "ShellExperienceHost", "SearchHost", "TextInputHost",
        "ApplicationFrameHost", "SystemSettings")}


def idle_seconds(tick, last_input):
    return ((tick - last_input) & 0xFFFFFFFF) // 1000  # both are wrapping 32-bit millisecond counters


def wanted(path):
    return bool(path) and ntpath.splitext(ntpath.basename(path))[0].lower() not in SKIP


def load_apps(path):
    with open(path, encoding="utf-8-sig") as f:  # snapshots from the previous script carry a BOM
        apps = json.load(f)
    return apps if isinstance(apps, list) else [apps] if apps else []


class LII(ctypes.Structure):
    _fields_ = [("cbSize", wintypes.UINT), ("dwTime", wintypes.DWORD)]


def api():
    u = ctypes.WinDLL("user32", use_last_error=True)
    k = ctypes.WinDLL("kernel32", use_last_error=True)
    proc = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    u.EnumWindows.argtypes = [proc, wintypes.LPARAM]
    u.IsWindowVisible.argtypes = [wintypes.HWND]
    u.GetWindow.argtypes = [wintypes.HWND, wintypes.UINT]
    u.GetWindow.restype = wintypes.HWND
    u.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
    u.GetWindowRect.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.RECT)]
    u.MoveWindow.argtypes = [wintypes.HWND, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int, wintypes.BOOL]
    k.GetTickCount.restype = wintypes.DWORD
    k.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
    k.OpenProcess.restype = wintypes.HANDLE
    k.QueryFullProcessImageNameW.argtypes = [wintypes.HANDLE, wintypes.DWORD, wintypes.LPWSTR, ctypes.POINTER(wintypes.DWORD)]
    k.CloseHandle.argtypes = [wintypes.HANDLE]
    return u, k, proc


def main_windows(u, proc):
    """{pid: first visible, unowned top-level window} -- what .NET calls MainWindowHandle."""
    found = {}

    def each(h, _):
        if u.IsWindowVisible(h) and not u.GetWindow(h, 4):  # GW_OWNER
            pid = wintypes.DWORD()
            u.GetWindowThreadProcessId(h, ctypes.byref(pid))
            found.setdefault(pid.value, h)
        return True

    u.EnumWindows(proc(each), 0)
    return found


def image_path(k, pid):
    h = k.OpenProcess(0x1000, False, pid)  # PROCESS_QUERY_LIMITED_INFORMATION
    if not h:
        return None
    try:
        buf = ctypes.create_unicode_buffer(32768)
        n = wintypes.DWORD(len(buf))
        return buf.value if k.QueryFullProcessImageNameW(h, 0, buf, ctypes.byref(n)) else None
    finally:
        k.CloseHandle(h)


def idle():
    u, k, _ = api()
    info = LII(ctypes.sizeof(LII), 0)
    u.GetLastInputInfo(ctypes.byref(info))
    print(idle_seconds(k.GetTickCount(), info.dwTime))


def save(path):
    u, k, proc = api()
    apps = []
    for pid, h in main_windows(u, proc).items():
        exe = image_path(k, pid)
        if not wanted(exe):
            continue
        r = wintypes.RECT()
        u.GetWindowRect(h, ctypes.byref(r))
        apps.append({"name": ntpath.splitext(ntpath.basename(exe))[0], "path": exe,
                     "x": r.left, "y": r.top, "w": r.right - r.left, "h": r.bottom - r.top})
    with open(path, "w", encoding="utf-8") as f:
        json.dump(apps, f)


def restore(path):
    u, _, proc = api()
    n = 0
    for a in load_apps(path):
        if not os.path.exists(a["path"]):
            continue
        try:  # own console, no inherited handles: the app outlives this script and never holds its output pipe
            p = subprocess.Popen([a["path"]], creationflags=subprocess.CREATE_NEW_CONSOLE, close_fds=True)
        except OSError as e:
            print(f"cannot start {a['path']}: {e}", file=sys.stderr)
            continue
        h = None
        for _i in range(20):
            h = main_windows(u, proc).get(p.pid)
            if h:
                break
            time.sleep(0.5)
        if h and a["w"] > 0:
            u.MoveWindow(h, a["x"], a["y"], a["w"], a["h"], True)
        n += 1
    print(n)


def selftest():
    import tempfile
    assert idle_seconds(10_000, 4_000) == 6
    assert idle_seconds(1_000, 0xFFFFFFFF - 999) == 2  # tick counter wrapped
    assert wanted(r"C:\Program Files\Notepad++\notepad++.exe")
    assert not wanted(r"C:\x\Chrome.EXE") and not wanted(r"C:\x\Runner.Worker.exe") and not wanted(None)  # failing control
    fd, f = tempfile.mkstemp()
    os.close(fd)
    with open(f, "w", encoding="utf-8-sig") as out:
        json.dump([{"path": "a"}], out)
    assert load_apps(f) == [{"path": "a"}]
    os.remove(f)
    print("selftest PASS")


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else ""
    if cmd == "--selftest":
        selftest()
    elif cmd == "idle":
        idle()
    elif cmd == "save":
        save(sys.argv[2])
    elif cmd == "restore":
        restore(sys.argv[2])
    else:  # no argument: usage and exit 0 (script-selftest runs changed .py files bare)
        print("usage: snapshot-win.py idle | save <apps.json> | restore <apps.json> | --selftest")
        sys.exit(2 if cmd else 0)
