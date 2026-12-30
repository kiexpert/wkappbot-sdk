package kr.kivilab.appbot

import android.app.Activity
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import android.webkit.WebView
import java.util.concurrent.Executors

/**
 * The cross-process part of the text-message code step. The code is caught in the main process (CodeRouter, fed by the
 * notification listener), while GitHub's page runs in :owner_signin. This service is not exported: only this app can
 * bind it. A page asks with the run token the enrollment screen gave it; the service answers one code to that run and
 * forgets it. Only the page's own messenger receives it; no MCP tool calls into this file.
 */
class OwnerSignInCodeService : Service() {
    private val worker = Executors.newCachedThreadPool()
    private val messenger by lazy { Messenger(Handler(Looper.getMainLooper()) { m -> serve(m); true }) }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private var waiting: SignInCodeFlows? = null

    @Synchronized private fun waiting(): SignInCodeFlows =
        waiting ?: SignInCodeFlows(CodeRouting.flows(applicationContext)).also { waiting = it }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun serve(msg: Message) {
        val run = msg.data.getString(KEY_RUN)
        when (msg.what) {
            OwnerSignInCode.WHAT_DROP -> { run?.let { waiting().drop(it) }; return }
            OwnerSignInCode.WHAT_TRACE -> {
                val line = msg.data.getString(KEY_LINE)
                if (run != null && line != null) OwnerSignInTrace.add(run, line)
                return
            }
        }
        val reply = msg.replyTo ?: return
        if (msg.what != OwnerSignInCode.WHAT_START) return
        val app = applicationContext
        if (!OwnerSignInCodeRuns.begin(run)) return answer(reply, OwnerSignInCode.WHAT_REFUSED)
        if (!CodeRouting.listenerEnabled(app)) {
            OwnerSignInCodeRuns.finish(run!!, deliveredCode = false)
            return answer(reply, OwnerSignInCode.WHAT_NO_ACCESS)
        }
        val flow = waiting().open(run!!)
        if (flow == null) {
            OwnerSignInCodeRuns.finish(run!!, deliveredCode = false)
            return answer(reply, OwnerSignInCode.WHAT_BUSY)
        }
        // The page's process dying drops the flow at once.
        runCatching { reply.binder.linkToDeath({ waiting().drop(run) }, 0) }
        answer(reply, OwnerSignInCode.WHAT_STARTED)
        worker.execute {
            // The wait runs off the main thread. Only this run's messenger gets the code.
            val code = CodeRouting.flows(app).await(flow, OwnerSignInCode.WAIT_MS)
            OwnerSignInCodeRuns.finish(run!!, deliveredCode = code != null)
            val out = Message.obtain(null, if (code != null) OwnerSignInCode.WHAT_CODE else OwnerSignInCode.WHAT_TIMEOUT)
            if (code != null) out.data = Bundle().apply { putString(KEY_CODE, code) }
            runCatching { reply.send(out) }
            Log.i(TAG, "sign-in code ${PendingCodeFlows.redacted(code)} for one sign-in run")
        }
    }

    private fun answer(to: Messenger, what: Int) { runCatching { to.send(Message.obtain(null, what)) } }

    companion object {
        const val KEY_RUN = "run"
        const val KEY_CODE = "code"
        const val KEY_LINE = "line"
        private const val TAG = "AppBotCode"
    }
}

/**
 * The page's side, in :owner_signin. Called on each page the sign-in WebView arrives at. On a text-message code page it
 * asks the main process for the run's flow once, presses the send button once if GitHub shows one, types the code it is
 * answered and presses verify once. A code never leaves this function's closure and is never logged.
 */
internal object OwnerSignInCodeBridge {
    const val EXTRA_RUN = "sign_in_run"
    private const val TAG = "AppBotCode"
    private const val FILL_ATTEMPTS = 10
    private const val FILL_WAIT_MS = 400L

    private class Client(val run: String, val ctx: Context) {
        var view: WebView? = null
        var web = ""
        var connection: ServiceConnection? = null
        var service: Messenger? = null
        var started = false
        var sentFor: String? = null
        var verifiedFor: String? = null
    }

    private var client: Client? = null

    /** The one call from the page activity: a page arrived at [url] on [web]. */
    fun pageArrived(activity: Activity, view: WebView, url: String, web: String) {
        val run = activity.intent.getStringExtra(EXTRA_RUN) ?: return
        val c = client?.takeIf { it.run == run } ?: Client(run, activity.applicationContext).also { client = it }
        c.view = view
        c.web = web
        val path = OwnerGitDeviceFlow.pathOn(url, web) ?: return
        if (!OwnerSignInCode.isCodePath(path)) return
        view.evaluateJavascript(OwnerSignInCode.probeScript()) { raw ->
            val kind = OwnerSignInCode.kindOf(path, raw.orEmpty().trim('"'))
            if (kind != OwnerSignInCode.Kind.TEXT_MESSAGE_CODE) return@evaluateJavascript
            if (!c.started && c.connection == null) connect(c) else if (c.started) pressSend(c, url, raw.orEmpty().trim('"'))
        }
    }

    /** The page process is closing: the connection to the main process is released. */
    fun pageClosed() {
        client?.let {
            val drop = Message.obtain(null, OwnerSignInCode.WHAT_DROP)
            drop.data = Bundle().apply { putString(OwnerSignInCodeService.KEY_RUN, it.run) }
            runCatching { it.service?.send(drop) }
            unbind(it)
        }
        client = null
    }

    private fun connect(c: Client) {
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                val to = Messenger(binder)
                c.service = to
                val reply = Messenger(Handler(Looper.getMainLooper()) { m -> onReply(c, m); true })
                runCatching {
                    to.send(Message.obtain(null, OwnerSignInCode.WHAT_START).apply {
                        data = Bundle().apply { putString(OwnerSignInCodeService.KEY_RUN, c.run) }
                        replyTo = reply
                    })
                }
            }
            override fun onServiceDisconnected(name: ComponentName) { c.connection = null }
        }
        c.connection = conn
        c.ctx.bindService(Intent(c.ctx, OwnerSignInCodeService::class.java), conn, Context.BIND_AUTO_CREATE)
    }

    private fun onReply(c: Client, msg: Message) {
        when (msg.what) {
            OwnerSignInCode.WHAT_STARTED -> {
                c.started = true
                c.view?.evaluateJavascript(OwnerSignInCode.probeScript()) { raw -> pressSend(c, c.view?.url.orEmpty(), raw.orEmpty().trim('"')) }
            }
            OwnerSignInCode.WHAT_NO_ACCESS -> {
                unbind(c)
                c.view?.evaluateJavascript(OwnerSignInCode.noticeScript(OwnerSignInCode.NOTICE_NO_ACCESS), null)
            }
            OwnerSignInCode.WHAT_CODE -> {
                // The code lives only in this closure: typed, then dropped.
                val code = msg.data.getString(OwnerSignInCodeService.KEY_CODE)
                msg.data.clear()
                unbind(c)
                if (code != null) fill(c, code, 0)
                Log.i(TAG, "sign-in code ${PendingCodeFlows.redacted(code)} reached the page")
            }
            OwnerSignInCode.WHAT_REFUSED, OwnerSignInCode.WHAT_BUSY, OwnerSignInCode.WHAT_TIMEOUT -> {
                c.started = false // no flow waits any more: a page opened again asks anew
                c.sentFor = null
                unbind(c)
            }
        }
    }

    private fun pressSend(c: Client, url: String, probe: String) {
        val view = c.view ?: return
        if (probe != "send" || c.sentFor == url) return
        c.sentFor = url
        view.evaluateJavascript(OwnerSignInCode.sendScript(), null)
    }

    private fun fill(c: Client, code: String, attempt: Int) {
        val view = c.view ?: return
        view.evaluateJavascript(OwnerSignInCode.fillCodeScript(code)) { raw ->
            when (raw.orEmpty().trim('"')) {
                "filled" -> pressVerify(c, view.url.orEmpty())
                "no-field", "partial" -> if (attempt < FILL_ATTEMPTS) view.postDelayed({ fill(c, code, attempt + 1) }, FILL_WAIT_MS)
                else -> Unit // "already": the owner typed something else; it stays as it is
            }
        }
    }

    private fun pressVerify(c: Client, url: String) {
        if (c.verifiedFor == url) return
        c.verifiedFor = url
        c.view?.evaluateJavascript(OwnerSignInCode.verifyScript(), null)
    }

    private fun unbind(c: Client) {
        c.connection?.let { runCatching { c.ctx.unbindService(it) } }
        c.connection = null
    }
}
