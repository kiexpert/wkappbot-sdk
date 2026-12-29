package kr.kivilab.appbot

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle

/** The connection code on the clipboard: only by the owner's Copy tap, marked sensitive, cleared when used or expired. */
object PairingClip {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var held: Context? = null
    private val expire = Runnable { held?.let(::clear) }

    fun copy(ctx: Context, code: String, seconds: Long) {
        val clip = ClipData.newPlainText("appbot-pairing-code", code)
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        held = ctx.applicationContext
        main.removeCallbacks(expire)
        main.postDelayed(expire, seconds.coerceAtLeast(1) * 1000)
    }

    /** Clears only after a copy of ours. In the background Android hides the clip, so it is then cleared unread. */
    fun clear(ctx: Context) {
        if (held == null) return
        held = null
        main.removeCallbacks(expire)
        runCatching {
            val cm = ctx.getSystemService(ClipboardManager::class.java)
            val label = cm.primaryClipDescription?.label
            if (label != null && label != "appbot-pairing-code") return
            if (android.os.Build.VERSION.SDK_INT >= 28) cm.clearPrimaryClip() else cm.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }
}
