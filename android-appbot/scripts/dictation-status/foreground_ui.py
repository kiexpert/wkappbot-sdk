#!/usr/bin/env python3
"""Existing emulator-only voice proof: don't tap or scroll after AppBot loses focus.

No arguments: local fake-adapter contract tests only. Real gestures are called
only by the established disposable-emulator voice proof, never from this CLI.
"""
import re
import sys


def gesture(poll, action, *args):
    if action not in ("tap", "swipe"):
        raise ValueError("unsupported voice proof gesture")
    if not poll.in_front():
        raise RuntimeError("AppBot lost foreground; refusing blind voice-proof gesture")
    return poll.adb("shell", "input", action, *args)


def startup_snapshot_crash(log):
    """Exact current app process + known cold-start Compose stack, not another app's crash."""
    for block in re.split(r"(?=FATAL EXCEPTION:)", log):
        if ("Process: kr.kivilab.appbot.debug," in block
                and "IllegalStateException: Reading a state that was created after the snapshot was taken" in block
                and "DictationAutoStartup.getRevision(" in block
                and "DictationAutoStartup.Run(" in block):
            return True
    return False


def check_startup(poll):
    if poll.adb("shell", "getprop", "ro.kernel.qemu").strip() != "1":
        raise RuntimeError("startup crash proof is emulator-only")
    return not startup_snapshot_crash(poll.adb("logcat", "-b", "crash", "-d"))


def self_test():
    class Fake:
        def __init__(self, front):
            self.front = front
            self.calls = []

        def in_front(self):
            return self.front

        def adb(self, *args):
            self.calls.append(args)
            return "ok"

    closed = Fake(False)
    for action in ("tap", "swipe"):
        try:
            gesture(closed, action, "1", "2")
        except RuntimeError:
            pass
        else:
            raise RuntimeError("gesture was allowed without AppBot foreground")
    if closed.calls:
        raise RuntimeError("ADB invoked after focus loss")
    active = Fake(True)
    if gesture(active, "tap", "1", "2") != "ok":
        raise RuntimeError("focused tap was not forwarded")
    active.front = False
    try:
        gesture(active, "swipe", "1", "2", "3", "4", "300")
    except RuntimeError:
        pass
    else:
        raise RuntimeError("stale foreground accepted")
    if active.calls != [("shell", "input", "tap", "1", "2")]:
        raise RuntimeError("wrong gesture trace")
    print("FOREGROUND_UI_PASS: 3 rejected background gestures, 1 forwarded focused tap")
    crash = """FATAL EXCEPTION: main
Process: kr.kivilab.appbot.debug, PID: 4738
java.lang.IllegalStateException: Reading a state that was created after the snapshot was taken or in a snapshot that has not yet been applied
at kr.kivilab.appbot.ui.DictationAutoStartup.getRevision(DictationAutoStartup.kt:107)
at kr.kivilab.appbot.ui.DictationAutoStartup.Run(DictationAutoStartup.kt:46)"""
    checks = (startup_snapshot_crash(crash),
              not startup_snapshot_crash(crash.replace("appbot.debug", "other.app")),
              not startup_snapshot_crash(crash.replace("DictationAutoStartup.Run", "Other.Run")),
              not startup_snapshot_crash("FATAL EXCEPTION: main\nProcess: kr.kivilab.appbot.debug, PID: 2\n" + crash.replace("appbot.debug", "other.app")))
    if not all(checks):
        raise RuntimeError("startup snapshot crash classifier failed")
    print("STARTUP_CRASH_CLASSIFIER_PASS: exact artifact signature and three negative controls")
    return 0


if __name__ == "__main__":
    if len(sys.argv) == 1:
        sys.exit(self_test())
    if sys.argv[1:] == ["check-startup"]:
        import poll
        ok = check_startup(poll)
        print("STARTUP_SNAPSHOT_CRASH_ABSENT" if ok else "FAIL: AppBot cold-start Compose snapshot crash")
        sys.exit(0 if ok else 1)
    sys.exit("usage: foreground_ui.py [check-startup]")
