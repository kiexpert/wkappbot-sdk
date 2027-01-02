import java.util.ArrayDeque
import kr.kivilab.appbot.ImeTextCommit
import org.json.JSONObject
import kr.kivilab.appbot.ui.WhisperImeReviewHint
import kr.kivilab.appbot.ui.SpeakerImeButtonProjection
import kr.kivilab.appbot.ui.VoiceHangulReview

// Fake editor holding real text and an active composing region, with the InputConnection
// semantics the production code relies on: commitText replaces the composing region, and
// finishComposingText keeps it as plain text.
private class InputConnection {
    val committed = mutableListOf<String>()
    val calls = mutableListOf<String>()
    var batchAccepted = true
    var text = ""
    var composing: String? = null
    fun displayed() = text + (composing ?: "")
    fun beginBatchEdit(): Boolean { calls += "beginBatchEdit"; return batchAccepted }
    fun endBatchEdit() { calls += "endBatchEdit" }
    fun finishComposingText(): Boolean {
        calls += "finishComposingText"
        composing?.let { text += it }
        composing = null
        return true
    }
    fun setComposingText(value: String, cursor: Int): Boolean {
        check(cursor == 1)
        calls += "setComposingText:$value"
        composing = value.ifEmpty { null }
        return true
    }
    fun commitText(value: String, cursor: Int): Boolean {
        check(cursor == 1)
        committed += value
        calls += "commitText:$value"
        text += value
        composing = null
        return true
    }
    fun deleteSurroundingText(n: Int, before: Int): Boolean {
        check(before == 0)
        calls += "deleteSurroundingText:$n"
        text = displayed().dropLast(n)
        composing = null
        return true
    }
    fun sendKeyEvent(event: KeyEvent): Boolean { calls += "sendKeyEvent:${event.keyCode}"; return true }
    fun composingByOtherKeyboard(value: String) { composing = value }
}
private class KeyEvent(val action: Int, val keyCode: Int) {
    companion object {
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val KEYCODE_ENTER = 66
        const val KEYCODE_DEL = 67
        const val KEYCODE_TAB = 61
        const val KEYCODE_SPACE = 62
        const val KEYCODE_BACK = 4
        const val KEYCODE_DPAD_UP = 19
        const val KEYCODE_DPAD_DOWN = 20
        const val KEYCODE_DPAD_LEFT = 21
        const val KEYCODE_DPAD_RIGHT = 22
    }
}
private class EditorInfo(
    val packageName: String = "test.memo", val imeOptions: Int = 0, val inputType: Int = 1,
) {
    companion object { const val IME_FLAG_NO_PERSONALIZED_LEARNING = 0x1000000 }
}
private object InputType {
    const val TYPE_MASK_CLASS = 15
    const val TYPE_CLASS_TEXT = 1
    const val TYPE_MASK_VARIATION = 4080
    const val TYPE_TEXT_VARIATION_NORMAL = 0
    const val TYPE_TEXT_VARIATION_SHORT_MESSAGE = 64
    const val TYPE_TEXT_VARIATION_LONG_MESSAGE = 80
}
private object PrivateDictationArchive {
    data class Entry(val value: String, val sequence: Long = 0L) { fun displayedText() = value }
}
private class LinearLayout {
    val children = mutableListOf<Button>()
    fun removeAllViews() = children.clear()
    fun addView(button: Button) { children += button }
}
private class TextView { var text: String = "" }
private class Button(@Suppress("UNUSED_PARAMETER") host: Replay) {
    var text: String = ""
    var contentDescription: String = ""
    var maxLines: Int = 0
    var maxWidth: Int = 0
    var click: (() -> Unit)? = null
    fun setOnClickListener(action: () -> Unit) { click = action }
}
private class Ui {
    private val now = ArrayDeque<() -> Unit>()
    private val delayed = mutableSetOf<Runnable>()
    fun post(action: () -> Unit) { now.add(action) }
    fun removeCallbacks(r: Runnable) { delayed.remove(r) }
    fun postDelayed(r: Runnable, ms: Long) { check(ms == 1000L); delayed += r }
    fun flush() { while (now.isNotEmpty()) now.removeFirst().invoke() }
    fun tick() { val jobs = delayed.toList(); delayed.clear(); jobs.forEach { it.run() } }
}
private class Io {
    private val actions = ArrayDeque<() -> Unit>()
    fun execute(action: () -> Unit) { actions.add(action) }
    fun flush() { while (actions.isNotEmpty()) actions.removeFirst().invoke() }
}
private class Replay {
    val ui = Ui(); private val archiveIo = Io()
    var currentInputConnection: InputConnection? = InputConnection()
    var currentInputEditorInfo: EditorInfo? = EditorInfo()
    val imeTextCommit = ImeTextCommit()
    private var editorEpoch = 0L
    private var viewActive = false
    private var loading = false
    private var inserting = false
    private var strip: LinearLayout? = LinearLayout()
    private var stripHeader: TextView? = TextView()
    private var renderedHint = WhisperImeReviewHint()
    private var rendered = emptyList<PrivateDictationArchive.Entry>()
    private val refresh = Runnable { loadStrip() }
    var sentences = listOf(PrivateDictationArchive.Entry("다음 정류장은 City Hall입니다."))
    var reads = 0
    private fun latestCaptions(): List<PrivateDictationArchive.Entry> { reads++; return sentences }
    var reviewReads = 0
    var hint = WhisperImeReviewHint()
    private fun latestReviewHint(@Suppress("UNUSED_PARAMETER") eligible: List<PrivateDictationArchive.Entry>): WhisperImeReviewHint {
        reviewReads++
        return hint
    }
    fun header() = stripHeader?.text.orEmpty()
    fun buttonLabel() = strip?.children?.singleOrNull()?.text
    fun labels() = strip?.children?.map { it.text }.orEmpty()
    fun descriptions() = strip?.children?.map { it.contentDescription }.orEmpty()
    fun buttonAt(index: Int) = strip?.children?.getOrNull(index)?.click
    private class Metrics(val density: Float = 1f)
    private class Resources(val displayMetrics: Metrics = Metrics())
    private val resources = Resources()
    fun start() { resetStrip(); viewActive = true; loadStrip() }
    fun stop() = resetStrip()
    fun finishWork() { archiveIo.flush(); ui.flush() }
    fun tick() { ui.tick(); finishWork() }
    fun button() = strip?.children?.singleOrNull()?.click
    // Production private methods inserted here by the runner. Android queues and editor are fakes.
    /* APPBOT_PRODUCTION_METHODS */
}
fun main() {
    val cases = linkedMapOf<String, () -> Unit>(
        "connection-null-then-ready" to {
            val r = Replay()
            r.currentInputConnection = null
            r.start(); r.finishWork(); check(r.button() == null)
            r.currentInputConnection = InputConnection()
            r.tick(); check(r.button() != null)
        },
        "connection-replaced-in-archive-read" to {
            val r = Replay(); r.start()
            r.currentInputConnection = InputConnection()
            r.finishWork(); check(r.button() == null)
            r.tick(); check(r.button() != null)
        },
        "detach-idles-and-drops-late-results" to {
            val r = Replay(); r.start(); r.stop(); r.finishWork()
            val reads = r.reads
            repeat(4) { r.tick() }
            check(r.button() == null && r.reads == reads)
        },
        "old-button-cannot-insert-into-new-connection" to {
            val r = Replay(); r.start(); r.finishWork()
            val prior = checkNotNull(r.button())
            val replacement = InputConnection()
            r.currentInputConnection = replacement
            prior(); r.finishWork(); r.tick()
            check(replacement.committed.isEmpty())
            checkNotNull(r.button())(); r.finishWork()
            check(replacement.committed.size == 1)
        },
        "no-replay-of-inflight-insert-after-reconnect" to {
            val r = Replay(); r.start(); r.finishWork()
            val original = checkNotNull(r.currentInputConnection)
            checkNotNull(r.button())()
            val replacement = InputConnection()
            r.currentInputConnection = replacement
            r.finishWork(); r.tick()
            check(original.committed.isEmpty() && replacement.committed.isEmpty())
        },
        "protected-editor-never-loads-captions" to {
            val r = Replay()
            r.currentInputEditorInfo = EditorInfo(imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
            r.start(); r.finishWork(); r.tick()
            check(r.reads == 0 && r.reviewReads == 0 && r.button() == null)
            check("검토 대기" !in r.header())
        },
        "caption-tap-ends-composing-before-commit" to {
            val r = Replay(); r.start(); r.finishWork()
            checkNotNull(r.button())(); r.finishWork()
            val connection = r.currentInputConnection!!
            check(connection.calls == listOf("beginBatchEdit", "finishComposingText",
                "commitText:다음 정류장은 City Hall입니다.", "endBatchEdit"))
            check(connection.committed == listOf("다음 정류장은 City Hall입니다."))
        },
        "caption-tap-ends-batch-only-when-the-editor-accepted-it" to {
            val r = Replay()
            r.currentInputConnection!!.batchAccepted = false
            r.start(); r.finishWork()
            checkNotNull(r.button())(); r.finishWork()
            val connection = r.currentInputConnection!!
            check(connection.calls == listOf("beginBatchEdit", "finishComposingText",
                "commitText:다음 정류장은 City Hall입니다."))
        },
        "empty-caption-never-ends-composing-or-commits" to {
            val r = Replay()
            r.sentences = listOf(PrivateDictationArchive.Entry(""))
            r.start(); r.finishWork()
            checkNotNull(r.button())(); r.finishWork()
            check(r.currentInputConnection!!.calls.isEmpty())
        },
        "foreign-composing-then-caption-appends-after-it" to {
            val r = Replay(); r.start(); r.finishWork()
            val c = r.currentInputConnection!!
            c.composingByOtherKeyboard("안녕")
            checkNotNull(r.button())(); r.finishWork()
            check(c.displayed() == "안녕다음 정류장은 City Hall입니다.")
        },
        "tool-composing-then-commit-replaces-in-place" to {
            val r = Replay(); r.start(); r.finishWork()
            val c = r.currentInputConnection!!
            check("\"ok\":true" in r.typeText("하", true))
            check("\"ok\":true" in r.typeText("한", true))
            val out = r.typeText("한글", false)
            check("\"ok\":true" in out && "\"len\":2" in out)
            check(c.displayed() == "한글")
            check(c.calls == listOf("setComposingText:하", "setComposingText:한", "commitText:한글"))
        },
        "foreign-composing-then-commit-keeps-the-word" to {
            val r = Replay(); r.start(); r.finishWork()
            val c = r.currentInputConnection!!
            c.composingByOtherKeyboard("안녕")
            val out = r.typeText("와", false)
            check("\"ok\":true" in out)
            check(c.displayed() == "안녕와")
            check(c.calls == listOf("beginBatchEdit", "finishComposingText", "commitText:와", "endBatchEdit"))
        },
        "tool-composing-then-empty-commit-cancels-it" to {
            val r = Replay(); r.start(); r.finishWork()
            val c = r.currentInputConnection!!
            check("\"ok\":true" in r.typeText("한", true))
            val out = r.typeText("", false)
            check("\"ok\":true" in out && "\"len\":0" in out)
            check(c.displayed() == "")
            check(c.composing == null)
            check(c.calls == listOf("setComposingText:한", "commitText:"))
        },
        "foreign-composing-with-empty-commit-behaves-as-before" to {
            val r = Replay(); r.start(); r.finishWork()
            val c = r.currentInputConnection!!
            c.composingByOtherKeyboard("안녕")
            val out = r.typeText("", false)
            check("\"ok\":true" in out && "\"len\":0" in out)
            check(c.displayed() == "")
            check(c.calls == listOf("commitText:"))
        },
        "ownership-ends-on-finish-key-delete-and-editor-switch" to {
            run {
                val r = Replay(); r.start(); r.finishWork()
                val c = r.currentInputConnection!!
                r.typeText("한", true); r.finishComposing()
                r.typeText("한글", false)
                check(c.displayed() == "한한글")
                check("finishComposingText" in c.calls.drop(1))
            }
            run {
                val r = Replay(); r.start(); r.finishWork()
                val c = r.currentInputConnection!!
                r.typeText("한", true); r.sendKey("SPACE")
                val mark = c.calls.size
                r.typeText("한글", false)
                check(c.calls.drop(mark).first() == "beginBatchEdit")
                check(c.displayed() == "한한글")
            }
            run {
                val r = Replay(); r.start(); r.finishWork()
                val c = r.currentInputConnection!!
                r.typeText("한", true); r.deleteBefore(0)
                val mark = c.calls.size
                r.typeText("한글", false)
                check(c.calls.drop(mark).first() == "beginBatchEdit")
            }
            run {
                val r = Replay(); r.start(); r.finishWork()
                val c = r.currentInputConnection!!
                r.typeText("한", true)
                r.stop(); r.start(); r.finishWork()
                val mark = c.calls.size
                r.typeText("한글", false)
                check(c.calls.drop(mark).first() == "beginBatchEdit")
                check(c.displayed() == "한한글")
            }
        },
        "review-mark-is-label-only-never-committed" to {
            val r = Replay()
            r.hint = WhisperImeReviewHint(2,setOf(0))
            r.start(); r.finishWork()
            check(r.buttonLabel() == "ⓘ …Hall입니다.")
            check("검토 대기 2개" in r.header())
            check(r.currentInputConnection!!.committed.isEmpty())
            checkNotNull(r.button())(); r.finishWork()
            check(r.currentInputConnection!!.committed.single() == "다음 정류장은 City Hall입니다.")
            r.hint = WhisperImeReviewHint()
            r.tick()
            check(r.buttonLabel() == "…Hall입니다.")
            check("검토 대기" !in r.header())
        },
        "compact-last-word-preserves-unicode-and-punctuation" to {
            val h = WhisperImeReviewHint()
            val inputs = listOf(
                "최종단어" to "…최종단어",
                "  한글 English!  " to "…English!",
                "one\n  두 줄입니다.\t" to "…줄입니다.",
                "one\u00a0two" to "…two",
                "한글 e\u0301." to "…e\u0301.",
                "한글 👨‍👩‍👧‍👦!" to "…👨‍👩‍👧‍👦!",
                "말 한" to "…한",
            )
            for ((input, expected) in inputs) check(h.label(0, input) == expected)
        },
        "duplicate-labels-remain-distinct-full-approved-sentences" to {
            val r = Replay()
            val first = PrivateDictationArchive.Entry("첫 번째 결과.\n 같은단어!", 1)
            val second = PrivateDictationArchive.Entry("두 번째 같은단어!  ", 2)
            r.sentences = listOf(first, second)
            r.start(); r.finishWork()
            check(r.labels() == listOf("…같은단어!", "…같은단어!"))
            check(r.descriptions() == listOf(first.value, second.value))
            check(r.currentInputConnection!!.committed.isEmpty())
            checkNotNull(r.buttonAt(1))(); r.finishWork()
            check(r.currentInputConnection!!.committed == listOf(second.value))
            checkNotNull(r.buttonAt(0))(); r.finishWork()
            check(r.currentInputConnection!!.committed == listOf(second.value, first.value))
            val stale = checkNotNull(r.buttonAt(0))
            r.sentences = listOf(second)
            stale(); r.finishWork()
            check(r.currentInputConnection!!.committed.size == 2)
        },
        "review-hint-cleared-on-detach-and-stale-editor" to {
            val r = Replay(); r.hint = WhisperImeReviewHint(5,setOf(0))
            r.start(); r.finishWork(); check("검토 대기 5개" in r.header())
            r.stop(); r.finishWork(); check("검토 대기" !in r.header() && r.button() == null)
            r.start(); r.currentInputConnection = InputConnection()
            r.finishWork(); check("검토 대기" !in r.header() && r.button() == null)
            r.currentInputEditorInfo = EditorInfo(imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
            r.tick(); check(r.currentInputConnection!!.committed.isEmpty() && r.button() == null)
        },
        "review-projection-exact-key-revision-eligibility" to {
            val k = WhisperImeReviewHint.Key("a",4,1000)
            val p = WhisperImeReviewHint.Key("a",5,1001)
            val other = WhisperImeReviewHint.Key("b",4,1000)
            val wrongTime = WhisperImeReviewHint.Key("a",4,999)
            val approved = WhisperImeReviewHint.Row(k,0,true,false)
            val revised = WhisperImeReviewHint.Row(k,1,true,true)
            val pending = WhisperImeReviewHint.Row(p,0,false,false)
            val facts = listOf(WhisperImeReviewHint.Fact(k,true),WhisperImeReviewHint.Fact(p,true))
            val h = WhisperImeReviewHint.project(listOf(approved,revised),listOf(pending,approved,
                WhisperImeReviewHint.Row(other,0,false,false),WhisperImeReviewHint.Row(wrongTime,0,false,false)),facts)
            check(h.pendingCount==1 && h.markedPositions == setOf(0))
            check(WhisperImeReviewHint.project(listOf(approved),listOf(approved),facts+facts.first()).markedPositions.isEmpty())
            check(WhisperImeReviewHint.project(listOf(revised),listOf(revised),facts) == WhisperImeReviewHint())
        },
        "future-speaker-projection-latest-per-real-source-session" to {
            fun row(session: String, seq: Long, time: Long, eligible: Boolean = true) =
                WhisperImeReviewHint.Row(WhisperImeReviewHint.Key(session, seq, time), 0, eligible, false)
            fun fact(row: WhisperImeReviewHint.Row, speaker: String) =
                SpeakerImeButtonProjection.ProducerFact(row.key, row.revision, speaker)
            val old = row("a",1,1)
            val otherSession = row("b",1,2)
            val otherSpeaker = row("a",2,3)
            val newest = row("a",3,4)
            val pending = row("a",4,5,false)
            val rows = listOf(old, newest, otherSpeaker, otherSession, pending)
            val facts = listOf(fact(old,"source1"),fact(newest,"source1"),fact(otherSession,"source1"),
                fact(otherSpeaker,"source2"),fact(pending,"source1"))
            val selected = SpeakerImeButtonProjection.select(rows,facts)
            check(selected == listOf(newest,otherSpeaker,otherSession))
            check(SpeakerImeButtonProjection.select(rows.reversed(),facts.reversed()) == selected)
            check(SpeakerImeButtonProjection.select(rows,emptyList()) == listOf(newest,otherSpeaker,otherSession,old))
            val next = row("a",5,6)
            check(SpeakerImeButtonProjection.select(rows + next,facts + fact(next,"source1")) ==
                listOf(next,otherSpeaker,otherSession))
        },
        "future-speaker-projection-abstains-stale-missing-duplicate-facts" to {
            val rows = (1L..12L).map { WhisperImeReviewHint.Row(WhisperImeReviewHint.Key("a",it,it),0,true,false) }
            val newest = rows.last()
            val older = rows[10]
            val f = SpeakerImeButtonProjection.ProducerFact(newest.key,0,"x")
            val g = SpeakerImeButtonProjection.ProducerFact(older.key,0,"x")
            check(SpeakerImeButtonProjection.select(rows, listOf(f,g)).let { it.size == 9 && newest in it && older !in it })
            val defaults = rows.reversed().take(9)
            for (facts in listOf(listOf(f.copy(revision=1),g), listOf(f,f,g),
                listOf(f,f.copy(sourceId="y"),g), listOf(f.copy(sourceId=" "),g), listOf(g))) {
                check(SpeakerImeButtonProjection.select(rows,facts) == defaults)
            }
            check(SpeakerImeButtonProjection.select(rows + newest,emptyList()) == defaults)
            check(newest !in SpeakerImeButtonProjection.select(rows + newest.copy(revision=1),listOf(f,g)))
            val corrected = newest.copy(eligible=false, corrected=true, revision=1)
            check(SpeakerImeButtonProjection.select(rows.dropLast(1) + corrected,emptyList()).first() == corrected)
        },
        "voice-hangul-review-ordered-jamo-compound-and-english" to {
            val src = VoiceHangulReview.Source("s",4,123,"measured-mono-route",0,1)
            fun slot(a: Int,b: Int,vararg ranked: String) = VoiceHangulReview.Slot(a,b,ranked.toList())
            val first = VoiceHangulReview.Syllable(slot(0,100,"ㅎ"),slot(100,200,"ㅏ"),slot(200,300,"ㄴ"))
            val second = VoiceHangulReview.Syllable(slot(300,400,"ㄱ"),slot(400,500,"ㅡ","ㅘ"),slot(500,600,"ㄹ","ㄶ"))
            val literal = VoiceHangulReview.Literal(600,700," AI ")
            val third = VoiceHangulReview.Syllable(slot(700,800,"ㅇ"),slot(800,900,"ㅙ"),slot(900,900,""))
            val parts = listOf(first,second,literal,third)
            val pick0 = VoiceHangulReview.Choice(0,0,0)
            val selected = VoiceHangulReview.Selection(src,listOf(pick0,pick0,pick0))
            check(VoiceHangulReview.preview(src,900,parts,selected) == "한글 AI 왜")
            check(VoiceHangulReview.preview(src,900,listOf(second),VoiceHangulReview.Selection(src,
                listOf(VoiceHangulReview.Choice(0,1,1)))) == "괂")
            val canonical = VoiceHangulReview.Syllable(slot(0,10,"ᄋ"),slot(10,20,"ᅡ"),slot(20,30,"ᆰ"))
            check(VoiceHangulReview.preview(src,30,listOf(canonical),VoiceHangulReview.Selection(src,listOf(pick0))) == "앍")
        },
        "voice-hangul-review-all-11172-modern-syllables" to {
            val src = VoiceHangulReview.Source("s",1,1,"measured",0,1)
            val selection = VoiceHangulReview.Selection(src,listOf(VoiceHangulReview.Choice(0,0,0)))
            val initials = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
            val medials = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
            val codas = listOf("") + "ㄱㄲㄳㄴㄵㄶㄷㄹㄺㄻㄼㄽㄾㄿㅀㅁㅂㅄㅅㅆㅇㅈㅊㅋㅌㅍㅎ".map { it.toString() }
            for (l in initials.indices) for (v in medials.indices) for (t in codas.indices) {
                val part = VoiceHangulReview.Syllable(
                    VoiceHangulReview.Slot(0,1,listOf(initials[l].toString())),
                    VoiceHangulReview.Slot(1,2,listOf(medials[v].toString())),
                    VoiceHangulReview.Slot(2,3,listOf(codas[t])))
                val expected = (0xAC00 + (l * 21 + v) * 28 + t).toChar().toString()
                check(VoiceHangulReview.preview(src,3,listOf(part),selection) == expected)
            }
        },
        "voice-hangul-review-abstains-incomplete-ambiguous-and-stale" to {
            val src = VoiceHangulReview.Source("s",4,123,"actual-route",0,1)
            val pick0 = VoiceHangulReview.Choice(0,0,0)
            val good = VoiceHangulReview.Syllable(VoiceHangulReview.Slot(0,10,listOf("ㄱ")),
                VoiceHangulReview.Slot(10,20,listOf("ㅏ","ㅓ")),VoiceHangulReview.Slot(20,20,listOf("")))
            val selection = VoiceHangulReview.Selection(src,listOf(pick0))
            fun preview(s: VoiceHangulReview.Syllable) = VoiceHangulReview.preview(src,40,listOf(s),selection)
            check(preview(good) == "가")
            check(preview(good.copy(initial=good.initial.copy(ranked=emptyList()))) == null)
            check(preview(good.copy(initial=good.initial.copy(ranked=listOf("ㅏ")))) == null)
            check(preview(good.copy(medial=good.medial.copy(ranked=listOf("ㅏ","ᅡ")))) == null)
            check(preview(good.copy(coda=good.coda.copy(ranked=emptyList()))) == null)
            check(preview(good.copy(coda=good.coda.copy(ranked=listOf("ㄱ")))) == null)
            check(preview(good.copy(medial=good.medial.copy(startMs=5))) == null)
            check(VoiceHangulReview.preview(src,40,listOf(good,good),selection.copy(choices=listOf(pick0,pick0))) == null)
            check(VoiceHangulReview.preview(src,40,listOf(good),selection.copy(choices=emptyList())) == null)
            check(VoiceHangulReview.preview(src,40,listOf(good),selection.copy(choices=listOf(pick0.copy(medial=2)))) == null)
            check(VoiceHangulReview.preview(src.copy(stream="other"),40,listOf(good),selection) == null)
            check(VoiceHangulReview.preview(src.copy(revision=1),40,listOf(good),selection) == null)
            check(VoiceHangulReview.preview(src.copy(evidenceGeneration=2),40,listOf(good),selection) == null)
            check(VoiceHangulReview.preview(src,40,listOf(good, VoiceHangulReview.Literal(20,30,"한")),selection) == null)
        },
        "review-count-bounded-to-recent-nine-and-no-ids" to {
            val rows = (0..11).map { WhisperImeReviewHint.Row(WhisperImeReviewHint.Key("secret-session",it.toLong(),it.toLong()),0,false,false) }
            val facts = rows.map { WhisperImeReviewHint.Fact(it.key,true) }
            val h = WhisperImeReviewHint.project(emptyList(),rows,facts)
            check(h.pendingCount <= 9 && h.markedPositions.isEmpty())
            check("secret-session" !in h.header())
        },
    )
    var passed = 0
    for ((name, test) in cases) {
        try { test(); println("PASS $name"); passed++ }
        catch (e: IllegalStateException) { println("FAIL $name: ${e.message}") }
    }
    println("RESULT $passed/${cases.size}")
    check(passed == cases.size)
}
