package kr.kivilab.appbot

import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** The single consent card: name, where it connects from, what it gets, one Allow confirmed by the screen lock. Not exported. */
class OAuthConsentActivity : Activity() {
    private var cardId = ""
    private lateinit var refusal: TextView
    private lateinit var asking: String
    private lateinit var prompt: LockPrompt

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true); setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        prompt = LockPrompt(savedInstanceState?.getString(ASKED))
        val pend = ChatGptOAuth.approval.pending()?.takeIf { it.id == prompt.shown(it.id) } ?: run { finish(); return }
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 96, 48, 48) }
        fun label(t: String, size: Float = 16f) = TextView(this).apply { text = t; textSize = size; page.addView(this) }
        label("${pend.clientName} wants to connect", 22f)
        label("From ${pend.redirectHost}")
        label("It will be able to read the screen, tap, type and send you messages through AppBot. Only allow your own request.")
        cardId = pend.id
        asking = pend.clientName
        refusal = label("")
        Button(this).apply { text = "Allow"; filterTouchesWhenObscured = true; setOnClickListener { confirm() }; page.addView(this) }
        Button(this).apply { text = "Deny"; setOnClickListener { decide(pend.id, false) }; page.addView(this) }
        setContentView(page)
        // the notification's Allow opens this card and goes straight to the screen lock
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_CONFIRM, false)) confirm()
        // the card closes itself when its request is decided elsewhere (notification button, pairing code) or expires
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        h.post(object : Runnable { override fun run() {
            if (isFinishing) return
            if (ChatGptOAuth.approval.pending()?.id != pend.id) finish() else h.postDelayed(this, 500)
        } })
    }

    override fun onNewIntent(next: Intent) {
        super.onNewIntent(next)
        if (prompt.askedFor != null) return // the open prompt keeps its card
        setIntent(next)
        if (next.getBooleanExtra(EXTRA_CONFIRM, false) && cardId == ChatGptOAuth.approval.pending()?.id) confirm()
        else recreate()
    }

    @Suppress("DEPRECATION") // the platform prompt for PIN, pattern, password or fingerprint on every API level we support
    private fun confirm() {
        val keyguard = getSystemService(KeyguardManager::class.java)
        val ask = if (keyguard.isDeviceSecure) keyguard.createConfirmDeviceCredentialIntent("Allow this connection", "$asking asks to connect") else null
        if (ask == null) refusal.text = "This phone has no screen lock, so nothing can be allowed. Set one in Settings, then tap Allow again."
        else if (prompt.ask(cardId)) startActivityForResult(ask, CONFIRM)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(ASKED, prompt.askedFor)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != CONFIRM) return
        decide(prompt.closed(resultCode == RESULT_OK) ?: return, true)
    }

    private fun decide(id: String, allow: Boolean) {
        // allow reaches here only from the screen lock's own result
        ChatGptOAuth.approval.decide(id, allow, unlocked = allow)
        ConsentLauncher.clear(this)
        finish()
    }

    companion object { const val EXTRA_CONFIRM = "confirm"; private const val CONFIRM = 1; private const val ASKED = "asked" }
}

/** Puts the consent card in front of the owner: a full-screen-intent notification, plus a direct start when allowed. */
object ConsentLauncher {
    const val NOTIFICATION_ID = 7710
    private const val CHANNEL = "appbot_consent"

    /** Drops the consent notification AND its channel, so no stale group summary of it stays in the shade. */
    fun clear(ctx: Context) {
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIFICATION_ID)
            nm.deleteNotificationChannel(CHANNEL)
        }
    }

    private fun action(ctx: Context, title: String, pi: PendingIntent) =
        Notification.Action.Builder(Icon.createWithResource(ctx, android.R.drawable.ic_menu_send), title, pi).build()

    fun show(ctx: Context, id: String) {
        val intent = Intent(ctx, OAuthConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "AppBot connection requests", NotificationManager.IMPORTANCE_HIGH))
            val pi = PendingIntent.getActivity(ctx, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            // Allow opens the card at the screen lock; Deny answers from the shade
            val allow = PendingIntent.getActivity(ctx, 1, Intent(intent).putExtra(OAuthConsentActivity.EXTRA_CONFIRM, true),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val deny = PendingIntent.getBroadcast(ctx, 2, Intent(ConsentReceiver.ACTION).setPackage(ctx.packageName).putExtra("id", id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(NOTIFICATION_ID, Notification.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("An AI wants to connect").setContentText("Tap to allow or deny")
                .setCategory(Notification.CATEGORY_CALL).setFullScreenIntent(pi, true).setContentIntent(pi).setAutoCancel(true)
                .addAction(action(ctx, "Allow", allow)).addAction(action(ctx, "Deny", deny)).build())
        }
        runCatching { ctx.startActivity(intent) } // allowed while AppBot is visible or has a full-screen grant; otherwise the notification carries it
    }
}

/** Answer of the notification's Deny button. Not exported; it can only refuse. */
class ConsentReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != ACTION) return
        ChatGptOAuth.approval.decide(intent.getStringExtra("id").orEmpty(), allow = false, unlocked = false)
        ConsentLauncher.clear(ctx)
    }
    companion object { const val ACTION = "kr.kivilab.appbot.CONSENT" }
}
