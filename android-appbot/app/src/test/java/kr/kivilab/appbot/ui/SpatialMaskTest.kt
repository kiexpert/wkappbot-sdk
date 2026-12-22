package kr.kivilab.appbot.ui

import org.junit.Test

class SpatialMaskTest {
  @Test fun rejectsUnverifiedOrUnsupportedInputs() {
    val a=FloatArray(16000){k->(k%155)/155f}
    val b=FloatArray(16000){k->(k%131)/131f}
    check(SpatialMask.split(a,a,-4.0,4.0).reason=="duplicate_channels")
    check(SpatialMask.split(a,b,4.0,4.0).reason=="same_or_unresolved_direction")
    check(SpatialMask.split(a,b,Double.NaN,4.0).reason=="same_or_unresolved_direction")
    check(SpatialMask.split(a,b,-13.0,4.0).reason=="same_or_unresolved_direction")
    check(SpatialMask.split(FloatArray(100),FloatArray(100),-4.0,4.0).reason=="invalid_length")
    check(SpatialMask.split(a,b.copyOf(15999),-4.0,4.0).samples==null)
    check(SpatialMask.split(FloatArray(128001),FloatArray(128001),-4.0,4.0).samples==null)
    val c=a.copyOf();c[2]=Float.NaN
    check(SpatialMask.split(c,b,-4.0,4.0).reason=="invalid_or_silent")
    check(SpatialMask.split(FloatArray(16000),FloatArray(16000),-4.0,4.0).reason=="invalid_or_silent")
  }
}
