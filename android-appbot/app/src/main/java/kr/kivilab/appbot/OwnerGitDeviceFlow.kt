package kr.kivilab.appbot

import java.net.URI
import java.util.Locale

/** Pure rules for the owner GitHub device sign-in: page matching, code fill script and code masking. */
internal object OwnerGitDeviceFlow {
    enum class Page { DEVICE_CODE, APPROVED, OTHER }

    /** What a page the in-app browser loaded is: the code entry, the approved confirmation, or anything else. */
    fun page(url: String?, web: String = GitHubEndpoints.DEFAULT.web): Page {
        val path = pathOn(url, web) ?: return Page.OTHER
        return when (path.trimEnd('/')) {
            "/login/device" -> Page.DEVICE_CODE
            "/login/device/success" -> Page.APPROVED
            else -> Page.OTHER
        }
    }

    /** The path of [url] when it is on [web]'s origin (GitHub, or a debug build's loopback stand-in), else null. */
    fun pathOn(url: String?, web: String): String? = runCatching {
        val u = URI(url.orEmpty())
        val base = URI(web)
        if (u.scheme.equals(base.scheme, true) && u.host.equals(base.host, true) && u.port == base.port &&
            u.rawUserInfo == null) u.path ?: "" else null
    }.getOrNull()

    /** GitHub device codes are XXXX-XXXX (uppercase letters and digits). */
    private val CODE = Regex("[A-Z0-9]{4}-[A-Z0-9]{4}")

    /** The code as it may go on the clipboard (normalised); null when it is not a GitHub device code. */
    fun clipboardCode(value: String?): String? =
        value?.trim()?.uppercase(Locale.ROOT)?.takeIf { CODE.matches(it) }

    /** The only form a code may take in a log line, message or badge: the ends show, the middle stays hidden. */
    fun masked(value: String?): String =
        clipboardCode(value)?.let { "${it.take(2)}••-••${it.takeLast(2)}" } ?: "••••-••••"

    /** [text] with every occurrence of [code] replaced by its masked form. */
    fun redact(text: String, code: String?): String {
        val c = clipboardCode(code) ?: return text
        return text.replace(c, masked(c))
    }

    /**
     * `codeBoxes(ok)`: the eight character boxes of the code page, or null. Nine-box page (`user-code-0..3,5..8`, a dash
     * at 4) or eight-box page (`0..7`), each box found by id and then by `name`; last, exactly eight `input[data-next]`
     * in page order. The fill and the Continue check both use it, so what one fills the other can read.
     * The extra lookups come from pull request #1644.
     */
    private val BOXES = """function codeBoxes(ok){
function box(i){return document.getElementById('user-code-'+i)||document.querySelector('input[name="user-code-'+i+'"]')}
var nine=[0,1,2,3,5,6,7,8].map(box);if(nine.every(ok))return nine;
var eight=[0,1,2,3,4,5,6,7].map(box);if(eight.every(ok))return eight;
var next=[].slice.call(document.querySelectorAll('input[data-next]')).filter(ok);
return next.length===8?next:null}"""

    /**
     * JavaScript that types [code] into GitHub's device page and reads it back. The page has one box per character, found
     * by [boxesScript]; a single field is the fallback. It answers `filled`
     * only when the boxes hold the whole code, `already` when the owner typed something else (left as it is),
     * `partial` when the page did not keep a character, `no-field` when there is nothing to fill yet. It never
     * clicks, sends or presses anything: the presses are [pressScript]'s, and only after this run's own fill.
     */
    fun fillCodeScript(code: String?): String {
        val value = clipboardCode(code) ?: return "(function(){return 'no-code'})()"
        val quoted = "\"$value\"" // [CODE] leaves only A-Z, 0-9 and '-', so quotes cannot appear.
        return """(function(){
var set=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set;
function usable(e){return !!e&&e.tagName==='INPUT'&&!e.disabled&&!e.readOnly}
function put(e,v){e.focus();set.call(e,v);e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}))}
var chars=$quoted.replace('-','');
$BOXES
var boxes=codeBoxes(usable);
if(boxes){
var i;for(i=0;i<8;i++){if(boxes[i].value&&boxes[i].value.toUpperCase()!==chars[i])return 'already'}
for(i=0;i<8;i++){if(!boxes[i].value)put(boxes[i],chars[i])}
for(i=0;i<8;i++){if(boxes[i].value.toUpperCase()!==chars[i])return 'partial'}
return 'filled'}
var e=document.getElementById('user-code')||document.querySelector('input[name="user_code"]')||document.querySelector('input[autocomplete="one-time-code"]');
if(!usable(e)||e.maxLength===1)return 'no-field';
if(e.value){e.focus();return e.value.toUpperCase()===$quoted?'filled':'already'}
put(e,$quoted);
return e.value.toUpperCase()===$quoted?'filled':'partial'})()"""
    }

    /** The owner sign-in pages after the code. Same origin rule as [page]; the authorize page must name this app's client. */
    enum class SignInPage { LOGIN, TWO_FACTOR, AUTHORIZE, OTHER }

    /** The web-flow authorize page. The device flow confirms on a page under [DEVICE_PATH] (from memory, not yet seen). */
    const val AUTHORIZE_PATH = "/login/oauth/authorize"
    private const val DEVICE_PATH = "/login/device"

    fun signInPage(url: String?, clientId: String, web: String = GitHubEndpoints.DEFAULT.web): SignInPage {
        val path = (pathOn(url, web) ?: return SignInPage.OTHER).trimEnd('/')
        return when {
            path == "/login" -> SignInPage.LOGIN
            path.isUnder("/sessions/two-factor") || path.isUnder("/sessions/verified-device") -> SignInPage.TWO_FACTOR
            path == AUTHORIZE_PATH && namesClient(url, clientId) -> SignInPage.AUTHORIZE
            // The device flow's own confirmation; it carries no client id, so only a run's own filled code reaches its press.
            path.startsWith("$DEVICE_PATH/") && path != "$DEVICE_PATH/success" -> SignInPage.AUTHORIZE
            else -> SignInPage.OTHER
        }
    }

    private fun String.isUnder(base: String) = this == base || startsWith("$base/")

    private fun namesClient(url: String?, clientId: String): Boolean = clientId.isNotEmpty() &&
        runCatching { URI(url.orEmpty()).rawQuery.orEmpty().split('&').contains("client_id=$clientId") }.getOrDefault(false)

    /** The presses this app makes on the owner's pages. Each is answered with one word by [pressScript]. */
    enum class Press { CONTINUE, SIGN_IN, AUTHORIZE }

    /**
     * The press a run makes on a page, or null to leave the page to the owner. A press is made at most once per run.
     * Continue and Authorize need this run to have filled its own code; Sign in needs only the login page.
     * Two-factor pages and every other page are never pressed.
     */
    fun decide(page: Page, signIn: SignInPage, filledOwnCode: Boolean, done: Set<Press>): Press? {
        val press = when {
            page == Page.DEVICE_CODE -> Press.CONTINUE.takeIf { filledOwnCode }
            signIn == SignInPage.LOGIN -> Press.SIGN_IN
            signIn == SignInPage.AUTHORIZE -> Press.AUTHORIZE.takeIf { filledOwnCode }
            else -> null
        }
        return press?.takeUnless { it in done }
    }

    /** The one word a script answered, from the JSON string a WebView hands back. */
    fun answer(raw: String?): String = raw.orEmpty().trim('"')

    /**
     * JavaScript for one press. It answers `pressed` or `not-ready` (a box or field is still empty, the boxes do not hold this
     * run's code, or the button is not there or still disabled). A field is read only for emptiness, and no value or length
     * is ever returned or logged. Authorize matches a label that begins with that word; the others match exactly.
     */
    fun pressScript(press: Press, code: String? = null): String {
        val quoted = clipboardCode(code)?.let { "\"$it\"" }
        if (press == Press.CONTINUE && quoted == null) return "(function(){return 'no-code'})()"
        val finder = "function press(word,begins){var els=[].slice.call(document.querySelectorAll('button,input[type=submit]'));" +
            "for(var i=0;i<els.length;i++){var t=(els[i].textContent||'').trim()||(els[i].value||'').trim();" +
            "if((begins?t.indexOf(word)===0:t===word)&&!els[i].disabled){els[i].click();return 'pressed'}}return 'not-ready'}\n"
        val body = when (press) {
            Press.CONTINUE -> "if(!held())return 'not-ready';return press('Continue');"
            Press.SIGN_IN -> "var l=document.getElementById('login_field')||document.querySelector('input[name=\"login\"]');" +
                "var p=document.getElementById('password')||document.querySelector('input[name=\"password\"]');" +
                "if(!l||!p||l.tagName!=='INPUT'||p.tagName!=='INPUT')return 'not-ready';" +
                "if(!l.value||!p.value)return 'not-ready';return press('Sign in');"
            Press.AUTHORIZE -> "return press('Authorize',true);"
        }
        return "(function(){$finder${heldScript(quoted)}$body})()"
    }

    /** Whether the boxes (or the single fallback field) hold exactly [quoted]; the same boxes [fillCodeScript] types into. */
    private fun heldScript(quoted: String?): String = if (quoted == null) "" else """$BOXES
function held(){var chars=$quoted.replace('-','');
var boxes=codeBoxes(function(e){return !!e&&e.tagName==='INPUT'});
if(boxes){for(var i=0;i<8;i++){if(boxes[i].value.toUpperCase()!==chars[i])return false}return true}
var e=document.getElementById('user-code')||document.querySelector('input[name="user_code"]')||document.querySelector('input[autocomplete="one-time-code"]');
return !!e&&e.tagName==='INPUT'&&e.value.toUpperCase()===$quoted}
"""

    /** Puts the cursor in the sign-in name box so the phone's saved-password suggestion can be offered. It types nothing. */
    fun focusLoginScript(): String = "(function(){var e=document.getElementById('login_field')||document.querySelector('input[name=\"login\"]');" +
        "if(!e||e.tagName!=='INPUT'||e.disabled||e.readOnly)return 'no-field';e.focus();return 'focused'})()"
}
