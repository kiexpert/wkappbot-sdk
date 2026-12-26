package kr.kivilab.appbot.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ApplicationInfo
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Process
import java.nio.ByteOrder

/** No attachment, upload, storage scan, persisted URI grant or microphone operation.
 * This prototype accepts only Android's known local document providers; other
 * providers require separate verification rather than guessing a cloud URI is local. */
internal object SelectedAndroidAudio {
    private val localAuthorities=setOf(
        "com.android.providers.media.documents",
        "com.android.externalstorage.documents",
        "com.android.providers.downloads.documents",
    )
    fun picker()=Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type="audio/*"
        putExtra(Intent.EXTRA_LOCAL_ONLY,true)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    fun hasSelectedLocalGrant(context: Context, uri: Uri): Boolean {
        val authority=uri.authority?:return false
        if(uri.scheme!="content" || authority !in localAuthorities)return false
        // Do not trust a lookalike third-party provider merely by URI syntax.
        val provider=context.packageManager.resolveContentProvider(authority,0)?:return false
        val flags=provider.applicationInfo?.flags?:return false
        if(flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)==0)return false
        return context.checkUriPermission(uri,Process.myPid(),Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION)==PackageManager.PERMISSION_GRANTED
    }

    enum class Outcome { COMPLETED, LIMIT_REACHED, CANCELED, UNAVAILABLE }
    // Fixed diagnostic categories, no URI, path, timestamp, sample data or exception text.
    enum class Reason {
        COMPLETE, LIMIT, CANCEL, GRANT, EXTRACTOR_INIT, DESCRIPTOR, SIZE, TRACK, MIME,
        DATA_SOURCE, CODEC_CREATE, CODEC_CONFIG, CODEC_START, INPUT_WAIT, INPUT_BUFFER,
        SAMPLE_READ, SAMPLE_TRACK, SAMPLE_SIZE, SAMPLE_TIMESTAMP, INPUT_QUEUE,
        OUTPUT_WAIT, OUTPUT_FORMAT, OUTPUT_BUFFER, OUTPUT_SIZE, PCM_CONSUME,
        OUTPUT_RELEASE, NO_PROGRESS, NO_PCM, CORE_FINISH
    }
    enum class Failure { NONE, CODEC, SECURITY, IO, ARGUMENT, STATE, OTHER }
    data class Result(val outcome:Outcome,val reason:Reason,val failure:Failure=Failure.NONE)

    /** Audio packet timestamps may start negative (AAC priming/edit lists).
     * Offset by the first actual sample timestamp; preserve every packet,
     * relative timestamp and order. EOS uses last accepted nonnegative time. */
    internal class PresentationClock {
        private var origin:Long?=null
        var last:Long=0
            private set
        fun next(raw:Long):Long? {
            val base=origin?:raw
            val normalized=try {Math.subtractExact(raw,base)} catch(_:ArithmeticException) {return null}
            if(normalized<0 || normalized<last)return null
            origin=base;last=normalized
            return normalized
        }
    }

    /** Explicit first five minutes of owner-selected local audio (known file length
     * <=128 MiB), not a background listener. Codec bytes are borrowed, 16-bit PCM
     * only, and only bounded mono input supplied to the no-persistence comparator. */
    fun replay(context: Context,uri: Uri,current:()->Boolean,
        consume:(ShortArray,Int)->Unit):Result {
        fun canceled()=Result(Outcome.CANCELED,Reason.CANCEL)
        fun unavailable(reason:Reason)=Result(Outcome.UNAVAILABLE,reason)
        if(!current())return canceled()
        if(!hasSelectedLocalGrant(context,uri))return unavailable(Reason.GRANT)
        var phase=Reason.EXTRACTOR_INIT
        var extractor:MediaExtractor?=null
        var codec:MediaCodec?=null
        var started=false
        var core:SelectedAudioReplayCore?=null
        val scratch=ShortArray(4096)
        var rate=0;var channels=0
        fun acceptFormat(f:MediaFormat):Boolean {
            val r=f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val c=f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val encoding=if(f.containsKey(MediaFormat.KEY_PCM_ENCODING))f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                else AudioFormat.ENCODING_PCM_16BIT
            if(r !in 8_000..192_000 || c !in 1..8 || encoding!=AudioFormat.ENCODING_PCM_16BIT)return false
            if(core==null) {
                rate=r;channels=c;core=SelectedAudioReplayCore(rate,channels,current,consume)
            } else if(rate!=r || channels!=c)return false
            return true
        }
        try {
            val media=MediaExtractor().also {extractor=it}
            phase=Reason.DESCRIPTOR
            val afd=context.contentResolver.openAssetFileDescriptor(uri,"r")?:return unavailable(phase)
            afd.use {
                phase=Reason.SIZE
                val size=afd.length
                if(!current())return canceled()
                if(size !in 1..128L*1024*1024)return unavailable(phase)
                phase=Reason.DATA_SOURCE
                media.setDataSource(afd.fileDescriptor,afd.startOffset,size)
                phase=Reason.TRACK
                val index=(0 until media.trackCount).firstOrNull {
                    media.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true
                }?:return unavailable(phase)
                val format=media.getTrackFormat(index)
                phase=Reason.MIME
                val mime=format.getString(MediaFormat.KEY_MIME)?:return unavailable(phase)
                if(!current())return canceled()
                phase=Reason.TRACK
                media.selectTrack(index)
                format.setInteger(MediaFormat.KEY_PCM_ENCODING,AudioFormat.ENCODING_PCM_16BIT)
                phase=Reason.CODEC_CREATE
                val decoder=MediaCodec.createDecoderByType(mime);codec=decoder
                phase=Reason.CODEC_CONFIG
                decoder.configure(format,null,null,0)
                phase=Reason.CODEC_START
                decoder.start();started=true
                val info=MediaCodec.BufferInfo()
                val clock=PresentationClock()
                var eosIn=false;var eosOut=false
                var lastProgress=System.nanoTime()
                while(current() && !eosOut && core?.atLimit!=true) {
                    var progressed=false
                    if(!eosIn) {
                        phase=Reason.INPUT_WAIT
                        val i=decoder.dequeueInputBuffer(5_000)
                        if(i>=0) {
                            phase=Reason.INPUT_BUFFER
                            val buffer=decoder.getInputBuffer(i)?:return unavailable(phase)
                            buffer.clear()
                            phase=Reason.SAMPLE_READ
                            val count=media.readSampleData(buffer,0)
                            if(count<0) {
                                phase=Reason.INPUT_QUEUE
                                decoder.queueInputBuffer(i,0,0,clock.last,MediaCodec.BUFFER_FLAG_END_OF_STREAM);eosIn=true
                            } else {
                                // An actual selected-track sample may have a negative initial
                                // timestamp. The extractor track/sample presence distinguishes EOS.
                                phase=Reason.SAMPLE_TRACK
                                if(media.sampleTrackIndex!=index)return unavailable(phase)
                                phase=Reason.SAMPLE_SIZE
                                if(count>buffer.capacity())return unavailable(phase)
                                phase=Reason.SAMPLE_TIMESTAMP
                                val timestamp=clock.next(media.sampleTime)?:return unavailable(phase)
                                phase=Reason.INPUT_QUEUE
                                decoder.queueInputBuffer(i,0,count,timestamp,0)
                                phase=Reason.SAMPLE_READ
                                media.advance()
                            }
                            progressed=true
                        }
                    }
                    phase=Reason.OUTPUT_WAIT
                    val o=decoder.dequeueOutputBuffer(info,5_000)
                    if(o==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        phase=Reason.OUTPUT_FORMAT
                        if(!acceptFormat(decoder.outputFormat))return unavailable(phase)
                        progressed=true
                    } else if(o>=0) {
                        try {
                            if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0) {
                                // Some codecs first expose actual PCM format on a buffer.
                                // Never infer output PCM properties from encoded input.
                                phase=Reason.OUTPUT_FORMAT
                                if(core==null && !acceptFormat(decoder.getOutputFormat(o)))return unavailable(phase)
                                val active=core?:return unavailable(phase)
                                phase=Reason.OUTPUT_BUFFER
                                val bytes=decoder.getOutputBuffer(o)?:return unavailable(phase)
                                phase=Reason.OUTPUT_SIZE
                                if(info.offset<0 || info.size<0 || info.offset>bytes.capacity()-info.size ||
                                    info.size%(2*channels)!=0)return unavailable(phase)
                                // Reset the buffer cursor only, never modify returned bytes.
                                bytes.clear();bytes.position(info.offset);bytes.limit(info.offset+info.size);bytes.order(ByteOrder.LITTLE_ENDIAN)
                                val maxShorts=scratch.size/channels*channels
                                phase=Reason.PCM_CONSUME
                                while(current() && bytes.remaining()>0 && !active.atLimit) {
                                    val n=minOf(maxShorts,bytes.remaining()/2)
                                    for(i in 0 until n)scratch[i]=bytes.short
                                    try { if(!active.offer(scratch,n))return canceled() }
                                    finally { scratch.fill(0) }
                                }
                            }
                            eosOut=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0
                            progressed=true
                        } finally {
                            // Release every acquired output buffer, including early rejection.
                            runCatching { decoder.releaseOutputBuffer(o,false) }
                                .onFailure { if(current()) throw OutputReleaseFailure() }
                        }
                    }
                    if(progressed)lastProgress=System.nanoTime()
                    else if(System.nanoTime()-lastProgress>5_000_000_000L)return unavailable(Reason.NO_PROGRESS)
                }
                if(!current())return canceled()
                val active=core?:return unavailable(Reason.NO_PCM)
                if(active.samples<=0)return unavailable(Reason.NO_PCM)
                val limited=active.atLimit
                phase=Reason.CORE_FINISH
                if(!active.finish())return canceled()
                return if(limited) Result(Outcome.LIMIT_REACHED,Reason.LIMIT) else Result(Outcome.COMPLETED,Reason.COMPLETE)
            }
        } catch(e:Exception) {
            if(!current())return canceled()
            val failure=when(e) {
                is MediaCodec.CodecException->Failure.CODEC
                is SecurityException->Failure.SECURITY
                is java.io.IOException->Failure.IO
                is IllegalArgumentException->Failure.ARGUMENT
                is IllegalStateException->Failure.STATE
                else->Failure.OTHER
            }
            return Result(Outcome.UNAVAILABLE,if(e is OutputReleaseFailure)Reason.OUTPUT_RELEASE else phase,failure)
        } finally {
            core?.close();scratch.fill(0)
            val c=codec
            if(c!=null) {
                if(started)runCatching { c.stop() }
                runCatching { c.release() }
            }
            runCatching { extractor?.release() }
        }
    }
    private class OutputReleaseFailure:IllegalStateException()
}
