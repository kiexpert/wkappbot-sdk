package kr.kivilab.appbot.ui

/** Experimental adapter for the real endpoint graph. The production owner has no proven
 * independent decoder allocator yet; null configuration retains the legacy one worker. */
internal class TrackFinalQueue(
    boundSamples: Int,
    config: Config,
) : AutoCloseable {
    data class Config(
        val knownSlots: Int, val unknownSlots: Int,
        val confirmedTrack: (OfflineDictationResults.Utterance) -> Int?,
        val factory: (Int) -> TrackFinalScheduler.Decoder<OfflineDictationPipeline.Decoded>,
    )
    private val track = config.confirmedTrack
    private val work = TrackFinalScheduler(boundSamples, 128, config.knownSlots, config.unknownSlots, config.factory)
    private val entries = linkedMapOf<Long, DictationFinalQueue.Final>()
    private var epoch = 0L
    private var ordinal = 0L
    var backlog = DictationFinalQueue.Backlog(0,0)
        private set
    val idle get() = work.idle()

    /** One pending final = one actual capture-owned PCM. No copy or reinterpretation.
     * Preserve #1409 pressure policy: review-only live fallback where available,
     * otherwise explicitly wait (capture remains bounded). */
    fun submit(final: DictationFinalQueue.Final, current: () -> Boolean,
        apply: (DictationFinalQueue.Final, OfflineDictationPipeline.Decoded?) -> Unit,
        fromLive: (DictationFinalQueue.Final) -> Unit) {
        val id = ++ordinal
        var ownershipTransferred = false
        try {
            val job = TrackFinalScheduler.Job(TrackFinalScheduler.Key(epoch,id,track(final.key)),
                final.pending.pcm, final.pending.hasLexicalProbe,current)
            while (true) {
                when (work.submit(job)) {
                    TrackFinalScheduler.Admission.ACCEPTED -> { ownershipTransferred = true; entries[id] = final; return }
                    TrackFinalScheduler.Admission.STALE -> { final.pending.wipe(); apply(final,null); return }
                    TrackFinalScheduler.Admission.PRESSURE -> {
                        drain(apply)
                        if (work.hasRoom(job.pcm.size)) continue
                        if (work.abandonHeadIf({ entries[it.key.ordinal]?.liveText.isNullOrBlank().not() },
                                { old -> entries.remove(old.key.ordinal)?.let(fromLive) })) {
                            backlog = backlog.copy(archivedFromLive=backlog.archivedFromLive+1)
                        } else {
                            backlog = backlog.copy(waitedAtBound=backlog.waitedAtBound+1)
                            work.awaitChange()
                        }
                    }
                }
            }
        } catch (failure: Throwable) { if (!ownershipTransferred) final.pending.wipe(); throw failure }
    }
    fun drain(apply: (DictationFinalQueue.Final, OfflineDictationPipeline.Decoded?) -> Unit) {
        work.drain { job, decoded, _ -> entries.remove(job.key.ordinal)?.let { apply(it,decoded) } }
    }
    fun revoke(done: (DictationFinalQueue.Final) -> Unit) {
        work.revoke(++epoch)
        entries.values.forEach(done)
        entries.clear()
    }
    fun metrics() = work.metrics()
    override fun close() { work.close(); entries.clear() }
}

/** Each lease opens its own verified JNI model handle; OfflineWhisperSession also
 * allocates a fresh native whisper_state per call. No shared decoder lock or state.
 * This constructor is intentionally not invoked by OwnerOfflineDictation until
 * actual device resource/readiness gate is proven. */
internal class IndependentWhisperFinalLease(
    private val session: OfflineWhisperSession,
) : TrackFinalScheduler.Decoder<OfflineDictationPipeline.Decoded> {
    override fun decode(job: TrackFinalScheduler.Job): OfflineDictationPipeline.Decoded? {
        val pcm = job.pcm
        if (job.lexical) return session.probeLexicalReview(pcm,pcm.size)?.let {
            OfflineDictationPipeline.Decoded(OfflineDictationPipeline.Observation.Endpoint(
                it.reviewText, OfflineDictationResults.Evidence.CONFIRMED_REVIEW),it)
        }
        val result = session.decodeReviewOnly(pcm,pcm.size) as? OfflineDictationPipeline.Observation.Endpoint ?: return null
        return OfflineDictationPipeline.Decoded(result,null)
    }
    override fun cancel() = session.stop()
    override fun close() = session.close()
    companion object {
        fun open(root: java.nio.file.Path, model: OfflineWhisperSession.Model,
            authorized: () -> Boolean): IndependentWhisperFinalLease? =
            OfflineWhisperSession.open(root,model,authorized)?.let(::IndependentWhisperFinalLease)
    }
}
