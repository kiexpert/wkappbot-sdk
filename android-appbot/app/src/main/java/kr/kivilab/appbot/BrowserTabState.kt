package kr.kivilab.appbot

/** What one browser tab is doing, shown as one word on its tab. [HELD] = the owner has it. */
internal enum class TabStatus {
    LOADING, DONE, FAILED, LOGIN, HELD;

    companion object {
        private val loginHosts = setOf("accounts", "login", "signin", "auth", "sso")
        private val loginSegments = setOf("login", "log-in", "log_in", "signin", "sign-in", "sign_in", "sso", "auth", "oauth",
            "oauth2", "authorize", "2fa", "mfa", "otp", "challenge", "checkpoint")

        /** What a main-frame load ended as. A sign-in page is a wait for the owner, never finished work. */
        fun landed(url: String, error: String?, httpStatus: Int, hasPasswordField: Boolean): TabStatus = when {
            httpStatus == 401 || hasPasswordField || looksLikeLogin(url) -> LOGIN
            error != null || httpStatus >= 400 -> FAILED
            else -> DONE
        }

        /** A sign-in address by host label or whole path segment. Errs toward keeping the tab. */
        fun looksLikeLogin(url: String): Boolean {
            val u = runCatching { java.net.URI(url) }.getOrNull() ?: return false
            val host = u.host?.lowercase() ?: return false
            return host.substringBefore('.') in loginHosts || u.path.orEmpty().lowercase().split('/').any { it in loginSegments }
        }
    }
}

internal data class ExtraTab(val id: Int, val label: String, val status: TabStatus = TabStatus.LOADING, val held: Boolean = false) {
    val shown: TabStatus get() = if (held) TabStatus.HELD else status
}

/** Which tabs are closed by age. */
internal object TabAging {
    /** Longer than an agent's usual wait (a build, a CI run), short enough not to keep dead WebViews in memory all day. */
    const val MAX_IDLE_MS = 30 * 60_000L
    data class Tab(val id: Int, val status: TabStatus, val idleMs: Long, val held: Boolean, val visible: Boolean,
                   val busy: Boolean, val url: String, val seen: Boolean)
    fun expired(t: Tab): Boolean = t.id != 1 && !t.seen && !t.held && !t.visible && !t.busy && t.idleMs >= MAX_IDLE_MS &&
        (t.status == TabStatus.DONE || t.status == TabStatus.FAILED) && !TabStatus.looksLikeLogin(t.url)
}

/** What the page says before its tab is closed by age. */
internal object TabProbe {
    enum class Verdict { CLOSE, KEEP, LOGIN }
    /**
     * "login" for a password field; "keep" for anything that could be someone's work or use, or that cannot be looked into
     * (a frame, a shadow tree); "none" only when there is nothing of that.
     */
    const val SCRIPT = """(()=>{try{
if(document.querySelector('input[type=password]'))return 'login';
if(document.designMode==='on'||document.querySelector('iframe,frame,object,embed'))return 'keep';
if(Array.from(document.querySelectorAll('*')).some(e=>e.shadowRoot))return 'keep';
for(const e of document.querySelectorAll('input,textarea,select')){
if(['hidden','submit','button','reset','image'].includes(e.type))continue;
if(e.tagName==='SELECT'){const o=Array.from(e.options);
if(o.some(x=>x.defaultSelected)||e.multiple){if(o.some(x=>x.selected!==x.defaultSelected))return 'keep';}else if(e.selectedIndex>0)return 'keep';}
else if(e.type==='checkbox'||e.type==='radio'){if(e.checked!==e.defaultChecked)return 'keep';}
else if(e.type==='file'){if(e.files&&e.files.length)return 'keep';}
else if(e.value!==e.defaultValue)return 'keep';}
for(const e of document.querySelectorAll('[contenteditable]:not([contenteditable="false"])'))if(e.textContent.trim())return 'keep';
for(const m of document.querySelectorAll('audio,video'))if(!m.paused&&!m.ended)return 'keep';
return 'none';}catch(e){return 'keep';}})()"""

    /** [answer] is what evaluateJavascript hands back: JSON text. Anything but a clear "none" keeps the tab. */
    fun verdict(answer: String?): Verdict = when (answer) {
        "\"none\"" -> Verdict.CLOSE
        "\"login\"" -> Verdict.LOGIN
        else -> Verdict.KEEP
    }
}

/** The tab row's order: the owner's tabs (guide, SDK, tabs he holds), then the AI's tabs behind their own header. */
internal object TabStrip {
    sealed class Entry {
        object Guide : Entry()
        object Sdk : Entry()
        object AiHeader : Entry()
        data class Page(val tab: ExtraTab) : Entry()
    }
    fun entries(tabs: List<ExtraTab>): List<Entry> {
        val (owners, ai) = tabs.partition { it.held }
        return listOf(Entry.Guide, Entry.Sdk) + owners.map { Entry.Page(it) } +
            if (ai.isEmpty()) emptyList() else listOf(Entry.AiHeader) + ai.map { Entry.Page(it) }
    }

    /** Stable identity of a row entry for Compose keys: the same tab keeps its key when it moves between groups. */
    fun key(entry: Entry): String = when (entry) {
        Entry.Guide -> "guide"
        Entry.Sdk -> "sdk"
        Entry.AiHeader -> "ai"
        is Entry.Page -> "page-${entry.tab.id}"
    }

    /**
     * The entry shown as selected: the guide (0), the page of the selected tab id, or the SDK tab (-1, and the
     * fallback for a tab that is gone). Selection is looked up by tab id, never by row slot, so a tab that moves
     * between the owner's and the AI's groups keeps its selection and a row that lost a slot cannot point past its end.
     */
    fun selectedEntry(entries: List<Entry>, selected: Int): Entry =
        if (selected == 0) Entry.Guide
        else entries.firstOrNull { it is Entry.Page && it.tab.id == selected } ?: Entry.Sdk

    /** Row position of [selected] (0 = guide, -1 = SDK, else a tab id); a tab that is gone falls back to the SDK tab. */
    fun position(entries: List<Entry>, selected: Int): Int {
        val entry = selectedEntry(entries, selected)
        return entries.indexOfFirst { it == entry }.coerceAtLeast(0)
    }
}
