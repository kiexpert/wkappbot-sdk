package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BackgroundTasksTest {
    private val tasks = BackgroundTasks()
    private fun ok(text: String) = JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text))).put("isError", false)

    @Test fun aBackgroundTaskReturnsRunningAtOnceThenDoneAndPushesTaskDone() {
        val release = CountDownLatch(1); val finished = CountDownLatch(1)
        var pushed: BackgroundTasks.Task? = null
        val t = tasks.start("owner-a", "a11y_history", { release.await(5, TimeUnit.SECONDS); ok("42 messages") }) { pushed = it; finished.countDown() }
        assertEquals("running", tasks.status("owner-a", t.id)!!.getString("status"))
        release.countDown(); assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertEquals("done", tasks.status("owner-a", t.id)!!.getString("status"))
        assertEquals("a11y_history", pushed!!.tool)
        assertTrue(tasks.status("owner-a", t.id)!!.getJSONObject("result").toString().contains("42 messages"))
    }

    @Test fun anExceptionIsTaskFailedWithItsFirstErrorLine() {
        val finished = CountDownLatch(1); var st = ""
        val t = tasks.start("o", "wkappbot_cli", { throw IllegalStateException("boom") }) { st = it.status; finished.countDown() }
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertEquals("failed", st); assertEquals("boom", tasks.status("o", t.id)!!.getString("error"))
    }

    @Test fun cancelStopsARunningTaskAndNoDoneNoticeIsPushed() {
        val started = CountDownLatch(1); var notified = false
        val t = tasks.start("o", "a11y_wait", { started.countDown(); Thread.sleep(30_000); ok("never") }) { notified = true }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        assertTrue(tasks.cancel("o", t.id)); Thread.sleep(200)
        assertEquals("cancelled", tasks.status("o", t.id)!!.getString("status")); assertFalse(notified)
        assertFalse("a finished task cannot be cancelled again", tasks.cancel("o", t.id))
    }

    @Test fun aTaskIsScopedToTheClientThatStartedIt() {
        val finished = CountDownLatch(1)
        val t = tasks.start("owner-a", "a11y_wait", { ok("x") }) { finished.countDown() }
        finished.await(5, TimeUnit.SECONDS)
        assertNull(tasks.status("owner-b", t.id)); assertFalse(tasks.cancel("owner-b", t.id))
        assertNotNull(tasks.status("owner-a", t.id))
    }

    @Test fun aCallThatEndsInTimeAnswersDirectlyAndLeavesNoTask() {
        var notified = false
        val (result, task) = tasks.runOrDetach("o", "wkappbot_cli", 5_000, { ok("quick") }) { notified = true }
        assertTrue(result.toString().contains("quick"))
        assertNull(tasks.status("o", task.id)); assertFalse(notified)
    }

    @Test fun aLongCallDetachesAndItsResultIsReadLater() {
        val release = CountDownLatch(1); val finished = CountDownLatch(1)
        val (result, task) = tasks.runOrDetach("o", "wkappbot_cli", 50, { release.await(5, TimeUnit.SECONDS); ok("slow") }) { finished.countDown() }
        assertNull(result)
        assertEquals("running", tasks.status("o", task.id)!!.getString("status"))
        release.countDown(); assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertTrue(tasks.status("o", task.id)!!.getJSONObject("result").toString().contains("slow"))
    }

    @Test fun aForegroundFailureStaysAnException() {
        try {
            tasks.runOrDetach("o", "wkappbot_cli", 5_000, { throw IllegalStateException("boom") }) {}
            fail("expected the exception")
        } catch (e: IllegalStateException) { assertEquals("boom", e.message) }
    }
}
