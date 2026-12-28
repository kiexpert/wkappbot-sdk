package kr.kivilab.appbot

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.json.JSONObject
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Classify only the accessibility input-session metadata. Do not request surrounding text,
 * selection, an input connection, a keyboard switch, or any input mutation here.
 */
internal object AccessibilityImeStatus {
    const val NAME = "ime_status"
    const val DESCRIPTION = "Inspect whether Android has a foreground accessibility editor session, without reading its contents, switching keyboards, or sending input"

    fun snapshot(ctx: Context): JSONObject {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return result("unsupported_android")
        val service = AppBotA11yService.instance ?: return result("accessibility_not_connected")
        if (Looper.myLooper() == Looper.getMainLooper()) return onMain(ctx, service)
        val task = FutureTask { onMain(ctx, service) }
        if (!Handler(Looper.getMainLooper()).post(task)) return result("unavailable")
        return try {
            task.get(700, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            result("unavailable")
        } catch (_: Exception) {
            result("unavailable")
        } finally {
            task.cancel(false)
        }
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.TIRAMISU)
    private fun onMain(ctx: Context, service: AppBotA11yService): JSONObject {
        return try {
            if (AppBotA11yService.instance !== service) return result("accessibility_not_connected")
            if (ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) return result("locked")
            val method = service.inputMethod ?: return result("unavailable")
            if (!method.currentInputStarted) return result("no_editor")
            val editor = method.currentInputEditorInfo ?: return result("no_editor")
            if (isProtected(editor.inputType, editor.imeOptions)) return result("protected")
            if (editor.inputType == InputType.TYPE_NULL) return result("unknown_editor")
            val packageName = editor.packageName?.takeIf { it.isNotBlank() } ?: return result("unknown_editor")
            // The package match is a coarse freshness check, not proof of a particular field;
            // never use it as an input authorization, especially within a Compose app.
            if (service.rootInActiveWindow?.packageName?.toString() != packageName) {
                return result("foreground_unconfirmed")
            }
            result("foreground_editor").put("editorPackage", packageName)
        } catch (_: Exception) {
            result("unavailable")
        }
    }

    internal fun isProtected(inputType: Int, imeOptions: Int): Boolean {
        if (imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0) return true
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    private fun result(state: String): JSONObject = JSONObject()
        .put("state", state)
        .put("accessibilityImeApiSupported", Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        .put("targetBound", false)
        .put("writeSupported", false)
}
