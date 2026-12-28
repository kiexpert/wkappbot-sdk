package kr.kivilab.appbot

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * `--model codex` on the phone: one sector on the owner's ChatGPT plan, with no Codex program. Pure Kotlin; the Android parts come in as
 * functions. Order: store build refused, sign-in checked, one sector at a time, then the receipt; the answer comes later through [deliver].
 */
internal class ChatGptDispatch(
    private val play: Boolean,
    private val signedIn: () -> Boolean,
    private val signInUrl: () -> String,
    private val run: (String) -> ChatGptSector.Result,
    private val deliver: (String) -> Unit,
    private val newSector: () -> String = { java.util.UUID.randomUUID().toString().replace("-", "").take(12) },
    private val background: (() -> Unit) -> Unit = { Thread(it, "chatgpt-sector").start() }
) {
    fun start(brief: String): JSONObject {
        if (play) return AgyLocal.failed("not_available_in_this_build", "the Google Play build does not run a local sector; ask a paired AI instead")
        if (!RUNNING.compareAndSet(false, true)) return AgyLocal.failed("codex_busy", "a sector already runs on the ChatGPT plan; wait for it to finish")
        var holding = true
        try {
            if (!signedIn()) return needsLogin()
            val sector = newSector()
            background {
                val text = try {
                    run(brief).let { r -> r.text.ifBlank { "the model gave no text" } + if (r.cancelled) " (stopped after ${r.turns} turns)" else "" }
                } catch (e: IllegalStateException) {
                    "failed: ${e.message}" // the module's own messages: a step and a status, never a secret
                } catch (e: Exception) {
                    "failed: ${e.javaClass.simpleName}"
                } finally {
                    RUNNING.set(false)
                }
                deliver("[sector $sector] $text")
            }
            holding = false // the background owns the slot from here
            return JSONObject().put("ok", true).put("sectorId", sector).put("to", MODEL)
                .put("state", "running").put("note", "the answer returns through ai_recv")
        } finally {
            if (holding) RUNNING.set(false)
        }
    }

    private fun needsLogin(): JSONObject = try {
        AgyLocal.failed("needs_login", "the phone owner opens this address in the phone's own browser within five minutes and signs in, " +
            "then send the sector again; nothing was started").put("url", signInUrl())
    } catch (e: java.io.IOException) {
        AgyLocal.failed("sign_in_unavailable", "the sign-in could not be prepared: ${e.javaClass.simpleName}")
    }

    companion object {
        const val MODEL = "codex"
        fun isLocal(model: String) = model.equals(MODEL, ignoreCase = true)
        /** App-wide: a dispatcher is built per call. */
        private val RUNNING = AtomicBoolean(false)
    }
}
