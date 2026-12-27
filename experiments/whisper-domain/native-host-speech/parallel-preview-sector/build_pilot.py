"""Build exact official host JNI and Kotlin source from already pinned public inputs.
No network/download/deployment; all tool inputs must pre-exist. Clean on failure."""
import argparse,hashlib,io,json,pathlib,shutil,subprocess,tarfile,tempfile
from bounded_process import run_bounded
ROOT=pathlib.Path(__file__).resolve().parent
PIN='ab0e69a0a0d322a9d46b1688b16b84496efce8fa'
SRC='android-appbot/app/src/main/java/kr/kivilab/appbot/ui'
CPP='android-appbot/app/src/main/cpp/dictation'
NAMES='AsyncDictationPump BoundedOfflineUtterance CaptureIngressAcoustic CompactAcousticDisplayCodec DeferredRecognitionQueue DeferredReviewCanary DictationBacklogMonitor DictationCaptureLifecycle DictationFollowPolicy DictationLiveRows DictationNativeLibrary DictationRecordBuffer DictationStatusTimeline DictationStereoTrial ExplicitWhisperWindow LiveWordPreviewCadence LiveWordStream LocalCaptionPreview LocalPcmCapture OfflineDictationPipeline OfflineDictationResults OfflineSileroDetector OfflineWhisperSession SingleRouteLivePresentation StereoCaptureContract WhisperReviewStore WhisperSoundCode WordBeatBoundaryDetector'.split()
PINS={'whisper.tar.gz':'7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445','jni-headers/jni.h':'99e64ebbe749e6df284f852f11b3c73f6ea97baf15120428f40f887fe0616e61','jni-headers/jni_md.h':'88cb5c33e306900dd35a78d5a439087123b8e91b0986bb5acb42cc9bd2fcc42e','models/ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb.model':'ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb','models/2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987.model':'2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987'}
def sha(p):
    with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def git(repo,*args):return run_bounded(['git','-C',str(repo),*args],timeout=60,capture_output=True,check=True).stdout
def main():
    p=argparse.ArgumentParser();p.add_argument('--repo',type=pathlib.Path,required=True);p.add_argument('--assets',type=pathlib.Path,required=True);p.add_argument('--jars',type=pathlib.Path,required=True);p.add_argument('--cmake',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args()
    a.repo=a.repo.resolve();a.assets=a.assets.resolve();a.jars=a.jars.resolve();a.cmake=a.cmake.resolve();a.output=a.output.resolve()
    if a.output.exists():raise SystemExit('output must not exist')
    assert git(a.repo,'rev-parse',PIN).decode().strip()==PIN
    for n,h in PINS.items():assert sha(a.assets/n)==h,n
    kp=json.loads((ROOT/'kotlin-pins.json').read_text());assert all(sha(a.jars/n)==h for n,h in kp.items())
    assert run_bounded([str(a.cmake),'--version'],timeout=30,capture_output=True,check=True).stdout.decode().splitlines()[0]=='cmake version 3.31.6'
    a.output.mkdir()
    try:
        with tempfile.TemporaryDirectory(prefix='native-preview-build-') as temp:
            t=pathlib.Path(temp);ui=t/'ui';ui.mkdir();classes=a.output/'classes';classes.mkdir();native=a.output/'native';native.mkdir();models=a.output/'models';models.mkdir()
            for name in [n+'.kt' for n in NAMES]+['WhisperPcmBridge.java']:(ui/name).write_bytes(git(a.repo,'show',f'{PIN}:{SRC}/{name}'))
            source_hashes={f.name:sha(f) for f in ui.iterdir()}
            config=git(a.repo,'show',f'{PIN}:{SRC}/DictationCanaryModels.kt').decode();assert all(h in config for h in (PINS[n] for n in PINS if n.startswith('models/')))
            (ui/'NativePreviewPilot.kt').write_bytes((ROOT/'NativePreviewPilot.kt').read_bytes());(ui/'AsyncPrefixResearch.kt').write_bytes((ROOT/'AsyncPrefixResearch.kt').read_bytes());(ui/'AsyncPrefixTest.kt').write_bytes((ROOT/'AsyncPrefixTest.kt').read_bytes())
            with tarfile.open(fileobj=io.BytesIO(git(a.repo,'archive',PIN,CPP))) as tar:tar.extractall(t,filter='data')
            with tarfile.open(a.assets/'whisper.tar.gz') as tar:tar.extractall(t,filter='data')
            roots=[x for x in t.iterdir() if (x/'include/whisper.h').is_file()];assert len(roots)==1;up=roots[0]
            assert (up/'LICENSE').read_bytes()==git(a.repo,'show',f'{PIN}:android-appbot/app/src/offlineDictation/assets/dictation-notices/whisper.cpp-LICENSE')
            build=t/'build';run_bounded([str(a.cmake),'-S',str(t/CPP),'-B',str(build),'-DCMAKE_BUILD_TYPE=Release',f'-DWK_WHISPER_SOURCE={up}',f'-DWK_HOST_JNI_HEADERS={a.assets}/jni-headers'],timeout=120,check=True)
            run_bounded([str(a.cmake),'--build',str(build),'--parallel','4','--target','wk_dictation_whisper'],timeout=600,check=True)
            libs=list(build.rglob('libwk_dictation_whisper.so'));assert len(libs)==1;shutil.copyfile(libs[0],native/libs[0].name)
            std=a.jars/'kotlin-stdlib-2.0.20.jar';cp=':'.join(str(a.jars/n) for n in kp)
            run_bounded(['java','-m','jdk.compiler/com.sun.tools.javac.Main','-source','17','-target','17','-Xlint:-options','-d',str(classes),str(ui/'WhisperPcmBridge.java')],timeout=120,check=True)
            run_bounded(['java','-cp',cp,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-Werror','-jvm-target','17','-no-stdlib','-no-reflect','-classpath',f'{classes}:{std}','-d',str(classes),*map(str,sorted(ui.glob('*.kt')))],timeout=180,check=True)
            run_bounded(['java','-cp',f'{classes}:{std}','kr.kivilab.appbot.ui.AsyncPrefixTestKt'],timeout=30,check=True)
            shutil.copyfile(std,a.output/std.name)
            for n in PINS:
                if n.startswith('models/'):shutil.copyfile(a.assets/n,a.output/n)
            manifest={'source_commit':PIN,'source_hashes':source_hashes,'pinned_assets':PINS,'kotlin_pins':kp,'artifacts':{str(f.relative_to(a.output)):sha(f) for f in sorted(a.output.rglob('*')) if f.is_file()}}
            (a.output/'build-manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
    except BaseException:
        shutil.rmtree(a.output);raise
if __name__=='__main__':main()
