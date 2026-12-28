import argparse,pathlib,hashlib,sys
def blob(text):
    data=text.encode()
    return hashlib.sha1(b"blob "+str(len(data)).encode()+b"\0"+data).hexdigest()
def extract(lane):
    start=lane.index("internal object StereoLaneClassifier")
    depth=0;started=False
    for i,c in enumerate(lane[start:],start):
        if c=="{":depth+=1;started=True
        if c=="}":depth-=1
        if started and depth==0:break
    if not started or depth!=0:raise ValueError("incomplete lane source")
    return lane[start:i+1]
def main():
    p=argparse.ArgumentParser();p.add_argument("--repo",required=True,type=pathlib.Path);p.add_argument("--dest",required=True,type=pathlib.Path);a=p.parse_args()
    source=a.repo/"android-appbot/app/src/main/java/kr/kivilab/appbot/ui"
    a.dest.mkdir(parents=True,exist_ok=True)
    contract=(source/"StereoCaptureContract.kt").read_text()
    lane=(source/"LiveWordStream.kt").read_text()
    diagnostic=(source/"StereoRejectedDiagnostic.kt").read_text()
    assert blob(contract)=="06256d0aa7399f57d7b0fcdcb74d1288445f2760"
    assert blob(lane)=="ebaac008b3cea5d669d95ac87c04d87d5af2ab1d"
    assert blob(diagnostic)=="7f50836d66b056db9cbe151eb7c38df43c1e00e5"
    (a.dest/"StereoCaptureContract.kt").write_text(contract)
    (a.dest/"StereoRejectedDiagnostic.kt").write_text(diagnostic)
    enum=next(line for line in lane.splitlines() if line.startswith("internal enum class LiveWordLane "))
    (a.dest/"StereoLaneClassifier.kt").write_text("package kr.kivilab.appbot.ui\n\n"+enum+"\n"+extract(lane)+"\n")
def self_test():
    assert blob("hello\n")== "ce013625030ba8dba906f756967f9e9ca394464a"
    fixture="internal object StereoLaneClassifier { fun f() { } }\nother"
    assert extract(fixture)=="internal object StereoLaneClassifier { fun f() { } }"
    try:extract("internal object StereoLaneClassifier {")
    except ValueError:pass
    else:raise AssertionError("incomplete source accepted")
    print("PASS exact Git blob and bounded source extraction; no file changes")
if __name__=="__main__":
    if len(sys.argv)==1:self_test()
    else:main()
