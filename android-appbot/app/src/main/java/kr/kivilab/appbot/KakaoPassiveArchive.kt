package kr.kivilab.appbot

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Passive capture of settled viewports only. Never launches, scrolls, clicks, or reads events'
 * text/source. The listener belongs to the existing owner-granted Accessibility service.
 */
internal class KakaoPassiveArchive(private val service: AppBotA11yService) {
    companion object {
        private const val PREF = "kakao_auto_backfill"
        private val eventTypes = setOf(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
        )

        internal fun enabled(ctx: Context): Boolean =
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(PREF, false)

        internal fun setEnabled(ctx: Context, enabled: Boolean) {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(PREF, enabled).apply()
            if (!enabled) AppBotA11yService.instance?.cancelKakaoPassiveCapture()
        }
    }

    private data class RequestedWindow(val displayId: Int?, val windowId: Int)
    private val executor = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private data class Pending(val ticket: Long, val future: ScheduledFuture<*>)
    private val pending = mutableMapOf<RequestedWindow, Pending>()
    private var nextTicket = 0L
    @Volatile private var generation = 0
    @Volatile private var bound = false

    @Synchronized fun start() { bound = true }

    @Synchronized fun stop() { bound = false; cancel() }
    @Synchronized fun destroy() { stop(); executor.shutdownNow() }

    @Synchronized fun cancel() {
        generation++
        pending.values.forEach { it.future.cancel(false) }
        pending.clear()
    }

    @Synchronized fun observe(event: AccessibilityEvent) {
        if (!bound || event.packageName?.toString() != KakaoTools.PKG || event.eventType !in eventTypes ||
            event.windowId < 0 || !enabled(service)) return
        val display = if (Build.VERSION.SDK_INT >= 33) event.displayId.takeIf { it >= 0 } else null
        val id = RequestedWindow(display, event.windowId)
        // Coalesce rapid layout events. Never hold the OS-owned AccessibilityEvent after this call.
        pending.remove(id)?.future?.cancel(false)
        val epoch = generation
        val ticket = ++nextTicket
        val future = executor.schedule({
            val current = synchronized(this) {
                if (epoch != generation || !bound || pending[id]?.ticket != ticket) false
                else { pending.remove(id); true }
            }
            if (current) runCatching { capture(id, epoch) }
        }, 350L, TimeUnit.MILLISECONDS)
        pending[id] = Pending(ticket, future)
    }

    private fun capture(request: RequestedWindow, epoch: Int) {
        if (!bound || epoch != generation || !enabled(service)) return
        fun current() = WindowInventory.kakaoWindows(service, focusedOnly = true).singleOrNull {
            it.key.windowId == request.windowId && (request.displayId == null || it.key.displayId == request.displayId)
        }
        val selected = current() ?: return
        val first = viewport(selected) ?: return
        val sameWindow = current()?.takeIf { it.key == selected.key && it.root == selected.root } ?: return
        val second = viewport(sameWindow) ?: return
        if (first.toString() != second.toString() || !bound || epoch != generation || !enabled(service)) return
        LocalNotificationArchive.append(service.applicationContext, LocalNotificationArchive.ACCESSIBILITY, first)
    }

    private fun box(node: AccessibilityNodeInfo): MessengerConversationLayout.Box {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        return MessengerConversationLayout.Box(bounds.left, bounds.top, bounds.right, bounds.bottom)
    }

    private fun viewport(window: KakaoWindow<AccessibilityNodeInfo>): JSONObject? {
        fun inside(node: AccessibilityNodeInfo): Boolean =
            node.isVisibleToUser && node.windowId == window.key.windowId &&
                node.packageName?.toString() == KakaoTools.PKG && !node.isPassword
        if (!inside(window.root)) return null

        fun walk(start: AccessibilityNodeInfo, use: (AccessibilityNodeInfo) -> Boolean) {
            val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
            queue.add(start)
            while (queue.isNotEmpty()) {
                val n = queue.removeLast()
                if (!inside(n) || !use(n)) continue
                for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let(queue::add)
            }
        }

        val lists = mutableListOf<AccessibilityNodeInfo>()
        val editors = mutableListOf<MessengerConversationLayout.Box>()
        walk(window.root) { node ->
            if (node.isEditable) {
                editors.add(box(node))
                false // exclude editor and every descendant, including draft text
            } else {
                if (node.isScrollable || node.className?.toString() in setOf(
                    "android.widget.ListView", "androidx.recyclerview.widget.RecyclerView",
                    "android.support.v7.widget.RecyclerView",
                )) lists.add(node)
                true
            }
        }
        val pick = MessengerConversationLayout.timeline(lists.map(::box), editors, box(window.root)) ?: return null
        val timeline = lists[pick]
        val nodes = JSONArray()
        walk(timeline) { node ->
            if (node.isEditable) false
            else {
                val text = node.text?.toString()
                val description = node.contentDescription?.toString()
                if (!text.isNullOrBlank() || !description.isNullOrBlank()) {
                    nodes.put(JSONObject().put("text", text ?: JSONObject.NULL)
                        .put("description", description ?: JSONObject.NULL)
                        .put("resourceId", node.viewIdResourceName ?: JSONObject.NULL))
                }
                true
            }
        }
        if (nodes.length() == 0) return null
        val witnessed = JSONArray()
        for (i in 0 until timeline.childCount) {
            val row = timeline.getChild(i) ?: continue
            val fields = mutableListOf<KakaoMessageRows.Field>()
            walk(row) { node ->
                if (node.isEditable) false else {
                    fields.add(KakaoMessageRows.Field(node.viewIdResourceName,
                        node.text?.toString(), node.contentDescription?.toString()))
                    true
                }
            }
            KakaoMessageRows.witnessed(fields)?.let { message ->
                witnessed.put(JSONObject().put("positionInViewport", i)
                    .put("senderDisplayName", message.senderDisplayName ?: JSONObject.NULL)
                    .put("body", message.body)
                    .put("senderWasExposed", message.senderDisplayName != null))
            }
        }
        return JSONObject().put("packageName", KakaoTools.PKG).put("displayId", window.key.displayId)
            .put("windowId", window.key.windowId).put("coverage", "visible_conversation_viewport")
            .put("capture", "passive").put("focusedAtCapture", true)
            .put("timelineResourceId", timeline.viewIdResourceName ?: JSONObject.NULL)
            .put("conversationId", JSONObject.NULL).put("messages", witnessed).put("nodes", nodes)
    }
}
