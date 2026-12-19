package kr.kivilab.appbot

import android.app.Activity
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

/** The single consent card: name, where it connects from, what it gets, one Allow. Not exported. */
class OAuthConsentActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true); setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val pend = ChatGptOAuth.approval.pending() ?: run { finish(); return }
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 96, 48, 48) }
        fun label(t: String, size: Float = 16f) = TextView(this).apply { text = t; textSize = size; page.addView(this) }
        label("${pend.clientName} wants to connect", 22f)
        label("From ${pend.redirectHost}")
        label("Tools can read the screen, tap, and type. Inbox access also lets this AI receive and acknowledge AppBot messages addressed to it. Neither choice enables waking another app.")
        Button(this).apply { text = "Allow tools only"; setOnClickListener { decide(pend.id, true, false) }; page.addView(this) }
        Button(this).apply { text = "Allow tools and inbox"; setOnClickListener { decide(pend.id, true, true) }; page.addView(this) }
        Button(this).apply { text = "Deny"; setOnClickListener { decide(pend.id, false, false) }; page.addView(this) }
        setContentView(page)
        // the card closes itself when its request is decided elsewhere (notification button, pairing code) or expires
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        h.post(object : Runnable { override fun run() {
            if (isFinishing) return
            if (ChatGptOAuth.approval.pending()?.id != pend.id) finish() else h.postDelayed(this, 500)
        } })
    }

    private fun decide(id: String, allow: Boolean, receiveInbox: Boolean) {
        ChatGptOAuth.approval.decide(id, allow, receiveInbox)
        ConsentLauncher.clear(this)
        finish()
    }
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

    /** The notification itself carries the answer: one tap on Allow, with no card to open first. */
    private fun action(ctx: Context, id: String, allow: Boolean, receiveInbox: Boolean, title: String): Notification.Action {
        val i = Intent(ConsentReceiver.ACTION).setPackage(ctx.packageName).putExtra("id", id)
            .putExtra("allow", allow).putExtra("receiveInbox", receiveInbox)
        val code = if (!allow) 3 else if (receiveInbox) 2 else 1
        val pi = PendingIntent.getBroadcast(ctx, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(Icon.createWithResource(ctx, android.R.drawable.ic_menu_send), title, pi).build()
    }

    fun show(ctx: Context, id: String) {
        val intent = Intent(ctx, OAuthConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "AppBot connection requests", NotificationManager.IMPORTANCE_HIGH))
            val pi = PendingIntent.getActivity(ctx, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(NOTIFICATION_ID, Notification.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("An AI wants to connect").setContentText("Tools only, or also receive addressed AppBot messages. No app wake.")
                .setCategory(Notification.CATEGORY_CALL).setFullScreenIntent(pi, true).setContentIntent(pi).setAutoCancel(true)
                .addAction(action(ctx, id, true, false, "Allow tools only"))
                .addAction(action(ctx, id, true, true, "Allow tools and inbox"))
                .addAction(action(ctx, id, false, false, "Deny")).build())
        }
        runCatching { ctx.startActivity(intent) } // allowed while AppBot is visible or has a full-screen grant; otherwise the notification carries it
    }
}

/** Answer of the notification's Allow / Deny button. Not exported; same decision path as the card. */
class ConsentReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != ACTION) return
        ChatGptOAuth.approval.decide(intent.getStringExtra("id").orEmpty(), intent.getBooleanExtra("allow", false),
            intent.getBooleanExtra("receiveInbox", false))
        ConsentLauncher.clear(ctx)
    }
    companion object { const val ACTION = "kr.kivilab.appbot.CONSENT" }
}
