package kr.kivilab.appbot.ui
/** Research-only separate gate, same existing DIRECT and digital evidence rule. */
internal object Strict441Route {
    const val RATE=44100
    data class Proof(val device:Int,val hardwareRate:Int,
        val directMapping:List<StereoCaptureContract.Mic>)
    fun inspect(record:StereoCaptureContract.Format,client:StereoCaptureContract.Format,
        device:StereoCaptureContract.Format,route:StereoCaptureContract.DeviceProbe,
        silenced:Boolean,mics:List<StereoCaptureContract.Mic>):Proof? {
        if(silenced || route !is StereoCaptureContract.DeviceProbe.Ready || route.id<=0)return null
        if(record.rate!=RATE || client.rate!=RATE || !record.pcm16 || !client.pcm16 ||
            record.channels!=2 || client.channels!=2 || device.channels!=2 || !device.pcm16 ||
            device.rate !in setOf(RATE,48000))return null
        if(StereoCaptureContract.mappingKind(mics)!=StereoCaptureContract.MappingKind.INDEPENDENT_DIRECT)return null
        return Proof(route.id,device.rate,mics.sortedBy { it.mapping.single().index })
    }
    class Evidence {
        private val meter=StereoCaptureContract.ChannelEvidence()
        private val pair=ShortArray(2)
        val state get()=meter.state
        fun observe(l:Short,r:Short) {
            pair[0]=l;pair[1]=r
            try{meter.observe(pair,2)}finally{pair.fill(0)}
        }
        fun reset(){pair.fill(0);meter.reset()}
    }
}
