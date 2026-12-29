package kr.kivilab.appbot

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.File

/**
 * CI only (debug source set): the owner GitHub sign-in against a loopback stand-in for GitHub.
 * `--es base http://127.0.0.1:PORT --es mode flow` raises the real prompt and opens the real enrollment screen.
 * `--es mode scripts` runs the fill script of build 1874 and today's on the stand-in's nine boxes and logs both.
 */
class DebugOwnerSignInFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val base = intent.getStringExtra("base").orEmpty()
        if (GitHubEndpoints.resolve(true, base) == GitHubEndpoints.DEFAULT) { finish(); return }
        File(filesDir, "github-base").writeText(base) // read by both processes through GitHubEndpoints
        if (intent.getStringExtra("mode") == "scripts") scripts(base) else flow()
    }

    private fun flow() {
        OwnerGitWorkspace.debugSignIn = GitHubOwnerAuth.Config("Iv1.proof", 11, 22, setOf(1))
        GitHubOwnerPrompt.requestOwner(this)
        GitHubOwnerPrompt.openOwnerScreen(this)
        finish()
    }

    private fun scripts(base: String) {
        val web = WebView(this)
        web.settings.javaScriptEnabled = true
        setContentView(web)
        val boxes = "[0,1,2,3,5,6,7,8].map(function(i){return document.getElementById('user-code-'+i).value||'_'}).join('')"
        fun run(name: String, script: String, then: () -> Unit) = web.evaluateJavascript(script) { answer ->
            web.evaluateJavascript(boxes) { Log.i(TAG, "$name answer=$answer boxes=$it"); then() }
        }
        web.webViewClient = object : WebViewClient() {
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                Log.i(TAG, "load error ${error.errorCode} ${error.description}")
            }

            override fun onPageFinished(view: WebView, url: String) {
                run("old", OLD_SCRIPT) { run("new", OwnerGitDeviceFlow.fillCodeScript(CODE)) { Log.i(TAG, "scripts done") } }
            }
        }
        web.loadUrl("$base/login/device?step=direct")
    }

    private companion object {
        const val TAG = "SigninProof"
        const val CODE = "ABCD-1234"

        /** The script build 1874 shipped, for the red half of the proof. */
        val OLD_SCRIPT = """(function(){
var e=document.getElementById('user-code')||document.querySelector('input[name="user_code"]')||document.querySelector('input[autocomplete="one-time-code"]');
if(!e||e.tagName!=='INPUT'||e.disabled||e.readOnly)return 'no-field';
if(e.value){e.focus();return 'already'}
e.focus();
var s=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set;
s.call(e,"$CODE");
e.dispatchEvent(new Event('input',{bubbles:true}));
e.dispatchEvent(new Event('change',{bubbles:true}));
return 'filled'})()"""
    }
}
