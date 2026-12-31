package kr.kivilab.appbot

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Feeds posted notifications to [CodeRouting.flows]. Android lets only the owner switch a notification listener on (Settings > Notification
 * access): that one system toggle cannot be granted by an app, so code_wait answers notification_access_required with that remedy until it is on.
 * A matched notification is dismissed so the owner never sees or types the code; nothing is logged but its redacted form.
 */
/** Every text a notification carries (title, text, big text, sub text, summary, inbox lines, messaging-style messages): messaging apps put the code in any of them. */
internal fun allText(extras: android.os.Bundle): String {
    val parts = ArrayList<String>()
    for (k in listOf("android.text", "android.bigText", "android.subText", "android.summaryText", "android.infoText")) extras.getCharSequence(k)?.let { parts += it.toString() }
    extras.getCharSequenceArray("android.textLines")?.forEach { parts += it.toString() }
    @Suppress("DEPRECATION") (extras.getParcelableArray("android.messages"))?.forEach { m ->
        (m as? android.os.Bundle)?.getCharSequence("text")?.let { parts += it.toString() }
    }
    return parts.distinct().joinToString(" ")
}

class AppBotNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() { android.util.Log.i("AppBotCode", "listener connected") }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        // AppBot's own cards (slot cards, MCP status) never hold a one-time code: skip them so they do not churn the router.
        if (sbn.packageName == packageName) return
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence("android.title")?.toString().orEmpty()
        val text = allText(extras)
        // Never the text: only the package, whether a code shape was seen and the pending-flow count.
        android.util.Log.i("AppBotCode", "posted from ${sbn.packageName}: code_shape=${PendingCodeFlows.extractCode("$title $text") != null} keys=${extras.keySet().filter { extras.get(it) is CharSequence || extras.get(it) is Array<*> }.joinToString(",") { it.removePrefix("android.") + ":" + (extras.get(it)?.toString()?.length ?: 0) }} pending=${CodeRouting.flows(applicationContext).pending()}")
        val flow = CodeRouting.flows(applicationContext).offer(PendingCodeFlows.Notice(sbn.packageName.orEmpty(), title, text))
        runCatching { NotificationEventGate.record(sbn.packageName.orEmpty()) } // package name only: event facts, never title/text
        if (flow == null) return
        android.util.Log.i("AppBotCode", "routed a code for flow ${flow.id} (${flow.service}) from ${sbn.packageName}: ${PendingCodeFlows.redacted(flow.code)}")
        runCatching { cancelNotification(sbn.key) }
    }
}

/** The one flow registry of the process; debug builds also accept the shell package so the emulator can post a test notification. */
object CodeRouting {
    @Volatile private var instance: PendingCodeFlows? = null
    fun flows(ctx: android.content.Context): PendingCodeFlows = instance ?: synchronized(this) {
        instance ?: PendingCodeFlows(extraSources = PendingCodeFlows.extraSourcesFor(isDebuggable(ctx))).also { instance = it }
    }
    fun shellAllowed(ctx: android.content.Context) = "com.android.shell" in PendingCodeFlows.extraSourcesFor(isDebuggable(ctx))
    private fun isDebuggable(ctx: android.content.Context) = (ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    fun listenerEnabled(ctx: android.content.Context): Boolean =
        androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)

    /** The code_wait tool: register the flow for [owner], wait, and answer the code to that caller only. */
    fun wait(ctx: android.content.Context, owner: String, service: String, timeoutMs: Long): org.json.JSONObject {
        if (!listenerEnabled(ctx)) return org.json.JSONObject().put("ok", false).put("error", "notification_access_required")
            .put("remedy", "The phone owner turns AppBot on once in Settings > Notification access: Android does not let an app grant that to itself.")
        val flow = flows(ctx).register(owner, service) ?: return org.json.JSONObject().put("ok", false).put("error", "invalid_service_or_busy")
            .put("services", org.json.JSONArray(PendingCodeFlows.SERVICES.keys.toList()))
        val code = flows(ctx).await(flow, timeoutMs)
        return if (code == null) org.json.JSONObject().put("ok", false).put("error", "no_code_in_time").put("shellAllowed", shellAllowed(ctx))
        else org.json.JSONObject().put("ok", true).put("service", flow.service).put("source", flow.source).put("code", code).put("shellAllowed", shellAllowed(ctx))
    }
}
