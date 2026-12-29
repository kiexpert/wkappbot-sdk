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
import android.widget.Toast
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** The phone's one [OwnerWriteConsent]. Grants are encrypted with a Keystore key, so a file written by hand grants nothing. */
object OwnerWrite {
    @Volatile private var instance: OwnerWriteConsent? = null

    fun consent(ctx: Context): OwnerWriteConsent = instance ?: synchronized(this) {
        instance ?: OwnerWriteConsent(store(ctx.applicationContext)).also { instance = it }
    }

    private fun store(ctx: Context) = object : OwnerWriteConsent.Store {
        private val prefs by lazy {
            EncryptedSharedPreferences.create(ctx, "owner_write_grants",
                MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
        }
        override fun read(): String? = prefs.getString("grants", null)
        override fun write(json: String): Boolean = prefs.edit().putString("grants", json).commit()
    }
}

/**
 * The owner-write card. Allow asks for the phone's screen lock, so a connection that can tap the screen through AppBot
 * cannot allow itself. Not exported.
 */
class OwnerWriteConsentActivity : Activity() {
    private var cardId = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked27()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        cardId = intent.getStringExtra(EXTRA_ID).orEmpty()
        val card = OwnerWrite.consent(this).card(cardId) ?: run { finish(); return }
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 96, 48, 48) }
        fun label(t: String, size: Float = 16f) = TextView(this).apply { text = t; textSize = size; page.addView(this) }
        label("${card.name} wants to write to GitHub", 22f)
        label("If you allow it, this connection can read your enrolled repository, comment, change issues and pull requests, and commit and push there, until you revoke it in AppBot settings.")
        Button(this).apply { text = "Allow"; filterTouchesWhenObscured = true; setOnClickListener { confirm() }; page.addView(this) }
        Button(this).apply { text = "Deny"; setOnClickListener { decide(false) }; page.addView(this) }
        setContentView(page)
    }

    override fun onNewIntent(next: Intent) {
        super.onNewIntent(next)
        setIntent(next)
        recreate()
    }

    private fun setShowWhenLocked27() {
        if (android.os.Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
    }

    @Suppress("DEPRECATION") // the platform prompt for PIN, pattern, password or fingerprint on every API level we support
    private fun confirm() {
        val keyguard = getSystemService(KeyguardManager::class.java)
        val prompt = if (keyguard.isDeviceSecure) keyguard.createConfirmDeviceCredentialIntent("Allow GitHub writing", null) else null
        if (prompt == null) Toast.makeText(this, "Set a screen lock on this phone first", Toast.LENGTH_LONG).show()
        else startActivityForResult(prompt, CONFIRM)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == CONFIRM && resultCode == RESULT_OK) decide(true)
    }

    private fun decide(allow: Boolean) {
        if (!OwnerWrite.consent(this).decide(cardId, allow)) Toast.makeText(this, "This request has expired", Toast.LENGTH_SHORT).show()
        OwnerWriteNotice.clear(this, cardId)
        finish()
    }

    companion object { const val EXTRA_ID = "card"; private const val CONFIRM = 1 }
}

/** The notification that opens the card. It can deny, but allowing always goes through the card and the screen lock. */
object OwnerWriteNotice {
    private const val NOTIFICATION_ID = 7711
    private const val CHANNEL = "appbot_owner_write"

    fun show(ctx: Context, card: OwnerWriteConsent.Card) {
        val intent = Intent(ctx, OwnerWriteConsentActivity::class.java).putExtra(OwnerWriteConsentActivity.EXTRA_ID, card.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "GitHub write requests", NotificationManager.IMPORTANCE_HIGH))
            val request = card.id.hashCode()
            val open = PendingIntent.getActivity(ctx, request, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val deny = PendingIntent.getBroadcast(ctx, request, Intent(ctx, OwnerWriteDenyReceiver::class.java)
                .putExtra(OwnerWriteConsentActivity.EXTRA_ID, card.id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(card.id, NOTIFICATION_ID, Notification.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("${card.name} wants to write to GitHub").setContentText("Tap to allow or deny")
                .setCategory(Notification.CATEGORY_CALL).setFullScreenIntent(open, true).setContentIntent(open).setAutoCancel(true)
                .setTimeoutAfter(OwnerWriteConsent.TTL_MS)
                .addAction(Notification.Action.Builder(Icon.createWithResource(ctx, android.R.drawable.ic_menu_close_clear_cancel), "Deny", deny).build())
                .build())
        }
        runCatching { ctx.startActivity(intent) } // as for the connection card: the notification carries it when this is not allowed
    }

    fun clear(ctx: Context, id: String) {
        runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(id, NOTIFICATION_ID) }
    }
}

class OwnerWriteDenyReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getStringExtra(OwnerWriteConsentActivity.EXTRA_ID).orEmpty()
        OwnerWrite.consent(ctx).decide(id, false)
        OwnerWriteNotice.clear(ctx, id)
    }
}
