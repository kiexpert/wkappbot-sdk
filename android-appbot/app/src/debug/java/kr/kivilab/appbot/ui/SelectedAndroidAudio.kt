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

    /** Explicit first five minutes of owner-selected local audio (known file length
     * <=128 MiB), not a background listener. Codec bytes are borrowed, 16-bit PCM
     * only, and only bounded mono input supplied to the no-persistence comparator. */
    fun replay(context: Context,uri: Uri,current:()->Boolean,
        consume:(ShortArray,Int)->Unit):Outcome {
        if(!current() || !hasSelectedLocalGrant(context,uri))return Outcome.UNAVAILABLE
        val extractor=MediaExtractor()
        var codec:MediaCodec?=null
        var started=false
        var core:SelectedAudioReplayCore?=null
        val scratch=ShortArray(4096)
        var rate=0;var channels=0
        try {
            val afd=context.contentResolver.openAssetFileDescriptor(uri,"r")?:return Outcome.UNAVAILABLE
            afd.use {
                val size=afd.length
                if(size !in 1..128L*1024*1024 || !current())return Outcome.UNAVAILABLE
                extractor.setDataSource(afd.fileDescriptor,afd.startOffset,size)
                val index=(0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true
                }?:return Outcome.UNAVAILABLE
                val format=extractor.getTrackFormat(index)
                val mime=format.getString(MediaFormat.KEY_MIME)?:return Outcome.UNAVAILABLE
                if(!current())return Outcome.CANCELED
                extractor.selectTrack(index)
                format.setInteger(MediaFormat.KEY_PCM_ENCODING,AudioFormat.ENCODING_PCM_16BIT)
                val decoder=MediaCodec.createDecoderByType(mime);codec=decoder
                decoder.configure(format,null,null,0)
                decoder.start();started=true
                val info=MediaCodec.BufferInfo()
                var eosIn=false;var eosOut=false
                var lastProgress=System.nanoTime()
                while(current() && !eosOut && core?.atLimit!=true) {
                    var progressed=false
                    if(!eosIn) {
                        val i=decoder.dequeueInputBuffer(5_000)
                        if(i>=0) {
                            val buffer=decoder.getInputBuffer(i)?:return Outcome.UNAVAILABLE
                            buffer.clear()
                            val count=extractor.readSampleData(buffer,0)
                            if(count<0) {
                                decoder.queueInputBuffer(i,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);eosIn=true
                            } else {
                                if(count>buffer.capacity() || extractor.sampleTime<0)return Outcome.UNAVAILABLE
                                decoder.queueInputBuffer(i,0,count,extractor.sampleTime,0)
                                extractor.advance()
                            }
                            progressed=true
                        }
                    }
                    val o=decoder.dequeueOutputBuffer(info,5_000)
                    if(o==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f=decoder.outputFormat
                        val r=f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        val c=f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        val encoding=if(f.containsKey(MediaFormat.KEY_PCM_ENCODING))f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                        if(r !in 8_000..192_000 || c !in 1..8 || encoding!=AudioFormat.ENCODING_PCM_16BIT)return Outcome.UNAVAILABLE
                        if(core==null) {
                            rate=r;channels=c;core=SelectedAudioReplayCore(rate,channels,current,consume)
                        } else if(rate!=r || channels!=c)return Outcome.UNAVAILABLE
                        progressed=true
                    } else if(o>=0) {
                        try {
                            if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0) {
                                val active=core?:return Outcome.UNAVAILABLE
                                val bytes=decoder.getOutputBuffer(o)?:return Outcome.UNAVAILABLE
                                if(info.offset<0 || info.size<0 || info.offset>bytes.capacity()-info.size ||
                                    info.size%(2*channels)!=0)return Outcome.UNAVAILABLE
                                bytes.position(info.offset);bytes.limit(info.offset+info.size);bytes.order(ByteOrder.LITTLE_ENDIAN)
                                val maxShorts=scratch.size/channels*channels
                                while(current() && bytes.remaining()>0 && !active.atLimit) {
                                    val n=minOf(maxShorts,bytes.remaining()/2)
                                    for(i in 0 until n)scratch[i]=bytes.short
                                    try { if(!active.offer(scratch,n))return Outcome.CANCELED }
                                    finally { scratch.fill(0) }
                                }
                            }
                            eosOut=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0
                            progressed=true
                        } finally { decoder.releaseOutputBuffer(o,false) }
                    }
                    if(progressed)lastProgress=System.nanoTime()
                    else if(System.nanoTime()-lastProgress>5_000_000_000L)return Outcome.UNAVAILABLE
                }
                if(!current())return Outcome.CANCELED
                val active=core?:return Outcome.UNAVAILABLE
                val limited=active.atLimit
                if(!active.finish())return Outcome.CANCELED
                return if(limited) Outcome.LIMIT_REACHED else Outcome.COMPLETED
            }
        } catch(_:Exception) {return if(current())Outcome.UNAVAILABLE else Outcome.CANCELED}
        finally {
            core?.close();scratch.fill(0)
            val c=codec
            if(c!=null) {
                if(started)runCatching { c.stop() }
                runCatching { c.release() }
            }
            runCatching { extractor.release() }
        }
    }
}
