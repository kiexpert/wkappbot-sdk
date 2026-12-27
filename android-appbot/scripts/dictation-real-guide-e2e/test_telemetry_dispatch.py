"""Pure opt-in policy controls. No emulator, credentials, or network."""
import unittest
from telemetry_dispatch import *
from renderer_profile import DENSITY_IDENTITIES,SIGNER,RENDERER_IDENTITIES,VAD_IDENTITIES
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
 def test_r1546_only_exact_additive_id_and_provenance(self):
  p=dict(EXACT_R1546,source_repository="kiexpert/wkappbot-sdk",expected_signer_sha256=SIGNER,
      source_commit="39af0c138c15fdd79ab954791a0ca27d39cafc79",version_code=1546,
      apk_sha256="fbc49edbf65ff0a0439e92e14ce9a2992f97f913fb3f417e7ffb99e92c1aa324")
  self.assertEqual(numeric_mode(env(),p),1)
  self.assertEqual(authorized_profile(p),R1546)
  for k,v in (("artifact_id",EXACT["artifact_id"]),("build_run_id",EXACT["build_run_id"]),
   ("signed_job_id",EXACT["signed_job_id"]),("zip_sha256",EXACT["zip_sha256"]),
   ("artifact_name","wrong"),("version_code",1547),("source_commit","0"*40),
   ("expected_signer_sha256","0"*64),("apk_sha256","0"*64)):
   with self.assertRaises((ValueError,RuntimeError)):numeric_mode(env(),dict(p,**{k:v}))
  for key in VAD_IDENTITIES:
   with self.assertRaises((ValueError,RuntimeError)):numeric_mode(env(),dict(p,source_commit=key[0],version_code=key[1],apk_sha256=key[2]))
  with self.assertRaises(ValueError):numeric_mode(env(GITHUB_EVENT_NAME="pull_request"),p)
if __name__=="__main__":unittest.main()
