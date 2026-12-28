"""Fail-closed exact artifact provenance; no raw API response or credentials in evidence."""
import argparse,hashlib,json,os,pathlib,re,sys,zipfile

REPO_ID=1217003782
REPO="kiexpert/wkappbot-sdk"
WORKFLOW=".github/workflows/android-appbot-build.yml"
ARTIFACT_NAME="android-appbot-release-apk"
SIGNER="25ba015503b7de8e55a018d0756923afbf17a851aa0d461825ddb75926519f02"
NATIVE=("lib/arm64-v8a/libwk_dictation_whisper.so","lib/arm64-v8a/libwk_dictation_whisper_dotprod.so")
def require(ok,reason):
 if not ok:raise ValueError(reason)
def provenance(artifact,run,jobs,params):
 aid,rid,version=(int(params[k]) for k in ("ARTIFACT_ID","BUILD_RUN_ID","VERSION_CODE"))
 sha=params["SOURCE_COMMIT"];zipsha=params["ZIP_SHA"];apksha=params["APK_SHA"]
 require(aid>0 and rid>0 and version>0,"Candidate IDs/version must be positive")
 require(re.fullmatch(r"[a-f0-9]{40}",sha) and all(re.fullmatch(r"[a-f0-9]{64}",x) for x in (zipsha,apksha)),"Invalid digest inputs")
 require(artifact.get("id")==aid and artifact.get("name")==ARTIFACT_NAME and artifact.get("expired") is False,"Exact signed artifact missing or expired")
 require(artifact.get("digest")=="sha256:"+zipsha,"Artifact ZIP digest metadata mismatch")
 ar=artifact.get("workflow_run") or {}
 require(ar.get("id")==rid and ar.get("head_sha")==sha and ar.get("repository_id")==REPO_ID and ar.get("head_repository_id")==REPO_ID,"Artifact source/run mismatch")
 require(run.get("id")==rid and run.get("head_sha")==sha and run.get("head_branch")=="main" and run.get("path")==WORKFLOW,"Signing workflow provenance mismatch")
 require(run.get("event") in ("push","workflow_dispatch"),"Signing workflow event not authorized")
 for k in ("repository","head_repository"):
  require((run.get(k) or {}).get("full_name")==REPO and (run.get(k) or {}).get("id")==REPO_ID,"Signing repository mismatch")
 require(run.get("run_number")==version,"VersionCode does not match signing workflow run number")
 signed=[j for j in jobs.get("jobs",[]) if j.get("name")=="Build signed release APK"]
 require(len(signed)==1 and signed[0].get("status")=="completed" and signed[0].get("conclusion")=="success","Actual signed APK job not successful")
 return {"artifact_id":aid,"build_run_id":rid,"artifact_name":ARTIFACT_NAME,"zip_sha256":zipsha,"apk_sha256":apksha,
         "source_commit":sha,"version_code":version,"expected_signer_sha256":SIGNER,"source_repository":REPO,"signed_job_id":signed[0].get("id")}
def digest(p):
 with p.open("rb") as f:return hashlib.file_digest(f,"sha256").hexdigest()
def extract_exact(path,apk,proof):
 require(digest(path)==proof["zip_sha256"],"Downloaded ZIP digest mismatch")
 with zipfile.ZipFile(path) as z:
  hits=[x for x in z.infolist() if pathlib.PurePosixPath(x.filename).name in ("app-release.apk","appbot-release.apk")]
  require(len(hits)==1 and not hits[0].is_dir() and 0<hits[0].file_size<=1024*1024*1024,"Exact APK absent, ambiguous or too large")
  with z.open(hits[0]) as src,apk.open("wb") as dest:
   while chunk:=src.read(1024*1024):dest.write(chunk)
 require(digest(apk)==proof["apk_sha256"],"APK SHA-256 mismatch")
 with zipfile.ZipFile(apk) as z:
  for name in NATIVE:
   require(z.namelist().count(name)==1 and z.getinfo(name).file_size>0,"Required real ARM64 native engine absent")
def verify_signer(text):
 # apksigner itself must have exited successfully before this check.
 # SDK 34 emits "Signer #1 certificate...", newer SDK emits "V2 Signer: certificate...".
 # Permit one well-formed certificate digest only; reject additional/malformed
 # signer lines (even identical digests), and retain the pinned release identity.
 digest_lines=[line for line in text.splitlines() if "certificate sha-256 digest" in line.lower()]
 require(len(digest_lines)==1,"Missing or ambiguous signer SHA-256 digest")
 match=re.fullmatch(r"(?:Signer #1|V2 Signer:) certificate SHA-256 digest: ([a-f0-9]{64})",digest_lines[0])
 require(match is not None and match.group(1)==SIGNER,"Unexpected signed APK certificate identity or format")
 return match.group(1)
def main():
 p=argparse.ArgumentParser();p.add_argument("--metadata-only",action="store_true");p.add_argument("--signer-file",type=pathlib.Path);a=p.parse_args()
 if a.signer_file is not None:
  verify_signer(a.signer_file.read_text());print("Exact stable signing certificate verified");return
 d=pathlib.Path(os.environ["RUNNER_TEMP"])
 proof=provenance(*(json.loads((d/f"candidate-{k}.json").read_text()) for k in ("artifact","run","jobs")),os.environ)
 if not a.metadata_only:
  extract_exact(d/"candidate.zip",d/"candidate.apk",proof)
  (d/"real-guide-e2e-evidence"/"signed-candidate-provenance.json").write_text(json.dumps(proof,indent=2))
 print("Exact same-repository signing provenance verified"+("" if a.metadata_only else "; downloaded ZIP/APK digests and ARM64 libraries verified"))
CANDIDATE_ENV=("ARTIFACT_ID","BUILD_RUN_ID","VERSION_CODE","SOURCE_COMMIT","ZIP_SHA","APK_SHA")
def self_test():
 """No arguments and no candidate variable at all: run the provenance and archive tests."""
 import unittest
 suite=unittest.defaultTestLoader.loadTestsFromName("test_candidate")
 result=unittest.TextTestRunner(verbosity=2).run(suite)
 return 0 if result.testsRun and result.wasSuccessful() and not result.skipped else 1
if __name__=="__main__":
 # The real road also takes no argument; it is told apart by its variables, even empty ones.
 if len(sys.argv)==1 and not any(k in os.environ for k in CANDIDATE_ENV):
  print("SELF-TEST: no candidate variables are set, no candidate is verified");sys.exit(self_test())
 main()
