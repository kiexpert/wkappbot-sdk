"""Match SDK discovery file to one designated virtual device, never print token."""
import os,pathlib,re,sys
serial=sys.argv[1]
if not re.fullmatch(r"emulator-\d+",serial):raise SystemExit("Not an emulator serial")
roots=[os.environ.get("XDG_RUNTIME_DIR"),f"/run/user/{os.getuid()}",os.environ.get("ANDROID_EMULATOR_HOME"),os.environ.get("ANDROID_PREFS_ROOT"),os.environ.get("ANDROID_SDK_HOME"),str(pathlib.Path.home()/".android")]
found=set()
for root in roots:
 if not root:continue
 for p in (pathlib.Path(root)/"avd/running").glob("pid_*.ini"):
  if not p.is_file() or p.is_symlink() or p.stat().st_uid!=os.getuid():continue
  data=dict(line.split("=",1) for line in p.read_text().splitlines() if "=" in line)
  if data.get("port.serial")==serial.split("-")[1] and data.get("grpc.token") and data.get("grpc.port"):
   found.add(p.resolve())
if len(found)!=1:raise SystemExit("Authenticated discovery is unavailable or ambiguous")
print(next(iter(found)))
