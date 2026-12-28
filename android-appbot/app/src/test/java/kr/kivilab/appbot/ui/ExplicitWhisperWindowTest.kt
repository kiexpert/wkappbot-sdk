package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class ExplicitWhisperWindowTest {
    private class Graph(private val capacity: Int = 320000, private val vadVoice: Boolean = false) : AutoCloseable {
        var permitted = true
        var now = 10L
        var device: Int? = 3
        var count = 320
        var amplitude = 1
        var calls = 0
        var normalCalls = 0
        var borrowed: ShortArray? = null
        var duringDecode = {}
        var writes = mutableListOf<Pair<DeferredRecognitionQueue.Key,Boolean>>()
        val results = OfflineDictationResults({s,q,t,_,ime ->
            writes += DeferredRecognitionQueue.Key(s,q,t) to ime
            OfflineDictationResults.Write.INSERTED
        }, { now })
        val lifecycle = DictationCaptureLifecycle(results)
        val window = ExplicitWhisperWindow({permitted},{now}){pcm,n->
            calls++
            assertEquals(ExplicitWhisperWindow.SAMPLES,n)
            assertEquals(n,pcm.size)
            assertTrue(pcm.any{it != 0.toShort()})
            borrowed=pcm
            duringDecode()
            OfflineWhisperSession.LexicalProbe("quiet Korean API",
                RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(.3f,.4f)))
        }
        val graph = OfflineDictationPipeline(results,lifecycle,lifecycle.start(true,true,true,true)!!,
            object : LocalPcmCapture.Source {
                override val capacitySamples get()=capacity
                override fun activeDeviceId()=device
                override fun close()=Unit
                override fun read(buffer:ShortArray):Int {
                    for(i in buffer.indices) buffer[i]=(if(i % 2 == 0) amplitude else -amplitude).toShort()
                    return count
                }
            }, {permitted}, BoundedOfflineUtterance(object:BoundedOfflineUtterance.Detector {
                override fun speech(frame:ShortArray)=vadVoice && frame[0]!=0.toShort()
                override fun reset()=Unit
            }){_,_->
                normalCalls++
                OfflineDictationPipeline.Observation.Endpoint("baseline",OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
            }, whisperWindow=window)
        fun tick()=graph.advance()
        fun begin() {
            amplitude=0; count=320;tick()
            assertTrue(window.request());assertFalse(window.request())
            assertEquals(ExplicitWhisperWindow.Phase.WAITING,window.view().phase)
            count=0;tick();assertEquals(ExplicitWhisperWindow.Phase.CAPTURING,window.view().phase)
            count=320
        }
        fun frames(n:Int){repeat(n){now+=20;tick()}}
        override fun close()=graph.close()
    }

    @Test fun oneOwnerTapQuietOneShotNoOrdinaryVadDropOrIme() {
        Graph().use { g ->
            g.frames(300);assertEquals(0,g.calls);assertEquals(0,g.normalCalls);assertTrue(g.writes.isEmpty())
            g.begin();g.amplitude=1;g.frames(249)
            assertEquals(0,g.calls);g.frames(1)
            assertEquals(1,g.calls);assertEquals(0,g.normalCalls)
            assertEquals(1,g.writes.size)
            assertEquals(g.writes.single().first,g.window.view().key)
            assertFalse(g.writes.single().second);assertEquals(ExplicitWhisperWindow.Phase.REVIEW_READY,g.window.view().phase)
            assertTrue(g.borrowed!!.all { it==0.toShort() })
            g.frames(300);assertEquals(1,g.calls);assertEquals(1,g.writes.size)
        }
    }

    @Test fun noDigitalSignalDiscardedAndNoDecode() {
        Graph().use { g ->
            g.begin();g.amplitude=0;g.frames(250)
            assertEquals(0,g.calls);assertTrue(g.writes.isEmpty())
            assertEquals(ExplicitWhisperWindow.Phase.DISCARDED,g.window.view().phase)
        }
    }

    @Test fun staleWaitingAndIncompleteCaptureExpire() {
        Graph().use { g ->
            g.tick();assertTrue(g.window.request())
            // No empty read during the request lifetime, so no buffered audio is used.
            g.now+=2000;g.tick();assertEquals(ExplicitWhisperWindow.Phase.DISCARDED,g.window.view().phase)
            g.begin();g.amplitude=1;g.frames(10)
            g.now+=8000;g.count=0;g.tick()
            assertEquals(ExplicitWhisperWindow.Phase.DISCARDED,g.window.view().phase)
            assertEquals(0,g.calls);assertTrue(g.writes.isEmpty())
        }
    }

    @Test fun routeLossAndRevokeDuringCaptureOrDecode() {
        Graph().use { g ->
            g.begin();g.amplitude=1;g.frames(10);g.device=null;g.tick()
            assertEquals(ExplicitWhisperWindow.Phase.DISCARDED,g.window.view().phase)
            assertEquals(0,g.calls);assertTrue(g.writes.isEmpty())
        }
        Graph().use { g ->
            g.begin();g.amplitude=1;g.frames(10);g.permitted=false
            assertEquals(OfflineDictationPipeline.Outcome.CLOSED,g.tick())
            assertTrue(g.writes.isEmpty());assertEquals(0,g.calls);assertFalse(g.window.request())
        }
        Graph().use { g ->
            g.begin();g.amplitude=1
            g.duringDecode={g.permitted=false}
            g.frames(250);assertEquals(1,g.calls);assertTrue(g.writes.isEmpty())
            assertTrue(g.borrowed!!.all { it==0.toShort() });assertNull(g.window.view().key)
        }
    }

    @Test fun backlogUnsafeCancelsAndOrdinaryBusyUtteranceDoesNotStartWindow() {
        Graph(capacity=16000).use { g ->
            g.begin();g.amplitude=1
            Thread.sleep(650) // actual monitor minimum 1s, half-capacity threshold 500ms
            g.tick()
            assertEquals(ExplicitWhisperWindow.Phase.DISCARDED,g.window.view().phase)
            assertEquals(0,g.calls);assertTrue(g.writes.isEmpty())
        }
        Graph(vadVoice=true).use { g ->
            g.amplitude=100;g.tick();assertTrue(g.window.request())
            g.count=0;g.tick();assertEquals(ExplicitWhisperWindow.Phase.WAITING,g.window.view().phase)
            g.now+=2000;g.tick();assertEquals(ExplicitWhisperWindow.Phase.DISCARDED,g.window.view().phase)
        }
    }

    @Test fun closeMidCaptureAndDenyRequest() {
        Graph().use { g ->
            g.begin();g.frames(10);g.close();assertFalse(g.window.request())
            assertEquals(ExplicitWhisperWindow.Phase.CLOSED,g.window.view().phase)
            assertTrue(g.writes.isEmpty())
        }
        Graph().use { g -> g.permitted=false;assertFalse(g.window.request());assertEquals(0,g.calls) }
    }
}
