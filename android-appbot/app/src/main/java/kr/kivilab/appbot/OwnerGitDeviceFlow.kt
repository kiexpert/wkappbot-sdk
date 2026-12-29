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
     * JavaScript that types [code] into GitHub's device page and reads it back. The page has one box per character,
     * `user-code-0` to `user-code-8` with a read-only dash at 4; a single field is the fallback. It answers `filled`
     * only when the boxes hold the whole code, `already` when the owner typed something else (left as it is),
     * `partial` when the page did not keep a character, `no-field` when there is nothing to fill yet. It never
     * clicks, sends or presses anything: Continue and Authorize are the owner's.
     */
    fun fillCodeScript(code: String?): String {
        val value = clipboardCode(code) ?: return "(function(){return 'no-code'})()"
        val quoted = "\"$value\"" // [CODE] leaves only A-Z, 0-9 and '-', so quotes cannot appear.
        return """(function(){
var set=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set;
function usable(e){return !!e&&e.tagName==='INPUT'&&!e.disabled&&!e.readOnly}
function put(e,v){e.focus();set.call(e,v);e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}))}
var chars=$quoted.replace('-',''),boxes=[0,1,2,3,5,6,7,8].map(function(i){return document.getElementById('user-code-'+i)});
if(boxes.every(usable)){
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
}
