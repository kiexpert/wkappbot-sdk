import hashlib,pathlib,tempfile,unittest,zipfile
from verify_candidate import provenance,extract_exact,digest,verify_signer,SIGNER,NATIVE,REPO,REPO_ID,WORKFLOW,ARTIFACT_NAME
class CandidateTest(unittest.TestCase):
 def setUp(self):
  self.p={"ARTIFACT_ID":"123","BUILD_RUN_ID":"456","VERSION_CODE":"789","SOURCE_COMMIT":"a"*40,"ZIP_SHA":"b"*64,"APK_SHA":"c"*64}
  self.a={"id":123,"name":ARTIFACT_NAME,"expired":False,"digest":"sha256:"+"b"*64,"workflow_run":{"id":456,"head_sha":"a"*40,"repository_id":REPO_ID,"head_repository_id":REPO_ID}}
  self.r={"id":456,"head_sha":"a"*40,"head_branch":"main","path":WORKFLOW,"event":"push","repository":{"full_name":REPO,"id":REPO_ID},"head_repository":{"full_name":REPO,"id":REPO_ID},"run_number":789}
  self.j={"jobs":[{"name":"Build signed release APK","status":"completed","conclusion":"success","id":1}]}
 def test_in_progress_run_signed_job_success(self):
  self.r["status"]="in_progress"
  self.assertEqual(provenance(self.a,self.r,self.j,self.p)["signed_job_id"],1)
 def test_wrong_source_or_digest(self):
  for field,value in (("SOURCE_COMMIT","d"*40),("ZIP_SHA","d"*64),("BUILD_RUN_ID","999"),("VERSION_CODE","121")):
   p=dict(self.p);p[field]=value
   with self.assertRaises(ValueError):provenance(self.a,self.r,self.j,p)
 def test_wrong_repo_expired_or_job_failed(self):
  for target,field,value in ((self.a,"expired",True),(self.r,"head_repository",{"full_name":"other/repo","id":999}),(self.r,"head_branch","branch"),(self.r,"event","pull_request"),(self.j["jobs"][0],"conclusion","failure")):
   original=target[field];target[field]=value
   with self.assertRaises(ValueError):provenance(self.a,self.r,self.j,self.p)
   target[field]=original
 def test_archive_exact_digest_native_and_ambiguity(self):
  with tempfile.TemporaryDirectory() as td:
   d=pathlib.Path(td);apk=d/"sample.apk";outer=d/"source.zip";out=d/"extracted.apk"
   with zipfile.ZipFile(apk,"w") as z:
    for n in NATIVE:z.writestr(n,b"synthetic-unit-fixture")
   with zipfile.ZipFile(outer,"w") as z:z.write(apk,"app-release.apk")
   proof={"zip_sha256":digest(outer),"apk_sha256":digest(apk)}
   extract_exact(outer,out,proof)
   self.assertEqual(out.read_bytes(),apk.read_bytes())
   with self.assertRaisesRegex(ValueError,"APK SHA"):extract_exact(outer,out,dict(proof,apk_sha256="a"*64))
   with self.assertRaisesRegex(ValueError,"ZIP digest"):extract_exact(outer,out,dict(proof,zip_sha256="b"*64))
   with zipfile.ZipFile(outer,"a") as z:z.write(apk,"other/appbot-release.apk")
   with self.assertRaisesRegex(ValueError,"ambiguous"):extract_exact(outer,out,dict(proof,zip_sha256=digest(outer)))
 def test_missing_native_rejected(self):
  with tempfile.TemporaryDirectory() as td:
   d=pathlib.Path(td);apk=d/"sample.apk";outer=d/"source.zip"
   with zipfile.ZipFile(apk,"w") as z:z.writestr(NATIVE[0],b"synthetic-unit-fixture")
   with zipfile.ZipFile(outer,"w") as z:z.write(apk,"app-release.apk")
   with self.assertRaisesRegex(ValueError,"native engine"):extract_exact(outer,d/"out.apk",{"zip_sha256":digest(outer),"apk_sha256":digest(apk)})
 def test_signer_old_and_current_v2_format(self):
  for prefix in ("Signer #1","V2 Signer:"):
   output=prefix+" certificate DN: CN=AppBot\n"+prefix+" certificate SHA-256 digest: "+SIGNER+"\n"+prefix+" certificate SHA-1 digest: abcd\n"
   self.assertEqual(verify_signer(output),SIGNER)
 def test_signer_wrong_missing_malformed_or_multiple(self):
  valid="V2 Signer: certificate SHA-256 digest: "+SIGNER
  for output in ("","Signer #2 certificate SHA-256 digest: "+SIGNER,
                 valid.replace(SIGNER,"0"*64),valid+" extra",valid+"\n"+valid,
                 valid+"\nSigner #2 certificate SHA-256 digest: "+"0"*64,
                 valid+"\nmalformed certificate SHA-256 digest: ?"):
   with self.assertRaises(ValueError):verify_signer(output)
if __name__=="__main__":unittest.main()
