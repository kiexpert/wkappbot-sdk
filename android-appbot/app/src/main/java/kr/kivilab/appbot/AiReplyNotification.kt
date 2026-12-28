package kr.kivilab.appbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * The second road to the chat target (owner 2026-12-19): a message an intelligence sends to the owner posts an Android notification whose
 * direct-reply action sends the typed text back to that same session through [LocalAiTools.appSend]. Core candidate: yes, Windows analogue: toast reply.
 */
internal object AiReplyNotification {
    const val ACTION = "kr.kivilab.appbot.AI_DIRECT_REPLY"
    const val EXTRA_PEER = "peerId"
    const val KEY_TEXT = "reply_text"
    private const val CHANNEL = "ai_replies"

    /** Notification id per peer so one conversation stays one notification. */
    fun idOf(peerId: String) = 0x7000_0000 or (peerId.hashCode() and 0x0FFF_FFFF)

    fun post(ctx: Context, peerId: String, peerName: String, text: String): Boolean = runCatching {
        val manager = ctx.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "AI 메시지", NotificationManager.IMPORTANCE_DEFAULT))
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val input = RemoteInput.Builder(KEY_TEXT).setLabel("답장").build()
        val reply = PendingIntent.getBroadcast(ctx, idOf(peerId),
            Intent(ACTION).setPackage(ctx.packageName).putExtra(EXTRA_PEER, peerId),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) // RemoteInput needs a mutable PendingIntent
        val open = PendingIntent.getActivity(ctx, idOf(peerId),
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(idOf(peerId), Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(peerName).setContentText(text.take(300)).setStyle(Notification.BigTextStyle().bigText(text.take(1000)))
            .setContentIntent(open).setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, "답장", reply).addRemoteInput(input).build()).build())
        true
    }.getOrDefault(false)
}

/** Receives the typed direct reply and delivers it to the session the notification came from. */
class AiReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AiReplyNotification.ACTION) return
        val peer = intent.getStringExtra(AiReplyNotification.EXTRA_PEER) ?: return
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(AiReplyNotification.KEY_TEXT)?.toString() ?: return
        AppChat.tools?.appSend(peer, text)
        // Replacing the notification clears the "sending" spinner the system keeps until the app answers.
        runCatching { context.getSystemService(NotificationManager::class.java).cancel(AiReplyNotification.idOf(peer)) }
    }
}
