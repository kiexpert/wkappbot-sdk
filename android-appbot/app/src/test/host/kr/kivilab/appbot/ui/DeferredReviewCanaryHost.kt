package kr.kivilab.appbot.ui

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

/** Host-only actual JNI graph with a finite PUBLIC PCM source and a synthetic VAD
 * endpoint. No live recording, physical microphone, transcripts in logs or files.
 * Model root contains digest-addressed public model; passed digest independently verified. */
fun main(args: Array<String>) {
    require(args.size == 4)
    val root=Path.of(args[0]); val model=OfflineWhisperSession.Model(args[1].toLong(),args[2])
    val raw=Files.readAllBytes(Path.of(args[3]))
    require(raw.size in 3200..576000 && raw.size % 640 == 0)
    val pcm=ShortArray(raw.size/2)
    ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
    raw.fill(0)
    var authorized=true
    val primary=checkNotNull(OfflineWhisperSession.open(root,model){authorized})
    val retry=checkNotNull(OfflineWhisperSession.open(root,model){authorized})
    try {
        var position=0
        var silenceFrames=0
        var voiceFrames=0
        var primaryCalls=0
        var retryCalls=0
        var originalKey: DeferredRecognitionQueue.Key?=null
        var originalText: String?=null
        var writes=0
        val results=OfflineDictationResults({ session,seq,at,text,ime ->
            check(!ime); check(writes==0); writes++
            originalKey=DeferredRecognitionQueue.Key(session,seq,at)
            originalText=text
            OfflineDictationResults.Write.INSERTED
        })
        val lifecycle=DictationCaptureLifecycle(results)
        val canary=DeferredReviewCanary(true,{authorized},.80)
        val graph=OfflineDictationPipeline(results,lifecycle,checkNotNull(lifecycle.start(true,true,true,true)),
            object:LocalPcmCapture.Source {
                override fun activeDeviceId()=7
                override fun read(buffer:ShortArray):Int {
                    if(position<pcm.size) {
                        pcm.copyInto(buffer,0,position,position+320); position+=320; return 320
                    }
                    if(silenceFrames++<32){buffer.fill(0);return 320}
                    return 0
                }
                override fun close()=Unit
            },{authorized},
            BoundedOfflineUtterance(object:BoundedOfflineUtterance.Detector {
                override fun speech(frame:ShortArray)=voiceFrames++<pcm.size/320
                override fun reset()=Unit
            },{_,_->error("unexpected baseline decode")},{data,n->
                primaryCalls++; primary.probeLexicalReview(data,n)
            }),canary)
        graph.use {
            repeat(pcm.size/320+32){ graph.advance() }
            check(primaryCalls==1 && writes==1)
            val descriptor=canary.descriptors().single()
            check(descriptor.key==originalKey && descriptor.soundCodes.isNotEmpty())
            // Full-buffer last read means backlog; transient idle without explicit guarantee is also rejected.
            check(graph.retryAtQuiescentWindow(true,{error("unexpected abort")}){_,_->error("unexpected retry")}==null)
            graph.advance()
            check(graph.retryAtQuiescentWindow(false,{error("unexpected abort")}){_,_->error("unexpected retry")}==null)
            // Finite PUBLIC fixture has no producer of further samples; not a live-mic proof.
            val candidate=checkNotNull(graph.retryAtQuiescentWindow(true,retry::stop){data,stillAllowed->
                check(stillAllowed());retryCalls++
                (retry.decodeReviewOnly(data,data.size) as? OfflineDictationPipeline.Observation.Endpoint)?.text
            })
            check(candidate.key==originalKey && candidate.originalText==originalText)
            check(writes==1 && primaryCalls==1 && retryCalls==1 && graph.mayShowRetry(candidate))
            check(graph.retryAtQuiescentWindow(true,retry::stop){_,_->error("duplicate retry")}==null)
            println("REAL JNI finite host graph PASS samples=${descriptor.sampleCount} lexicalTokens=${descriptor.lexicalTokens} meanP=${descriptor.meanTokenP} moreEvidence=${descriptor.soundCodes.size} originalUnchanged=true reviewEqualsOriginal=${candidate.text==originalText} calls=1+1 writes=1")
            authorized=false
            check(!graph.mayShowRetry(candidate))
        }
    } finally {
        authorized=false;primary.close();retry.close();pcm.fill(0)
    }
}
