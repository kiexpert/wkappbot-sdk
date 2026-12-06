package kr.kivilab.appbot

import android.inputmethodservice.InputMethodService
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import org.json.JSONObject

/**
 * Bundled IME (InputMethodService) for text entry, composing and key events.
 * Methods used by the MCP server: typeText, finishComposing, sendKey, deleteBefore.
 */
class AppBotImeService : InputMethodService() {

    companion object {
        @Volatile
        var instance: AppBotImeService? = null
            private set
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }

    override fun onCreateInputView(): View {
        val view = TextView(this)
        view.text = "AppBot IME active"
        view.textSize = 14f
        view.setPadding(16, 16, 16, 16)
        return view
    }

    /**
     * Type text into the current input connection.
     * @param text text to type
     * @param compose if true, use setComposingText; otherwise commitText
     * @return JSON string {ok:true,len:N} or {ok:false,error:...}
     */
    fun typeText(text: String, compose: Boolean = false): String {
        val ic = currentInputConnection ?: return jsonError("no input connection")
        return try {
            if (compose) {
                ic.setComposingText(text, 1)
            } else {
                ic.commitText(text, 1)
            }
            JSONObject().put("ok", true).put("len", text.length).toString()
        } catch (e: Exception) {
            jsonError(e.message ?: "unknown error")
        }
    }

    /**
     * Finish composing (commit any pending composition).
     * @return JSON string {ok:true} or {ok:false,error:...}
     */
    fun finishComposing(): String {
        val ic = currentInputConnection ?: return jsonError("no input connection")
        return try {
            ic.finishComposingText()
            JSONObject().put("ok", true).toString()
        } catch (e: Exception) {
            jsonError(e.message ?: "unknown error")
        }
    }

    /**
     * Send a key event (by name or keycode).
     * Supported names: ENTER, DEL, TAB, SPACE, BACK, DPAD_UP, DPAD_DOWN, DPAD_LEFT, DPAD_RIGHT.
     * Numeric keycodes are also accepted.
     * @param name key name or keycode
     * @return JSON string {ok:true} or {ok:false,error:...}
     */
    fun sendKey(name: String): String {
        val ic = currentInputConnection ?: return jsonError("no input connection")
        val keyCode = when (name.uppercase()) {
            "ENTER" -> KeyEvent.KEYCODE_ENTER
            "DEL", "DELETE" -> KeyEvent.KEYCODE_DEL
            "TAB" -> KeyEvent.KEYCODE_TAB
            "SPACE" -> KeyEvent.KEYCODE_SPACE
            "BACK" -> KeyEvent.KEYCODE_BACK
            "DPAD_UP" -> KeyEvent.KEYCODE_DPAD_UP
            "DPAD_DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
            "DPAD_LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
            "DPAD_RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
            else -> try {
                name.toInt()
            } catch (e: NumberFormatException) {
                return jsonError("unknown key name: $name")
            }
        }
        return try {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            JSONObject().put("ok", true).toString()
        } catch (e: Exception) {
            jsonError(e.message ?: "unknown error")
        }
    }

    /**
     * Delete text before the cursor.
     * @param n number of characters to delete
     * @return JSON string {ok:true} or {ok:false,error:...}
     */
    fun deleteBefore(n: Int): String {
        val ic = currentInputConnection ?: return jsonError("no input connection")
        return try {
            ic.deleteSurroundingText(n, 0)
            JSONObject().put("ok", true).toString()
        } catch (e: Exception) {
            jsonError(e.message ?: "unknown error")
        }
    }

    private fun jsonError(msg: String): String {
        return JSONObject().put("ok", false).put("error", msg).toString()
    }
}
