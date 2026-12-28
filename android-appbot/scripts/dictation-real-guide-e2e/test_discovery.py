import os,pathlib,tempfile,unittest
from find_discovery import discover,matching
# Windows has no getuid and reports st_uid 0 for every file, so the ownership check can still run there.
if not hasattr(os,"getuid"):os.getuid=lambda:0

class DiscoveryTest(unittest.TestCase):
 def test_single_and_duplicate_root(self):
  with tempfile.TemporaryDirectory() as root:
   p=pathlib.Path(root)/"avd/running/pid_123.ini"
   p.parent.mkdir(parents=True)
   p.write_text("port.serial=5554\ngrpc.port=8554\ngrpc.token=synthetic-fixture-only\n")
   found,counts=discover("emulator-5554",[root,root])
   self.assertEqual(found,{p.resolve()})
   self.assertEqual(counts[-4:],(1,1,1,1))
   self.assertTrue(matching(p,"emulator-5554"))
   self.assertFalse(matching(p,"emulator-5556"))
   p.with_name("pid_124.ini").write_text(p.read_text())
   self.assertEqual(len(discover("emulator-5554",[root])[0]),2)
 def test_wrong_port_missing_token_duplicate_field_symlink(self):
  with tempfile.TemporaryDirectory() as root:
   p=pathlib.Path(root)/"avd/running/pid_123.ini"
   p.parent.mkdir(parents=True)
   for props in ("port.serial=5554\ngrpc.port=8555\ngrpc.token=fixture\n","port.serial=5554\ngrpc.port=8554\n","port.serial=5554\ngrpc.port=8554\ngrpc.port=8555\ngrpc.token=fixture\n"):
    p.write_text(props)
    self.assertFalse(discover("emulator-5554",[root])[0])
   p.write_text("port.serial=5554\ngrpc.port=8554\ngrpc.token=fixture\n")
   link=p.with_name("pid_125.ini")
   link.symlink_to(p)
   self.assertFalse(matching(link,"emulator-5554"))
   self.assertEqual(len(discover("emulator-5554",[root])[0]),1)
 def test_nonemulator_refused(self):
  with self.assertRaises(ValueError):discover("physical-device",[])
if __name__=="__main__":unittest.main()
