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
    assert blob(contract)=="2bac52e73052879d4412faaf3c25c998aee6e569"
    assert blob(lane)=="2949341ec7ccf02e90ea1580a7a76a7902ea5f13"
    (a.dest/"StereoCaptureContract.kt").write_text(contract)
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
