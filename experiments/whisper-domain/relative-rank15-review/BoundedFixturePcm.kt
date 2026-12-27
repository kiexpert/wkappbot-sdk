package kr.kivilab.appbot.ui
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** Research fixture input only: explicit root, direct ASCII PCM basenames, no link following. */
internal object BoundedFixturePcm {
    const val MAX_PCM_BYTES=576000
    private val basename=Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,123}\\.pcm")
    fun root(path:Path):Path=path.toAbsolutePath().normalize().also{require(Files.isDirectory(it,NOFOLLOW_LINKS)&&it.toRealPath()==it)}
    fun resolve(root:Path,name:String):Path {
        require(basename.matches(name)) { "Expected simple fixture PCM basename" }
        val normalized=this.root(root)
        return normalized.resolve(name).normalize().also{require(it.parent==normalized)}
    }
    // A growing or shrinking file can change after stat. Read exactly the approved
    // byte count, then at most one sentinel byte; never allocate from stream length.
    internal fun readExact(input:InputStream,dest:ByteArray) {
        var used=0
        while(used<dest.size){val n=input.read(dest,used,dest.size-used);require(n>0){"Truncated fixture"};used+=n}
        require(input.read()==-1){"Fixture grew past declared size"}
    }
    private fun readBounded(path:Path,max:Int,even:Boolean):ByteArray {
        val attrs=Files.readAttributes(path,BasicFileAttributes::class.java,NOFOLLOW_LINKS)
        val size=attrs.size()
        require(attrs.isRegularFile&&size in (if(even)1024L else 1L)..max.toLong()&&(!even||size%2==0L)){"Fixture type/size outside bound"}
        val bytes=ByteArray(size.toInt())
        try{Files.newInputStream(path,NOFOLLOW_LINKS).use{readExact(it,bytes)};return bytes}
        catch(e:Throwable){bytes.fill(0);throw e}
    }
    fun read(root:Path,name:String):ShortArray {
        val bytes=readBounded(resolve(root,name),MAX_PCM_BYTES,true)
        try{
            val buffer=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val pcm=ShortArray(buffer.remaining())
            try{buffer.get(pcm);return pcm}catch(e:Throwable){pcm.fill(0);throw e}
        }finally{bytes.fill(0)}
    }
    fun readLabels(path:Path):List<Char> = readText(path,4096).map {
        val ch=it.single();require(ch in '\uAC00'..'\uD7A3');ch
    }.also{require(it.isNotEmpty()&&it.size<=897&&it.distinct().size==it.size)}
    fun readText(path:Path,max:Int):List<String> {
        require(max in 1..131072)
        val bytes=readBounded(path,max,false)
        try{return bytes.decodeToString(throwOnInvalidSequence=true).lineSequence().filter{it.isNotEmpty()}.toList()}
        finally{bytes.fill(0)}
    }
}
