package kr.kivilab.appbot.ui

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Numeric-only two-phase challenge receipt, independent of the lane classifier.
 * 20ms at 16k contains integer cycles of both challenge frequencies.
 * No PCM is stored: streaming dot products and energy only. */
internal class FixtureReceipt {
    companion object {
        const val WINDOW = 320
        const val MIN_WINDOWS = 25
        private val refs = arrayOf(1000, 2600).map { hz ->
            Array(WINDOW) { i ->
                val phase = 2 * PI * hz * i / 16000
                doubleArrayOf(cos(phase),sin(phase))
            }
        }
    }
    private val energy=DoubleArray(2)
    private val dots=Array(2){Array(2){DoubleArray(2)}}
    private var n=0
    private val streaks=IntArray(4)
    private val longest=IntArray(4)
    private val streakStart=LongArray(4)
    private val acceptedStart=LongArray(4)
    private val acceptedEnd=LongArray(4)
    private var windowStart=0L
    private var distinctFirst=false
    private var duplicateFirst=false
    val distinctFirstReceived get()=distinctFirst
    val duplicateFirstReceived get()=duplicateFirst
    private var distinctSecond=0
    private var duplicateSecond=0
    var distinctReceived=false; private set
    var duplicateReceived=false; private set
    var windows=0; private set
    fun observe(l:Short,r:Short,observedMs:Long=0L){
        if(n==0)windowStart=observedMs
        channel(0,l.toDouble());channel(1,r.toDouble())
        if(++n!=WINDOW)return
        val tags=IntArray(2){c ->
            val fractions=DoubleArray(2){f ->
                if(energy[c]<=0)0.0 else 2*(dots[c][f][0]*dots[c][f][0]+dots[c][f][1]*dots[c][f][1])/(WINDOW*energy[c])
            }
            // RMS >= 500; intended frequency explains >= 80% energy, other <= 5%.
            when {
                energy[c] < WINDOW*500.0*500 -> -1
                fractions[0]>=.8 && fractions[1]<=.05 -> 0
                fractions[1]>=.8 && fractions[0]<=.05 -> 1
                else -> -1
            }
        }
        val kind=when {
            tags[0]==0 && tags[1]==1 -> 0
            tags[0]==1 && tags[1]==0 -> 1
            tags[0]==0 && tags[1]==0 -> 2
            tags[0]==1 && tags[1]==1 -> 3
            else -> -1
        }
        for(i in streaks.indices){
            if(kind==i){
                if(streaks[i]==0)streakStart[i]=windowStart
                streaks[i]++
            }else{streaks[i]=0;streakStart[i]=0L}
            longest[i]=maxOf(longest[i],streaks[i])
        }
        // Require phase A then phase B, each sustained at least 500ms.
        if(!distinctFirst && streaks[0]>=MIN_WINDOWS){
            distinctFirst=true;accept(0,observedMs)
        }
        if(!duplicateFirst && streaks[2]>=MIN_WINDOWS){
            duplicateFirst=true;accept(2,observedMs)
        }
        distinctSecond=if(distinctFirst && kind==1)distinctSecond+1 else 0
        duplicateSecond=if(duplicateFirst && kind==3)duplicateSecond+1 else 0
        if(!distinctReceived && distinctSecond>=MIN_WINDOWS){
            distinctReceived=true;accept(1,observedMs)
        }
        if(!duplicateReceived && duplicateSecond>=MIN_WINDOWS){
            duplicateReceived=true;accept(3,observedMs)
        }
        windows++;n=0;energy.fill(0.0)
        dots.forEach{c->c.forEach{it.fill(0.0)}}
    }
    private fun accept(phase:Int,end:Long){
        acceptedStart[phase]=streakStart[phase];acceptedEnd[phase]=end
    }
    fun observationStarts()=acceptedStart.copyOf()
    fun observationEnds()=acceptedEnd.copyOf()
    private fun channel(c:Int,v:Double){
        energy[c]+=v*v
        for(f in refs.indices){
            dots[c][f][0]+=v*refs[f][n][0];dots[c][f][1]+=v*refs[f][n][1]
        }
    }
    fun longestWindows()=longest.copyOf()
    fun reset(){
        n=0;windows=0;energy.fill(0.0);dots.forEach{c->c.forEach{it.fill(0.0)}}
        streaks.fill(0);longest.fill(0);streakStart.fill(0L);acceptedStart.fill(0L);acceptedEnd.fill(0L);windowStart=0L;distinctFirst=false;duplicateFirst=false
        distinctSecond=0;duplicateSecond=0;distinctReceived=false;duplicateReceived=false
    }
}
