package wkappbot.research.onset
import kotlin.math.sin
fun main(){
    val pcm=ShortArray(3200){i->if(i<1817) (i%7-3).toShort() else (2200*sin((i-1817)*.27)).toInt().toShort()}
    val baseline=SampleOnsetHint(1840,1728,1888,2300)
    val copy=pcm.copyOf()
    val r=checkNotNull(SampleEnergyRefiner.inspect(pcm,0,pcm.size,0,baseline,.0003))
    check(pcm.contentEquals(copy))
    check(r.sample in r.scannedFrom..r.scannedThrough && r.scannedThrough-r.scannedFrom<=192)
    val padded=ShortArray(3400);pcm.copyInto(padded,73)
    val shifted=baseline.copy(sample=11840,supportStart=11728,supportEnd=11888,observedThrough=12300)
    val q=checkNotNull(SampleEnergyRefiner.inspect(padded,73,pcm.size,10000,shifted,.0003))
    check(q.sample==r.sample+10000)
    for(i in 2300 until pcm.size)pcm[i]=Short.MAX_VALUE
    check(SampleEnergyRefiner.inspect(pcm,0,pcm.size,0,baseline,.0003)==r)
    check(SampleEnergyRefiner.inspect(pcm,0,pcm.size,0,baseline.copy(sample=null),.0003)==null)
    check(SampleEnergyRefiner.inspect(pcm,0,pcm.size,0,baseline.copy(observedThrough=1800),.0003)==null)
    repeat(1000){SampleEnergyRefiner.inspect(padded,73,3200,10000,shifted,.0003)}
    val us=LongArray(5000){ val t=System.nanoTime();check(SampleEnergyRefiner.inspect(padded,73,3200,10000,shifted,.0003)==q);System.nanoTime()-t }.sorted()
    println("PASS route/index offset parity, bounded/no future/absent/invalid and PCM unchanged; host helper p95_ns=${us[4749]}")
}
