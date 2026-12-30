package kr.kivilab.appbot

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.Message
import android.os.Messenger

/** The sign-in page's side of [OwnerSignInTrace]: hands each line to the main process. */
internal class OwnerSignInTraceSender(private val ctx: Context, private val run: String?) : ServiceConnection {
    private var to: Messenger? = null
    private val waiting = ArrayList<String>()
    private var bound = false

    fun note(line: String) {
        if (run == null) return
        if (!bound) bound = runCatching {
            ctx.bindService(Intent(ctx, OwnerSignInCodeService::class.java), this, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (to == null) waiting.add(line) else send(line)
    }

    private fun send(line: String) {
        val message = Message.obtain(null, OwnerSignInCode.WHAT_TRACE)
        message.data = Bundle().apply {
            putString(OwnerSignInCodeService.KEY_RUN, run)
            putString(OwnerSignInCodeService.KEY_LINE, line)
        }
        runCatching { to?.send(message) }
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        to = Messenger(binder)
        waiting.forEach(::send)
        waiting.clear()
    }

    override fun onServiceDisconnected(name: ComponentName) { to = null }

    fun close() {
        if (bound) runCatching { ctx.unbindService(this) }
        bound = false
    }
}
