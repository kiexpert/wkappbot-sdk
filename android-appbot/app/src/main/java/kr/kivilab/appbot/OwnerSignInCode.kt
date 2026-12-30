package kr.kivilab.appbot

import java.util.UUID

/**
 * Pure rules for the one-time code step of GitHub's sign-in page, on github.com only: which kind of page is open,
 * the scripts that look at it, type a text-message code and press its buttons, and the one line that asks for the
 * setting. No Android type. A code only ever enters a script string; no script returns it.
 */
internal object OwnerSignInCode {
    enum class Kind { TEXT_MESSAGE_CODE, AUTHENTICATOR_APP_CODE, GITHUB_MOBILE_APPROVAL, PASSKEY, UNKNOWN }

    // Message ids of the bridge between the sign-in page process and the main process.
    const val WHAT_START = 1
    const val WHAT_STARTED = 2
    const val WHAT_NO_ACCESS = 3
    const val WHAT_BUSY = 4
    const val WHAT_REFUSED = 5
    const val WHAT_CODE = 6
    const val WHAT_TIMEOUT = 7
    const val WHAT_DROP = 8 // the page stopped waiting: its flow is dropped
    const val WHAT_TRACE = 9 // one line of OwnerSignInTrace

    /** How long one sign-in run waits for its code: the same window as the code router. */
    const val WAIT_MS = PendingCodeFlows.WINDOW_MS

    const val NEW_DEVICE_PATH = "/sessions/verified-device" // GUESS: from memory, not in the public docs

    /** The pages this code step looks at at all. */
    fun isCodePath(path: String): Boolean = path.startsWith("/sessions/two-factor") || path.trimEnd('/') == NEW_DEVICE_PATH

    /**
     * The kind of the page. [path] is its path on github.com (null when off the origin); [probe] is the answer of
     * [probeScript]. Path rules come first; the field rule only applies under /sessions/two-factor.
     */
    fun kindOf(path: String?, probe: String): Kind {
        val p = path?.trimEnd('/') ?: return Kind.UNKNOWN
        return when {
            p == "/sessions/two-factor/sms" -> Kind.TEXT_MESSAGE_CODE // GUESS: path not in the public docs
            p == NEW_DEVICE_PATH -> Kind.TEXT_MESSAGE_CODE // the mailed code of a new device; its notification reaches CodeRouter
            p == "/sessions/two-factor/app" -> Kind.AUTHENTICATOR_APP_CODE // the path this repo's own test names
            p == "/sessions/two-factor/mobile" -> Kind.GITHUB_MOBILE_APPROVAL // GUESS: path not in the public docs
            p == "/sessions/two-factor/webauthn" -> Kind.PASSKEY // GUESS: path not in the public docs
            !p.startsWith("/sessions/two-factor") -> Kind.UNKNOWN
            probe == "otp-sms" -> Kind.TEXT_MESSAGE_CODE // GUESS: a one-time field whose page text names a text message
            probe == "otp" -> Kind.AUTHENTICATOR_APP_CODE // GUESS: a one-time field with no text-message wording
            else -> Kind.UNKNOWN
        }
    }

    /**
     * Looks at the page and never changes it. Answers `otp-sms` or `otp` when a one-time field is shown (with the
     * text-message wording or without it), `send` when only a send-code button is shown, `none` otherwise.
     */
    fun probeScript(): String = """(function(){
var t=((document.body&&document.body.innerText)||'').toLowerCase();
var e=document.querySelector('input[name="otp"],input[autocomplete="one-time-code"]');
if(e&&!e.disabled&&!e.readOnly)return (t.indexOf('text message')>=0||t.indexOf('sms')>=0)?'otp-sms':'otp';
var s=[].slice.call(document.querySelectorAll('button,input[type=submit]')).some(function(x){return /^\s*(send|resend)/i.test(x.textContent||x.value||'')});
return s?'send':'none'})()"""

    /** Presses the send-code button once; the caller presses it once per page only. Answers `sent` or `none`. */
    fun sendScript(): String = """(function(){
var b=[].slice.call(document.querySelectorAll('button,input[type=submit]')).filter(function(x){return !x.disabled&&/^\s*(send|resend)/i.test(x.textContent||x.value||'')})[0];
if(!b)return 'none';b.click();return 'sent'})()"""

    /** Presses the verify button once; the caller presses it once per page only. Answers `pressed` or `none`. */
    fun verifyScript(): String = """(function(){
var b=[].slice.call(document.querySelectorAll('button,input[type=submit]')).filter(function(x){return !x.disabled&&/^\s*(verify|continue|확인|인증)/i.test(x.textContent||x.value||'')})[0];
if(!b)return 'none';b.click();return 'pressed'})()"""

    /**
     * Types a text-message code into the one-time field and reads it back. Answers `filled` only when the field holds
     * the whole code, `already` when the owner typed something else (left as it is), `partial` when the page did not
     * keep it, `no-field` when there is no field yet. A code that is not 4 to 8 digits is refused before any script runs.
     */
    fun fillCodeScript(code: String?): String {
        val value = code?.takeIf { DIGITS.matches(it) } ?: return "(function(){return 'no-code'})()"
        val quoted = "\"$value\"" // digits only, so quotes cannot appear.
        return """(function(){
var set=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set;
var e=document.querySelector('input[name="otp"]')||document.querySelector('input[autocomplete="one-time-code"]');
if(!e||e.tagName!=='INPUT'||e.disabled||e.readOnly)return 'no-field';
if(e.value)return e.value===$quoted?'filled':'already';
e.focus();set.call(e,$quoted);e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));
return e.value===$quoted?'filled':'partial'})()"""
    }

    /** A fixed line at the foot of the page, with [message] as plain text. Carries no code. */
    fun noticeScript(message: String): String = """(function(){
var d=document.getElementById('appbot-notice')||document.createElement('div');d.id='appbot-notice';
d.style.cssText='position:fixed;left:0;right:0;bottom:0;z-index:2147483647;background:#fff3cd;color:#000;padding:12px;font:14px sans-serif';
d.textContent=${jsString(message)};document.body.appendChild(d);return 'shown'})()"""

    /** The one line that names the setting when notification access is off. */
    const val NOTICE_NO_ACCESS = "앱봇 설정 > 알림 > 알림 접근에서 앱봇을 켜면 문자로 온 코드를 자동으로 넣어 드려요."

    private val DIGITS = Regex("[0-9]{4,8}")

    private fun jsString(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

/**
 * The sign-in runs AppBot opened on this phone, in the main process. A run is issued when the enrollment screen opens
 * the page, lives for [OwnerSignInPage.MAX_OPEN_MS], has at most one code request in flight, and receives at most one
 * code ever. Nothing here holds a code.
 */
internal class SignInCodeRuns(private val clock: () -> Long = System::currentTimeMillis,
                              private val newToken: () -> String = { UUID.randomUUID().toString() }) {
    private val expiry = HashMap<String, Long>()
    private val pending = HashSet<String>()
    private val delivered = HashSet<String>()

    @Synchronized fun issue(): String {
        val now = clock()
        expiry.entries.removeAll { now >= it.value }
        return newToken().also { expiry[it] = now + OwnerSignInPage.MAX_OPEN_MS }
    }

    /** true when [token] names a live run with no request in flight and no code delivered yet. */
    @Synchronized fun begin(token: String?): Boolean {
        if (token == null || token in pending || token in delivered) return false
        if (clock() >= (expiry[token] ?: return false)) return false
        return pending.add(token)
    }

    /** Ends the request of [token]; a delivered code keeps the run from asking again. */
    @Synchronized fun finish(token: String, deliveredCode: Boolean) {
        pending.remove(token)
        if (deliveredCode) delivered.add(token)
    }

    @Synchronized fun close(token: String) { expiry.remove(token) }
}

/** The sign-in page's one waiting flow in [flows]. Dropping it means no later code is taken by a page that left. */
internal class SignInCodeFlows(private val flows: PendingCodeFlows) {
    private val open = HashMap<String, PendingCodeFlows.Flow>()

    /** A new sign-in flow replaces the older one (see [PendingCodeFlows.register]). */
    @Synchronized fun open(run: String): PendingCodeFlows.Flow? =
        flows.register("owner-signin", "github", first = true)?.also { open[run] = it }

    @Synchronized fun drop(run: String) { open.remove(run)?.let(flows::cancel) }
}

/** The one run registry of the main process: the enrollment screen issues, the bridge service answers. */
internal object OwnerSignInCodeRuns {
    private val runs = SignInCodeRuns()
    fun issue(): String = runs.issue()
    fun begin(token: String?): Boolean = runs.begin(token)
    fun finish(token: String, deliveredCode: Boolean) = runs.finish(token, deliveredCode)
}
