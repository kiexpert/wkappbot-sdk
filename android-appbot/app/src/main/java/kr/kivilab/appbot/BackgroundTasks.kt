package kr.kivilab.appbot

import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Background tool calls: `background=true` on a long-running tool returns {task_id, status:"running"} at once; task_status reads
 * progress and result, task_cancel stops it, and completion is pushed to the starting client as a notice (kind task_done or
 * task_failed). Tasks are scoped to the original verified session and credential. A fresh session does not resume them. The locks have already
 * run at start, exactly as for a foreground call.
 */
class BackgroundTasks(private val pool: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "appbot-task").apply { isDaemon = true } },
                      private val clock: () -> Long = System::currentTimeMillis) {
    data class Origin(val credential: String, val session: String)

    class Task(val id: String, internal val origin: Origin, val tool: String, val startedAt: Long) {
        @Volatile var status = "running"
        @Volatile var result: JSONObject? = null
        @Volatile var error: String? = null
        @Volatile internal var future: Future<*>? = null
    }

    private val tasks = LinkedHashMap<String, Task>()

    /** Starts [work]; [onFinish] gets the task once it is done, failed or cancelled-after-finish is ignored. */
    fun start(origin: Origin, tool: String, work: () -> JSONObject, onFinish: (Task) -> Unit): Task {
        val task = Task(UUID.randomUUID().toString().replace("-", "").take(16), origin, tool, clock())
        synchronized(tasks) {
            if (tasks.size >= MAX_TASKS) tasks.entries.firstOrNull { it.value.status != "running" }?.let { tasks.remove(it.key) }
            tasks[task.id] = task
        }
        task.future = pool.submit {
            try {
                val r = work()
                synchronized(task) { if (task.status == "running") { task.result = r; task.status = if (r.optBoolean("isError", false)) "failed" else "done"
                    if (task.status == "failed") task.error = firstLine(r) } }
            } catch (e: InterruptedException) {
                synchronized(task) { if (task.status == "running") task.status = "cancelled" }
            } catch (e: Exception) {
                synchronized(task) { if (task.status == "running") { task.status = "failed"; task.error = (e.message ?: e.javaClass.simpleName).take(200) } }
            }
            if (task.status == "done" || task.status == "failed") runCatching { onFinish(task) }
        }
        return task
    }

    private fun firstLine(r: JSONObject): String? =
        r.optJSONArray("content")?.optJSONObject(0)?.optString("text")?.lineSequence()?.firstOrNull()?.take(200)

    private fun find(origin: Origin, id: String): Task? = synchronized(tasks) { tasks[id]?.takeIf { it.origin == origin } }

    fun status(origin: Origin, id: String): JSONObject? = find(origin, id)?.let { t ->
        JSONObject().put("ok", true).put("task_id", t.id).put("status", t.status).put("tool", t.tool)
            .put("startedAt", t.startedAt).apply { t.result?.let { put("result", it) }; t.error?.let { put("error", it) } }
    }

    /** True when the task was running and is now cancelled. Another client's task answers like a missing one. */
    fun cancel(origin: Origin, id: String): Boolean {
        val t = find(origin, id) ?: return false
        synchronized(t) { if (t.status != "running") return false; t.status = "cancelled" }
        t.future?.cancel(true)
        return true
    }

    companion object {
        const val MAX_TASKS = 64
        /** Tools that may run in the background (anything over about 5 s). */
        val ELIGIBLE = setOf("a11y_history", "a11y_wait", "apk_update_check", "wkappbot_cli", "a11y_screenshot")
        val TOOLS = listOf("task_status", "task_cancel")
    }
}
