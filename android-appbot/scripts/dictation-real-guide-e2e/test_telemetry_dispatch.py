"""Pure opt-in policy controls. No emulator, credentials, or network."""
import unittest
from telemetry_dispatch import *
from renderer_profile import DENSITY_IDENTITIES,SIGNER,RENDERER_IDENTITIES
def proof():
 key=next(iter(DENSITY_IDENTITIES));return dict(EXACT,source_repository="kiexpert/wkappbot-sdk",
 expected_signer_sha256=SIGNER,source_commit=key[0],version_code=key[1],apk_sha256=key[2])
def env(**kwargs):
 return dict(dict(NUMERIC_TELEMETRY_REQUESTED="true",GITHUB_EVENT_NAME="workflow_dispatch",
 GITHUB_REPOSITORY="kiexpert/wkappbot-sdk",GITHUB_REF="refs/heads/main",GITHUB_WORKFLOW_REF=WORKFLOW_REF,SAME_RUN="false"),**kwargs)
class DispatchTest(unittest.TestCase):
 def test_default_false_and_manual_exact_true(self):
  for request in ("","false"):
   self.assertEqual(numeric_mode(env(NUMERIC_TELEMETRY_REQUESTED=request),proof()),0)
  self.assertEqual(numeric_mode({},{}),0)
  self.assertEqual(numeric_mode(env(),proof()),1)
 def test_never_pr_push_call_other_branch_or_repo(self):
  for override in ({"GITHUB_EVENT_NAME":"pull_request"},{"GITHUB_EVENT_NAME":"push"},
   {"GITHUB_EVENT_NAME":"workflow_call"},{"GITHUB_WORKFLOW_REF":"kiexpert/wkappbot-sdk/.github/workflows/android-appbot-build.yml@refs/heads/main"},
   {"GITHUB_REF":"refs/heads/test"},{"GITHUB_REPOSITORY":"other/repo"},{"SAME_RUN":"true"},{"SAME_RUN":""}):
   self.assertEqual(numeric_mode(env(NUMERIC_TELEMETRY_REQUESTED="false",**override),proof()),0)
   with self.assertRaises(ValueError):numeric_mode(env(**override),proof())
 def test_unknown_request_or_exact_provenance_mismatch(self):
  for bad in ("TRUE","1","unknown"):
   with self.assertRaises(ValueError):numeric_mode(env(NUMERIC_TELEMETRY_REQUESTED=bad),proof())
  for k,v in (("artifact_id",1),("build_run_id",1),("signed_job_id",1),("zip_sha256","0"*64),
   ("version_code",1504),("apk_sha256","0"*64),("source_commit","0"*40),("expected_signer_sha256","0"*64)):
   with self.assertRaises((ValueError,RuntimeError)):numeric_mode(env(),dict(proof(),**{k:v}))
  old=next(iter(RENDERER_IDENTITIES))
  with self.assertRaises(ValueError):numeric_mode(env(),dict(proof(),source_commit=old[0],version_code=old[1],apk_sha256=old[2]))
if __name__=="__main__":unittest.main()
