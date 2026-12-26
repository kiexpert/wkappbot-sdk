package kr.kivilab.appbot.ui

/** No speaker identification. Owner marks exact interval and explicitly confirms
 * their own speech AND its text. Calls often contain another person; unknown or
 * mixed/counterparty content must never enter a personalized candidate bank. */
internal object OwnerPersonalizationAdmission {
    enum class Ownership { OWNER_MANUALLY_CONFIRMED, COUNTERPARTY, MIXED, UNKNOWN }
    data class Mark(val epoch: Long, val startSample: Long, val endSample: Long,
        val ownership: Ownership, val verifiedText: String?, val explicitTextConfirmation: Boolean)
    data class Candidate(val localToken: Int, val verifiedText: String)
    // This is deliberately a review-only ingest seam. No automatic canonical
    // token promotion or writes; extractor is called only on eligible own interval.
    fun candidate(mark: Mark, currentEpoch: Long, suppliedStart: Long, suppliedEnd: Long,
        length: Int,current:()->Boolean, extract:()->Int?):Candidate? {
        if(!current() || mark.epoch!=currentEpoch || mark.ownership!=Ownership.OWNER_MANUALLY_CONFIRMED ||
            !mark.explicitTextConfirmation || mark.startSample<0 || mark.endSample<=mark.startSample ||
            suppliedStart!=mark.startSample || suppliedEnd!=mark.endSample ||
            length !in 1..288_000 || suppliedEnd-suppliedStart!=length.toLong())return null
        val text=mark.verifiedText?.takeIf { it.isNotBlank() && it.length<=1600 && it.none(Char::isISOControl) }?:return null
        val token=extract()?.takeIf { it in 0..32767 }?:return null
        if(!current())return null
        return Candidate(token,text)
    }
}
