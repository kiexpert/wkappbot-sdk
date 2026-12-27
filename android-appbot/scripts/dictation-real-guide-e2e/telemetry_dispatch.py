"""Pure workflow opt-in policy, after exact APK/signer verification."""
import argparse,json,os,pathlib,sys
from renderer_profile import DENSITY,R1546,R1593,R1593_PROOF,select_profile
WORKFLOW_REF="kiexpert/wkappbot-sdk/.github/workflows/android-real-guide-mic-e2e.yml@refs/heads/main"
EXACT={"artifact_id":17916078641,"build_run_id":51958772881,
 "zip_sha256":"ca21ea4b33025390882e48d84d8fb6dc01e5c93819cd570fef032883960d66c8",
 "artifact_name":"android-appbot-release-apk","signed_job_id":160647867809}
EXACT_R1546={"artifact_id":17952458290,"build_run_id":52050472674,
 "zip_sha256":"96ef17a2af56f5f139757babb2239a1bf63822b0d0cf9abc2ff08b3244fd09f2",
 "artifact_name":"android-appbot-release-apk","signed_job_id":160940785531}
def authorized_profile(proof,allow_latest=False):
 profile=select_profile(proof)
 expected={DENSITY:EXACT,R1546:EXACT_R1546,**({R1593:R1593_PROOF} if allow_latest else {})}.get(profile)
 if expected is None or any(proof.get(k)!=v for k,v in expected.items()):
  raise ValueError("Numeric telemetry only authorized for the exact published r1503/r1546 artifact")
 return profile
def request_mode(env,proof,field,allowed):
 requested=env.get(field,"")
 if requested in ("","false"):return 0
 if requested!="true":raise ValueError("Invalid optional QA boolean")
 if (env.get("GITHUB_EVENT_NAME")!="workflow_dispatch" or
     env.get("GITHUB_REPOSITORY")!="kiexpert/wkappbot-sdk" or
     env.get("GITHUB_REF")!="refs/heads/main" or env.get("GITHUB_WORKFLOW_REF")!=WORKFLOW_REF or
     env.get("SAME_RUN")!="false"):
  raise ValueError("Numeric telemetry requires explicit direct main workflow dispatch")
 if authorized_profile(proof,allow_latest=R1593 in allowed) not in allowed:raise ValueError("Optional QA mode not authorized for exact profile")
 return 1
def numeric_mode(env,proof):return request_mode(env,proof,"NUMERIC_TELEMETRY_REQUESTED",(DENSITY,R1546))
def streaming_mode(env,proof):return request_mode(env,proof,"STREAM_MODEL_REQUESTED",(R1546,R1593))
def main():
 p=argparse.ArgumentParser();p.add_argument("--verified-proof",required=True,type=pathlib.Path);p.add_argument("--stream-model",action="store_true");a=p.parse_args()
 print((streaming_mode if a.stream_model else numeric_mode)(os.environ,json.loads(a.verified_proof.read_text())))
def self_test():
 import unittest
 sys.modules.setdefault("telemetry_dispatch",sys.modules[__name__])
 result=unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromName("test_telemetry_dispatch"))
 return 0 if result.testsRun and result.wasSuccessful() and not result.skipped else 1
if __name__=="__main__":
 if len(sys.argv)==1:sys.exit(self_test())
 main()
