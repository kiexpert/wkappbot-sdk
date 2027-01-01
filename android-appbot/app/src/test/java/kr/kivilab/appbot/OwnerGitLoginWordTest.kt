package kr.kivilab.appbot

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class OwnerGitLoginWordTest {
    private val config = GitHubOwnerAuth.Config("Iv1.test", 11, 22, setOf(1))

    /** A read-only SharedPreferences over [values]; any other call (a write, an editor) throws and fails the test. */
    private fun store(values: Map<String, Any>): SharedPreferences =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> values[args[0] as String] as String? ?: args[1]
                "getLong" -> values[args[0] as String] as Long? ?: args[1]
                "getBoolean" -> values[args[0] as String] as Boolean? ?: args[1]
                "hashCode" -> 0
                "toString" -> "fake-store"
                else -> throw UnsupportedOperationException(method.name)
            }
        } as SharedPreferences

    /** Answers the login word on a worker thread while another thread holds OwnerGitWorkspace.lock; a lock wait fails it in 2 s. */
    private fun wordWhileLockHeld(state: SharedPreferences): String {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread {
            synchronized(OwnerGitWorkspace.lock) {
                held.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        holder.isDaemon = true
        holder.start()
        val pool = Executors.newSingleThreadExecutor()
        try {
            assertTrue("lock holder did not start", held.await(5, TimeUnit.SECONDS))
            return pool.submit(Callable { OwnerGitWorkspace.loginState(state, config) }).get(2, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            holder.join(5_000)
            pool.shutdownNow()
        }
    }

    @Test fun enrolledPatAnswersEnrolledWhileTheLockIsHeld() {
        val word = wordWhileLockHeld(store(mapOf(
            "repo" to "owner/repo", "githubRepoId" to 5L, "branch" to "main", "exactBranch" to true,
            "lease" to UUID.randomUUID().toString(), "token" to "github_pat_" + "a".repeat(20))))
        assertEquals("enrolled", word)
    }

    @Test fun emptyStoreAnswersNoneWhileTheLockIsHeld() {
        assertEquals("none", wordWhileLockHeld(store(emptyMap())))
    }
}
