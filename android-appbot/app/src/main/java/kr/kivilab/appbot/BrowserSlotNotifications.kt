package kr.kivilab.appbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper

/**
 * Android face of the per-slot browser notification cards. What to show and when (ids, group
 * key, cleaned domain/title, status words, the post/cancel plan) lives in
 * [BrowserSlotNotificationCore]; this object only builds the notifications, posts them on the
 * main thread and handles the card's actions.
 *
 * On by default and controlled by the "browser_slots" preference key "enabled" (opt-out). Without
 * the notification permission or with the channel turned off, no card is posted and the cards
 * already shown are cancelled. Cards never carry a query string, user info, input value or cookie.
 */
internal object BrowserSlotNotifications {
    const val CHANNEL = "browser_slots"
    /** MainActivity extra: the slot whose card was tapped, to show that tab. */
    const val EXTRA_SLOT = "browserSlot"
    /** Close action extra: the slot whose card's 닫기 was pressed. */
    const val EXTRA_CLOSE_SLOT = "slot"
    const val EXTRA_EPOCH = "browserSlotEpoch"
    const val ACTION_CLOSE = "kr.kivilab.appbot.BROWSER_SLOT_CLOSE"
    const val ACTION_DISMISS = "kr.kivilab.appbot.BROWSER_SLOT_DISMISS"
    private const val CHANNEL_NAME = "브라우저 탭"

    private val main = Handler(Looper.getMainLooper())
    private var state = BrowserSlotNotificationCore.State()
    private val epochs = BrowserSlotNotificationCore.ActionEpochs()

    /** Used only by the main-thread notification receiver and Activity/tab strip. */
    internal fun isCurrent(slot: Int, token: String?): Boolean = epochs.matches(slot, token)

    fun isEnabled(ctx: Context): Boolean = runCatching {
        ctx.applicationContext.getSharedPreferences(BrowserSlotNotificationCore.PREFS, Context.MODE_PRIVATE)
            .getBoolean(BrowserSlotNotificationCore.KEY_ENABLED, BrowserSlotNotificationCore.DEFAULT_ENABLED)
    }.getOrDefault(BrowserSlotNotificationCore.DEFAULT_ENABLED)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        val app = ctx.applicationContext
        runCatching {
            app.getSharedPreferences(BrowserSlotNotificationCore.PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(BrowserSlotNotificationCore.KEY_ENABLED, enabled).apply()
        }
        if (!enabled) onMain { applyEvent(app, BrowserSlotNotificationCore.Event.Cleared) }
        else onMain { BrowserController.resyncSlotNotifications() }
    }

    /** Cancels slot cards an earlier process left behind (its tabs are gone); live cards stay. */
    fun sweepOrphans(ctx: Context) {
        val app = ctx.applicationContext
        onMain {
            val nm = manager(app) ?: return@onMain
            // The group summary (7800) is only kept while two or more live cards need it.
            val live = state.slots.keys.map { BrowserSlotNotificationCore.idOf(it) } +
                (if (state.slots.size >= 2) listOf(BrowserSlotNotificationCore.summaryId()) else emptyList())
            val top = BrowserSlotNotificationCore.ID_BASE + BrowserSlotNotificationCore.MAX_SLOT
            val active = runCatching { nm.activeNotifications }.getOrNull().orEmpty()
            for (n in active) {
                val id = n.id
                if (id in BrowserSlotNotificationCore.ID_BASE..top && id !in live) runCatching { nm.cancel(id) }
            }
        }
    }

    /** A slot's page changed: post or replace that slot's card and refresh the group summary. */
    fun update(ctx: Context, slot: Int, url: String?, title: String?, fallbackLabel: String?, status: TabStatus) {
        if (!BrowserSlotNotificationCore.validSlot(slot)) return
        val app = ctx.applicationContext
        val entry = BrowserSlotNotificationCore.Slot(slot,
            BrowserSlotNotificationCore.hostOf(url, fallbackLabel),
            BrowserSlotNotificationCore.titleOf(title, url, status), status)
        onMain { applyEvent(app, BrowserSlotNotificationCore.Event.Changed(entry)) }
    }

    /** A slot's tab closed: cancel that slot's card at once and refresh the group summary. */
    fun closed(ctx: Context, slot: Int) {
        if (!BrowserSlotNotificationCore.validSlot(slot)) return
        val app = ctx.applicationContext
        onMain { applyEvent(app, BrowserSlotNotificationCore.Event.Closed(slot)) }
    }

    fun clear(ctx: Context) {
        val app = ctx.applicationContext
        onMain { applyEvent(app, BrowserSlotNotificationCore.Event.Cleared) }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun manager(ctx: Context): NotificationManager? = ctx.getSystemService(NotificationManager::class.java)

    /** Creates the low-importance channel and says whether a card may be posted on it now. */
    private fun channelOpen(ctx: Context, nm: NotificationManager): Boolean {
        nm.createNotificationChannel(NotificationChannel(CHANNEL, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
            description = "브라우저 탭(slot)별 진행 상태"
            setShowBadge(false)
        })
        return nm.areNotificationsEnabled() && nm.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun applyEvent(ctx: Context, event: BrowserSlotNotificationCore.Event) {
        when (event) {
            is BrowserSlotNotificationCore.Event.Closed -> epochs.clear(event.slot)
            BrowserSlotNotificationCore.Event.Cleared -> epochs.clearAll()
            else -> Unit
        }
        val nm = manager(ctx) ?: return
        val change = BrowserSlotNotificationCore.apply(state, event)
        if (!isEnabled(ctx) || !channelOpen(ctx, nm)) {
            // Take down whatever is on screen and clear the model with its card epochs: no cards or actions left over.
            val ids = state.slots.keys.map { BrowserSlotNotificationCore.idOf(it) } + BrowserSlotNotificationCore.summaryId()
            for (id in ids) runCatching { nm.cancel(id) }
            epochs.clearAll()
            state = BrowserSlotNotificationCore.State()
            return
        }
        state = change.state
        for (id in change.cancel) runCatching { nm.cancel(id) }
        for (slot in change.post) runCatching { nm.notify(BrowserSlotNotificationCore.idOf(slot.slot), slotCard(ctx, slot, epochs.issue(slot.slot))) }
        val summary = change.summary
        if (summary == null) runCatching { nm.cancel(BrowserSlotNotificationCore.summaryId()) }
        else runCatching { nm.notify(BrowserSlotNotificationCore.summaryId(), summaryCard(ctx, summary)) }
    }

    private fun openApp(ctx: Context, slot: Int?, epoch: String? = null): PendingIntent {
        val request = if (slot != null) BrowserSlotNotificationCore.idOf(slot) else BrowserSlotNotificationCore.summaryId()
        val kind = if (slot != null) "open" else "summary"
        val intent = Intent(ctx, MainActivity::class.java)
            .setData(Uri.parse(BrowserSlotNotificationCore.intentData(kind, slot ?: 0, epoch)))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (slot != null) intent.putExtra(EXTRA_SLOT, slot).putExtra(EXTRA_EPOCH, epoch)
        return PendingIntent.getActivity(ctx, request, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun actionIntent(ctx: Context, action: String, kind: String, request: (Int) -> Int, slot: Int, epoch: String): PendingIntent {
        val intent = Intent(ctx, BrowserSlotCloseReceiver::class.java).setAction(action)
            .setData(Uri.parse(BrowserSlotNotificationCore.intentData(kind, slot, epoch)))
            .putExtra(EXTRA_CLOSE_SLOT, slot).putExtra(EXTRA_EPOCH, epoch)
        return PendingIntent.getBroadcast(ctx, request(slot), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun closeAction(ctx: Context, slot: Int, epoch: String): Notification.Action =
        Notification.Action.Builder(null, "닫기",
            actionIntent(ctx, ACTION_CLOSE, "close", { BrowserSlotNotificationCore.closeRequestCode(it) }, slot, epoch)).build()

    private fun dismissIntent(ctx: Context, slot: Int, epoch: String): PendingIntent =
        actionIntent(ctx, ACTION_DISMISS, "dismiss", { BrowserSlotNotificationCore.dismissRequestCode(it) }, slot, epoch)

    private fun slotCard(ctx: Context, slot: BrowserSlotNotificationCore.Slot, epoch: String): Notification {
        val loading = slot.status == TabStatus.LOADING
        val builder = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(BrowserSlotNotificationCore.titleLine(slot.slot, slot.host))
            .setContentText(BrowserSlotNotificationCore.textLine(slot.status, slot.title))
            .setContentIntent(openApp(ctx, slot.slot, epoch))
            .setDeleteIntent(dismissIntent(ctx, slot.slot, epoch))
            .setGroup(BrowserSlotNotificationCore.GROUP_KEY)
            .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
            .setSortKey(slot.slot.toString())
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOngoing(loading)
        if (loading) builder.setProgress(0, 0, true)
        // The SDK tab (slot 1) is never closed, so its card has no close action; swipe dismisses it.
        if (slot.slot != 1) builder.addAction(closeAction(ctx, slot.slot, epoch))
        return builder.build()
    }

    private fun summaryCard(ctx: Context, text: String): Notification =
        Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openApp(ctx, null))
            .setGroup(BrowserSlotNotificationCore.GROUP_KEY)
            .setGroupSummary(true)
            .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
}

/** The card's actions: 닫기 closes that one numbered tab; a swipe dismiss only forgets the card. */
class BrowserSlotCloseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val slot = intent.getIntExtra(BrowserSlotNotifications.EXTRA_CLOSE_SLOT, 0)
        if (!BrowserSlotNotifications.isCurrent(slot, intent.getStringExtra(BrowserSlotNotifications.EXTRA_EPOCH))) return
        when (intent.action) {
            BrowserSlotNotifications.ACTION_CLOSE -> {
                BrowserController.closeSlot(slot) // slot 2..9: closeExtraTab; slot 1: never closed
                BrowserSlotNotifications.closed(context, slot) // cancel even when the tab is already gone
            }
            BrowserSlotNotifications.ACTION_DISMISS -> BrowserSlotNotifications.closed(context, slot)
        }
    }
}
