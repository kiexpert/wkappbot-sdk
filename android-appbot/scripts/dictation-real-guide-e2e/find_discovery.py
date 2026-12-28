"""Match official SDK discovery to one disposable virtual device; no token logging."""
import os,pathlib,re,sys,time

PORT="8554"

def roots():
 return [os.environ.get("XDG_RUNTIME_DIR"),f"/run/user/{os.getuid()}",os.environ.get("ANDROID_EMULATOR_HOME"),os.environ.get("ANDROID_PREFS_ROOT"),os.environ.get("ANDROID_SDK_HOME"),str(pathlib.Path.home()/".android")]

def properties(p):
 if p.is_symlink() or not p.is_file() or p.stat().st_uid!=os.getuid():return {}
 if p.stat().st_size>65536:return {}
 data={}
 for line in p.read_text().splitlines():
  if "=" not in line:continue
  key,value=line.split("=",1)
  key=key.strip()
  if key in data:return {}
  data[key]=value.strip()
 return data

def matching(p,serial):
 data=properties(p)
 return data if data.get("port.serial")==serial.removeprefix("emulator-") and data.get("grpc.port")==PORT and data.get("grpc.token") else {}

def discover(serial,locations):
 if not re.fullmatch(r"emulator-\d+",serial):raise ValueError("Not an emulator serial")
 dirs={pathlib.Path(r)/"avd/running" for r in locations if r}
 found=set(); seen=set(); serial_count=0; port_count=0; token_count=0
 for directory in dirs:
  for p in directory.glob("pid_*.ini"):
   if p.is_symlink() or not re.fullmatch(r"pid_\d+\.ini",p.name):continue
   try:
    resolved=p.resolve()
    if resolved in seen:continue
    seen.add(resolved)
    data=properties(p)
   except (OSError,UnicodeError):continue
   if data.get("port.serial")!=serial.removeprefix("emulator-"):continue
   serial_count+=1
   if data.get("grpc.port")==PORT:port_count+=1
   if data.get("grpc.token"):token_count+=1
   if data.get("grpc.port")==PORT and data.get("grpc.token"):found.add(resolved)
 counts=(len(dirs),sum(d.is_dir() for d in dirs),len(seen),serial_count,port_count,token_count,len(found))
 return found,counts

def main():
 serial=sys.argv[1]
 deadline=time.monotonic()+20
 while True:
  found,counts=discover(serial,roots())
  if len(found)>1:break
  if len(found)==1:break
  if time.monotonic()>=deadline:break
  time.sleep(1)
 print("discovery roots=%d existing=%d files=%d serial_match=%d expected_port=%d token_present=%d valid=%d"%counts,file=sys.stderr)
 if len(found)!=1:raise SystemExit("Authenticated discovery is unavailable or ambiguous")
 print(next(iter(found)))
def self_test():
 """No arguments: run the discovery tests."""
 import unittest
 suite=unittest.defaultTestLoader.loadTestsFromName("test_discovery")
 result=unittest.TextTestRunner(verbosity=2).run(suite)
 return 0 if result.testsRun and result.wasSuccessful() and not result.skipped else 1
if __name__=="__main__":
 if len(sys.argv)==1:sys.exit(self_test())
 main()
