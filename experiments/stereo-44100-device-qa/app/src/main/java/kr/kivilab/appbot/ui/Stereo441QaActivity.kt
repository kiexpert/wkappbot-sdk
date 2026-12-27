package kr.kivilab.appbot.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.MicrophoneInfo
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import org.json.JSONObject

/** Disposable emulator-only visible diagnostic. No production dependency or ASR output. */
class Stereo441QaActivity : Activity() {
    @Volatile private var visible = false
    @Volatile private var stop = false
    private lateinit var status:TextView
    private lateinit var start:Button
    private var running=false
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        status=TextView(this).apply { text="QA READY" }
        start=Button(this).apply { text="Start stereo QA"; setOnClickListener {
            if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO),1)
            else begin()
        } }
        setContentView(LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;addView(status);addView(start) })
        // Package is never installed by runner on a non-QEMU serial; second local guard.
        if(!Build.FINGERPRINT.contains("generic",true) && !Build.HARDWARE.contains("ranchu",true)) {
            start.isEnabled=false;status.text="QA BLOCKED: not emulator"
        }
    }
    override fun onResume(){super.onResume();visible=true}
    override fun onPause(){visible=false;stop=true;super.onPause()}
    override fun onRequestPermissionsResult(requestCode:Int,permissions:Array<out String>,grantResults:IntArray){
        super.onRequestPermissionsResult(requestCode,permissions,grantResults)
        status.text=if(grantResults.firstOrNull()==PackageManager.PERMISSION_GRANTED) "QA PERMISSION GRANTED" else "QA PERMISSION DENIED"
    }
    private fun authorized()=visible && !stop && checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED
    private fun begin(){
        if(running || !visible)return
        stop=false
        if(!authorized())return
        running=true;start.isEnabled=false;File(filesDir,"report.json").delete()
        status.text="QA STARTING"
        Thread({
            val result=collect()
            File(filesDir,"report.tmp").writeText(result.toString())
            check(File(filesDir,"report.tmp").renameTo(File(filesDir,"report.json")))
            runOnUiThread { status.text="QA COMPLETE";running=false;start.isEnabled=true }
        },"stereo-441-qa").start()
    }
    private fun input(d:AudioDeviceInfo?)=d?.let { StereoCaptureContract.InputDevice(it.id,it.isSource) }
    private fun device(record:AudioRecord,c:AudioRecordingConfiguration)=StereoCaptureContract.corroborateDevice(
        c,{record.audioSessionId},{record.recordingState==AudioRecord.RECORDSTATE_RECORDING},
        {it.clientAudioSessionId},{it.isClientSilenced},{input(record.routedDevice)},{input(it.audioDevice)},
        {record.activeRecordingConfiguration})
    private fun fmt(f:AudioFormat)=StereoCaptureContract.Format(f.sampleRate,f.encoding==AudioFormat.ENCODING_PCM_16BIT,f.channelCount)
    private fun mics(r:AudioRecord)=r.activeMicrophones.map { m -> StereoCaptureContract.Mic(m.id,m.description,
        m.channelMapping.map { a -> StereoCaptureContract.Channel(a.first,a.second==MicrophoneInfo.CHANNEL_MAPPING_DIRECT) }) }
    private data class OwnProof(val session:Int,val device:StereoCaptureContract.DeviceProbe.Ready,val record:StereoCaptureContract.Format,
        val client:StereoCaptureContract.Format,val hardware:StereoCaptureContract.Format,val mics:List<StereoCaptureContract.Mic>)
    /** Actual own current route only. Mapping may be unknown for numeric diagnostics,
     * but never for virtual-direct-contract qualification or ASR (there is no ASR). */
    private fun own(record:AudioRecord):OwnProof? {
        if(!authorized())return null
        val c=record.activeRecordingConfiguration?:return null
        val session=record.audioSessionId
        val route=device(record,c) as? StereoCaptureContract.DeviceProbe.Ready?:return null
        if(c.isClientSilenced)return null
        val r=fmt(record.format);val f=fmt(c.clientFormat);val h=fmt(c.format)
        if(r.rate!=44100 || f.rate!=44100 || r.channels!=2 || f.channels!=2 || !r.pcm16 || !f.pcm16)return null
        val m=try { mics(record).sortedBy { it.id } } catch (_:java.io.IOException){return null}
        if(!authorized() || record.audioSessionId!=session || record.activeRecordingConfiguration!=c ||
            device(record,c)!=route || record.activeRecordingConfiguration!=c || !authorized())return null
        return OwnProof(session,route,r,f,h,m)
    }
    @android.annotation.SuppressLint("MissingPermission")
    private fun collect():JSONObject {
        val out=JSONObject().put("requested_rate",44100).put("requested_channels",2).put("source","mic")
            .put("production",false).put("physical_stereo",false).put("raw_pcm_retained",false)
            .put("completed",false).put("released",false)
        var record:AudioRecord?=null
        val scratch=ShortArray(882*2)
        val resampler=Stereo441Resampler()
        val evidence=Strict441Route.Evidence()
        val receipt=FixtureReceipt()
        var reads=0;var samples=0L;var zero=0;var invalid=0
        var outcome="rejected"
        try {
            if(!authorized())return out.put("reason","unauthorized")
            val min=AudioRecord.getMinBufferSize(44100,AudioFormat.CHANNEL_IN_STEREO,AudioFormat.ENCODING_PCM_16BIT)
            if(min<=0)return out.put("reason","min_buffer")
            record=AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(44100).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
                .setBufferSizeInBytes(maxOf(min,882*2*2*4)).build()
            if(record.state!=AudioRecord.STATE_INITIALIZED || !authorized())return out.put("reason","open")
            record.startRecording()
            if(record.recordingState!=AudioRecord.RECORDSTATE_RECORDING)return out.put("reason","start")
            val deadline=SystemClock.elapsedRealtime()+1000
            var first:OwnProof?=null
            while(authorized() && SystemClock.elapsedRealtime()<deadline && first==null){
                first=own(record);if(first==null)Thread.sleep(20)
            }
            val proof=first?:return out.put("reason","own_route_or_format_unavailable")
            out.put("record_rate",proof.record.rate).put("client_rate",proof.client.rate).put("device_rate",proof.hardware.rate)
                .put("record_channels",proof.record.channels).put("client_channels",proof.client.channels)
                .put("device_channels",proof.hardware.channels).put("device_pcm16",proof.hardware.pcm16)
                .put("mic_count",proof.mics.size).put("mapping",StereoCaptureContract.mappingKind(proof.mics).name)
                .put("virtual_direct_contract",Strict441Route.inspect(proof.record,proof.client,proof.hardware,
                    proof.device,false,proof.mics)!=null)
            runOnUiThread{status.text="QA CAPTURING"}
            val end=SystemClock.elapsedRealtime()+8000
            while(SystemClock.elapsedRealtime()<end && authorized()){
                if(own(record)!=proof){outcome="route_changed";break}
                val observedMs=SystemClock.elapsedRealtime()
                val n=record.read(scratch,0,scratch.size,AudioRecord.READ_NON_BLOCKING)
                if(n<0 || n>scratch.size || n%2!=0){invalid++;outcome="read_invalid";break}
                if(!authorized() || own(record)!=proof){outcome="route_changed";break}
                try {
                    if(n==0){zero++;Thread.sleep(5)}
                    else {reads++;samples+=n/2
                        resampler.push(scratch,n){_,l,r->evidence.observe(l,r);receipt.observe(l,r,observedMs)}
                    }
                } finally {scratch.fill(0)}
                outcome="observed"
            }
            if(!authorized())outcome="revoked"
            out.put("reason",outcome).put("completed",outcome=="observed" && reads>0 && invalid==0)
        } catch (_:RuntimeException){out.put("reason","platform_error")}
        catch (_:InterruptedException){Thread.currentThread().interrupt();out.put("reason","interrupted")}
        finally {
            out.put("positive_reads",reads).put("zero_reads",zero).put("invalid_reads",invalid)
                .put("actual_input_pairs",samples).put("output_pairs",resampler.clock().outputFrames)
                .put("digital_evidence",evidence.state.name)
                .put("fixture_distinct_first_start_ms",receipt.observationStarts()[0])
                .put("fixture_distinct_second_start_ms",receipt.observationStarts()[1])
                .put("fixture_duplicate_first_start_ms",receipt.observationStarts()[2])
                .put("fixture_duplicate_second_start_ms",receipt.observationStarts()[3])
                .put("fixture_distinct_first_ms",receipt.observationEnds()[0])
                .put("fixture_distinct_second_ms",receipt.observationEnds()[1])
                .put("fixture_duplicate_first_ms",receipt.observationEnds()[2])
                .put("fixture_duplicate_second_ms",receipt.observationEnds()[3])
                .put("fixture_windows",receipt.windows).put("fixture_distinct_received",receipt.distinctReceived)
                .put("fixture_duplicate_received",receipt.duplicateReceived)
                .put("fixture_phase0_distinct_windows",receipt.longestWindows()[0])
                .put("fixture_phase1_distinct_windows",receipt.longestWindows()[1])
                .put("fixture_phase0_duplicate_windows",receipt.longestWindows()[2])
                .put("fixture_phase1_duplicate_windows",receipt.longestWindows()[3])
            scratch.fill(0);resampler.reset();evidence.reset();receipt.reset()
            record?.let { r -> try { if(r.recordingState==AudioRecord.RECORDSTATE_RECORDING)r.stop() }
                catch (_:RuntimeException) {} finally{r.release()} }
            out.put("released",true)
        }
        return out
    }
}
