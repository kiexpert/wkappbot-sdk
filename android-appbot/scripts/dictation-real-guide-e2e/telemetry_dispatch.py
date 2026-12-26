"""Pure workflow opt-in policy, after exact APK/signer verification."""
import argparse,json,os,pathlib,sys
from renderer_profile import DENSITY,select_profile
WORKFLOW_REF="kiexpert/wkappbot-sdk/.github/workflows/android-real-guide-mic-e2e.yml@refs/heads/main"
EXACT={"artifact_id":17916078641,"build_run_id":51958772881,
 "zip_sha256":"ca21ea4b33025390882e48d84d8fb6dc01e5c93819cd570fef032883960d66c8",
 "artifact_name":"android-appbot-release-apk","signed_job_id":160647867809}
def numeric_mode(env,proof):
 requested=env.get("NUMERIC_TELEMETRY_REQUESTED","")
 if requested in ("","false"):return 0
 if requested!="true":raise ValueError("Invalid telemetry boolean")
 if (env.get("GITHUB_EVENT_NAME")!="workflow_dispatch" or
     env.get("GITHUB_REPOSITORY")!="kiexpert/wkappbot-sdk" or
     env.get("GITHUB_REF")!="refs/heads/main" or env.get("GITHUB_WORKFLOW_REF")!=WORKFLOW_REF or
     env.get("SAME_RUN")!="false"):
  raise ValueError("Numeric telemetry requires explicit direct main workflow dispatch")
 if select_profile(proof)!=DENSITY or any(proof.get(k)!=v for k,v in EXACT.items()):
  raise ValueError("Numeric telemetry only authorized for the exact published r1503 artifact")
 return 1
def main():
 p=argparse.ArgumentParser();p.add_argument("--verified-proof",required=True,type=pathlib.Path);a=p.parse_args()
 print(numeric_mode(os.environ,json.loads(a.verified_proof.read_text())))
def self_test():
 import unittest
 sys.modules.setdefault("telemetry_dispatch",sys.modules[__name__])
 result=unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromName("test_telemetry_dispatch"))
 return 0 if result.testsRun and result.wasSuccessful() and not result.skipped else 1
if __name__=="__main__":
 if len(sys.argv)==1:sys.exit(self_test())
 main()
