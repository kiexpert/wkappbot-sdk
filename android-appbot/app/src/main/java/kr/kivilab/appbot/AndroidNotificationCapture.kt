package kr.kivilab.appbot

import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.util.IdentityHashMap
import java.util.concurrent.Executors

class AndroidNotificationCapture : NotificationListenerService() {
    companion object {
        @Volatile internal var connected = false
            private set
        @Volatile internal var storageError = false
            private set
        private val writer = Executors.newSingleThreadExecutor()

        internal fun accessGranted(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= 27) {
                context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(
                    ComponentName(context, AndroidNotificationCapture::class.java))
            } else {
                androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
            }
    }

    override fun onListenerConnected() {
        connected = true
        // Replay only still-active notifications after process death/reconnect; the journal deduplicates identical snapshots.
        val current = runCatching { activeNotifications.orEmpty() }.getOrDefault(emptyArray())
        current.forEach(::record)
        writer.execute {
            runCatching { LocalNotificationArchive.status(applicationContext) }
                .onFailure { storageError = true }
        }
    }

    override fun onListenerDisconnected() { connected = false }
    override fun onDestroy() { connected = false; super.onDestroy() }
    override fun onNotificationPosted(sbn: StatusBarNotification) { record(sbn) }

    private fun record(sbn: StatusBarNotification) {
        // No app UI is opened and no PendingIntent, content URI, or notification action is executed.
        writer.execute {
            val output = runCatching {
                val n = sbn.notification
                val record = JSONObject().put("key", sbn.key).put("package", sbn.packageName)
                    .put("profile", sbn.user.toString()).put("id", sbn.id).put("tag", sbn.tag ?: JSONObject.NULL)
                    .put("groupKey", sbn.groupKey ?: JSONObject.NULL).put("isGroupSummary", n.flags and Notification.FLAG_GROUP_SUMMARY != 0)
                    .put("postTimeMs", sbn.postTime).put("messageTimeMs", n.`when`)
                    .put("channelId", n.channelId ?: JSONObject.NULL).put("flags", n.flags)
                    .put("category", n.category ?: JSONObject.NULL)
                    .put("extras", runCatching { extras(n.extras, IdentityHashMap()) }.getOrElse {
                        JSONObject().put("unavailable", "could_not_read")
                    })
                LocalNotificationArchive.append(applicationContext, LocalNotificationArchive.NOTIFICATION, record)
            }
            storageError = output.getOrNull()?.optBoolean("gitUpdated") != true
        }
    }

    private fun extras(bundle: Bundle?, stack: IdentityHashMap<Any, Boolean>): JSONObject {
        if (bundle == null || stack.put(bundle, true) != null) return JSONObject()
        val json = JSONObject()
        try {
            bundle.keySet().sorted().forEach { key ->
                val field = runCatching { @Suppress("DEPRECATION") value(bundle.get(key), stack) }
                    .getOrElse { JSONObject().put("unavailable", "could_not_read") }
                json.put(key, field)
            }
        } finally { stack.remove(bundle) }
        return json
    }

    private fun value(input: Any?, stack: IdentityHashMap<Any, Boolean>): Any = when {
        input == null -> JSONObject.NULL
        input is Uri -> input.toString()
        input is CharSequence -> input.toString()
        input is Boolean || input is Byte || input is Short || input is Int || input is Long -> input
        input is Float -> if (input.isFinite()) input.toDouble() else input.toString()
        input is Double -> if (input.isFinite()) input else input.toString()
        input is Bundle -> extras(input, stack)
        Build.VERSION.SDK_INT >= 28 && input is Person ->
            JSONObject().put("name", input.name?.toString() ?: JSONObject.NULL)
                .put("uri", input.uri ?: JSONObject.NULL).put("key", input.key ?: JSONObject.NULL)
                .put("bot", input.isBot).put("important", input.isImportant)
        input is Iterable<*> || input.javaClass.isArray -> {
            if (stack.put(input, true) != null) JSONObject().put("unavailable", "cyclic_reference")
            else try {
                val out = JSONArray()
                if (input is Iterable<*>) input.forEach { out.put(value(it, stack)) }
                else for (i in 0 until java.lang.reflect.Array.getLength(input)) {
                    out.put(value(java.lang.reflect.Array.get(input, i), stack))
                }
                out
            } finally { stack.remove(input) }
        }
        else -> JSONObject().put("opaqueType", input.javaClass.name)
    }
}
