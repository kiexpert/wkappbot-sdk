package kr.kivilab.appbot

import java.net.URI
import java.util.Locale

/** Pure rules for the owner GitHub device sign-in in the in-app browser: page matching and the code fill script. */
internal object OwnerGitDeviceFlow {
    enum class Page { DEVICE_CODE, APPROVED, OTHER }

    private const val HOST = "github.com"

    /** What a page the in-app browser loaded is: the code entry, the approved confirmation, or anything else. */
    fun page(url: String?): Page {
        val u = runCatching { URI(url.orEmpty()) }.getOrNull() ?: return Page.OTHER
        if (!u.scheme.equals("https", true) || !u.host.equals(HOST, true) || u.rawUserInfo != null) return Page.OTHER
        return when ((u.path ?: "").trimEnd('/')) {
            "/login/device" -> Page.DEVICE_CODE
            "/login/device/success" -> Page.APPROVED
            else -> Page.OTHER
        }
    }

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
     * JavaScript that types [code] into the GitHub device page's code field and focuses it. It never clicks a
     * button, submits a form or presses a key: the owner does the Continue and Authorize steps himself. With no
     * field it is a no-op, and a value already in the field is left as it is.
     */
    fun fillCodeScript(code: String?): String {
        val value = clipboardCode(code) ?: return "(function(){return 'no-code'})()"
        val quoted = "\"$value\"" // [CODE] leaves only A-Z, 0-9 and '-', so quotes cannot appear.
        return """(function(){
var e=document.getElementById('user-code')||document.querySelector('input[name="user_code"]')||document.querySelector('input[autocomplete="one-time-code"]');
if(!e||e.tagName!=='INPUT'||e.disabled||e.readOnly)return 'no-field';
if(e.value){e.focus();return 'already'}
e.focus();
var s=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set;
s.call(e,$quoted);
e.dispatchEvent(new Event('input',{bubbles:true}));
e.dispatchEvent(new Event('change',{bubbles:true}));
return 'filled'})()"""
    }
}
