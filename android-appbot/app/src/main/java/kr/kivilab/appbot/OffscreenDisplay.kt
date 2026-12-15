package kr.kivilab.appbot

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject

/**
 * One off-screen virtual display ("appbot-offscreen", 1080x2400) that any app can be launched on, so a background app can be read
 * (a11y_snapshot / a11y_tree with packageName + displayId) without taking over the phone screen. A refusal comes back exactly as
 * Android reported it; nothing is opened on the main screen instead.
 */
internal object OffscreenDisplay {
    // The display and its surface live as long as the app does: closing them would end the tasks on it.
    private var vdisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null

    /** The off-screen display id, created on first use. Throws what Android throws. */
    @Synchronized fun displayId(ctx: Context): Int {
        if (vdisplay == null) {
            val ir = ImageReader.newInstance(1080, 2400, PixelFormat.RGBA_8888, 2)
            val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            vdisplay = dm.createVirtualDisplay("appbot-offscreen", 1080, 2400, 420, ir.surface, flags)
            reader = ir
        }
        return vdisplay?.display?.displayId ?: throw IllegalStateException("virtual display has no id")
    }

    /** Launch [pkg] on the off-screen display and wait (12 x 0.5 s) for its window; the answer names displayId and windowId, or Android's refusal. */
    @Synchronized fun open(ctx: Context, pkg: String): String {
        val launch = ctx.packageManager.getLaunchIntentForPackage(pkg)
            ?: return refusal("not_launchable", "Android has no visible launcher activity for $pkg")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        return try {
            val id = displayId(ctx)
            ctx.startActivity(launch, ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle())
            val svc = AppBotA11yService.instance ?: return refusal("accessibility_unavailable", "the launch was requested; the accessibility service is off, so the window cannot be seen")
            var onDisplay = emptyList<AccessibilityWindowInfo>()
            val seen = awaitKakaoDisplay(id, 12, { Thread.sleep(500) }) {
                val found = WindowInventory.displays(svc).flatMap { (display, windows) ->
                    windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root?.packageName?.toString() == pkg }
                        .map { display to it }
                }
                onDisplay = found.filter { it.first == id }.map { it.second }
                found.map { it.first }.toSet()
            }
            when {
                // The launch worked. One window: its id; several: all of them listed, the caller picks (nothing is refused here).
                onDisplay.isNotEmpty() -> JSONObject().put("ok", true).put("offscreen", true).put("package", pkg).put("displayId", id)
                    .apply { if (onDisplay.size == 1) put("windowId", onDisplay[0].id) }
                    .put("windows", org.json.JSONArray(onDisplay.map { JSONObject().put("windowId", it.id) })).toString()
                seen.isEmpty() -> refusal("offscreen_refused", "launch accepted for display $id but the accessibility service sees no $pkg window on any display")
                else -> refusal("offscreen_refused", "launch accepted for display $id but $pkg is only exposed on displays ${seen.sorted()}")
            }
        } catch (e: Exception) {
            refusal("offscreen_refused", (e.javaClass.simpleName + ": " + (e.message ?: "")).take(1500))
        }
    }

    private fun refusal(error: String, detail: String) =
        JSONObject().put("ok", false).put("error", error).put("detail", detail).toString()
}
