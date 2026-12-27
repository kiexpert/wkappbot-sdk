package kr.kivilab.appbot.ui
import java.nio.file.Files
import java.nio.file.Path
fun main(args:Array<String>){
    val bank=checkNotNull(Rank15PublicCandidateBundle.load(Files.newInputStream(Path.of(args.single()))))
    val pcm=ShortArray(5600){i->if(i<1600)0 else (if(i%20<10)2400 else -2400).toShort()};val original=pcm.copyOf()
    val direct=bank.reviewAlignedSequence(RetrySoundCode.sketch(pcm,pcm.size).toIntArray())
    val fallback=checkNotNull(RelativeRank15Review.reviewAligned(bank,pcm,pcm.size,null));check(fallback.legacy==direct && fallback.relative==null)
    val weak=checkNotNull(RelativeRank15Review.reviewAligned(bank,pcm,pcm.size,1601));check(weak.legacy==direct && weak.relative==null)
    val quiet=checkNotNull(RelativeRank15Review.reviewAligned(bank,pcm,pcm.size,1600));check(quiet.legacy==direct&&quiet.relative==direct)
    check(pcm.contentEquals(original)&&RelativeRank15Review.reviewAligned(bank,pcm,0,1600)==null)
    pcm.fill(0);original.fill(0);println("PASS actual packaged review API full parity, zero-E0 parity, invalid/unverified prefix fallback, raw unchanged")
}
