package kr.kivilab.appbot.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Research-only activity. Not registered in any shipped manifest. User must launch
 * approved debug build and intentionally choose one local audio file. No default
 * activation, microphone, archive, remote API, URI persistence or transcript display. */
@Suppress("DEPRECATION")
internal class SelectedAudioReplayActivity: Activity() {
    private val generation=AtomicLong()
    private val worker=Executors.newSingleThreadExecutor()
    private val decoder=AtomicReference<OfflineWhisperSession?>()
    private lateinit var status:TextView
    private var running=false
    private lateinit var choose:Button
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        status=TextView(this).apply {
            text="로컬 파일 실험: 최대 5분·128MiB. 결과는 집계만 표시하며 음성·문장은 저장하지 않습니다."
        }
        choose=Button(this).apply {
            text="내 기기의 음성 파일 선택"
            setOnClickListener {
                cancelRun()
                startActivityForResult(SelectedAndroidAudio.picker(),PICK)
            }
        }
        val stop=Button(this).apply { text="실험 취소";setOnClickListener { cancelRun();status.text="취소됨" } }
        setContentView(LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            addView(status);addView(choose);addView(stop)
        })
    }

    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode!=PICK || resultCode!=RESULT_OK)return
        val uri=data?.data?:return
        if(!SelectedAndroidAudio.hasSelectedLocalGrant(this,uri)) {status.text="로컬 파일 권한 미확인";return}
        val id=generation.incrementAndGet()
        running=true;choose.isEnabled=false
        status.text="기존 로컬 받아쓰기 모델 검사 중"
        worker.execute {
            val current={ generation.get()==id }
            val root=applicationContext.noBackupFilesDir.toPath().resolve("offline-models")
            val base=OfflineWhisperSession.open(root,DictationCanaryModels.asr,current)
            if(base==null) {
                publish(id,"설치된 오프라인 모델이 없거나 확인되지 않았습니다. 네트워크 다운로드는 하지 않았습니다.")
                return@execute
            }
            decoder.set(base)
            try {
                if(!current())return@execute
                // Existing speech model baseline only. Research-token recognition
                // provider not yet validated/wired; never label metadata as ASR accuracy.
                val comparator=ReplayComparator(current,{ pcm,n ->
                    (base.decodeReviewOnly(pcm,n) as? OfflineDictationPipeline.Observation.Endpoint)?.text
                })
                val result=SelectedAndroidAudio.replay(applicationContext,uri,current,comparator::accept)
                val metric=comparator.baselineMetrics()
                if(metric==null) {
                    publish(id,"로컬 실험 실패: 유효한 집계 없음\n로컬 처리 분류: ${result.reason.name}/${result.failure.name}")
                } else {
                    publish(id,"실험 결과: ${result.outcome.name}\n로컬 처리 분류: ${result.reason.name}/${result.failure.name}\n음성 처리 시간: ${metric.inputSamples/16000.0}초\n" +
                        "처리 구간: ${metric.chunks}, 비어 있지 않은 인식 구간: ${metric.outputs}\n" +
                        "출력 문자 수: ${metric.emittedChars}, 인식 처리 시간: ${metric.wallNanos/1e9}초\n"+
                        "정답문장 미확인: 정확도 미측정. 연구 인식기·개인 학습 미연결.")
                }
            } catch(_:Exception) {
                // An actual codec/decoder failure must terminate the visible run;
                // never display exception contents, URI or the transcript.
                publish(id,"로컬 실험 실패: 로컬 처리 불가\n로컬 처리 분류: ACTIVITY/OTHER")
            } finally {
                decoder.compareAndSet(base,null);base.close()
            }
        }
    }
    private fun publish(id:Long,text:String) {
        runOnUiThread {
            if(generation.get()==id && !isDestroyed) {
                status.text=text;running=false;choose.isEnabled=true
            }
        }
    }
    private fun cancelRun() {
        generation.incrementAndGet()
        decoder.get()?.stop() // cooperative native cancel, no main-thread decode
        running=false
        if(::choose.isInitialized)choose.isEnabled=true
    }
    override fun onStop() {
        if(running){cancelRun();status.text="화면 전환으로 로컬 실험 취소됨"}
        super.onStop()
    }
    override fun onDestroy() {
        cancelRun();worker.shutdownNow();super.onDestroy()
    }
    companion object { private const val PICK=4137 }
}
