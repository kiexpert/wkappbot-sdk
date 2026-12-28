package kr.kivilab.appbot.ui
import java.io.*
fun main() {
 val input=DataInputStream(BufferedInputStream(System.`in`)); val out=DataOutputStream(BufferedOutputStream(System.out))
 while(true) {
  val n=try { input.readInt() } catch (_: EOFException) { break }
  require(n in 512..288000)
  val pcm=ShortArray(n){ java.lang.Short.reverseBytes(input.readShort()) }
  val d=Rank15BandOnset.Detector()
  val h=Rank15BandOnset.Detector(.5)
  val codes=RetrySoundCode.sketch(pcm,n)
  out.writeInt(codes.size); codes.forEach{out.writeShort(it)}
  val frames=(n-512)/160+1
  out.writeInt(frames)
  for(off in 0..n-512 step 160) { out.writeInt(d.observe(pcm,off).onset); out.writeInt(h.observe(pcm,off).onset) }
  pcm.fill(0); d.reset(); h.reset(); out.flush()
 }
}
