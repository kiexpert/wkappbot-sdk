package kr.kivilab.appbot

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject

/** Read-only current window inventory. No window text, images, accessibility actions, or new permissions. */
internal object WindowInventory {
    private const val MAX_WINDOWS = 48
    fun read(): JSONObject {
        val service = AppBotA11yService.instance
            ?: return JSONObject().put("error", "accessibility_unavailable")
        val result = JSONArray()
        val exposedDisplays = JSONArray()
        fun append(displayId: Int, windows: List<AccessibilityWindowInfo>) {
            exposedDisplays.put(displayId)
            for (w in windows) {
                if (result.length() == MAX_WINDOWS) return
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = w.root ?: continue
                // Android's interactive-window list is the authority here. A root node's
                // visibility bit is not window visibility on every display. Do not read any
                // descendant data, and require an actual window identity and bounds.
                if (w.id < 0 || root.windowId != w.id) continue
                val pkg = root.packageName?.toString()?.takeIf { it.isNotBlank() } ?: continue
                if (pkg == "android" || pkg.startsWith("com.android.") ||
                    pkg.endsWith(".packageinstaller") || pkg.endsWith(".permissioncontroller")) continue
                val bounds = Rect().also { w.getBoundsInScreen(it) }
                if (bounds.isEmpty) continue
                result.put(JSONObject().put("packageName", pkg).put("displayId", displayId)
                    .put("windowId", w.id).put("active", w.isActive).put("focused", w.isFocused)
                    .put("bounds", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom))))
            }
        }
        val multi = Build.VERSION.SDK_INT >= 30
        if (multi) {
            val displays = service.windowsOnAllDisplays
            for (i in 0 until displays.size()) append(displays.keyAt(i), displays.valueAt(i))
        } else append(0, service.windows)
        return JSONObject().put("windows", result).put("displayIds", exposedDisplays)
            .put("allDisplaysSupported", multi).put("limit", MAX_WINDOWS)
    }
}
