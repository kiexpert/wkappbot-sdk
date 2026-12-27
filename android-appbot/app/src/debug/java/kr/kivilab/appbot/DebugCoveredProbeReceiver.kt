package kr.kivilab.appbot

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/**
 * Debug builds only, adb shell only (DUMP): measures what the platform lets THIS app's uid do to reach the tree of a
 * covered app. Every launch runs in the app process, never as the shell, so a refusal here is what a release build gets.
 * One JSON line per finding in files/covered-probe.jsonl; refusals are recorded with the platform's exact text.
 */
class DebugCoveredProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val case = intent.getStringExtra("case").orEmpty()
        val display = intent.getIntExtra("display", -1)
        // the MCP server for the CI proof of the answers themselves
        if (case == "serve") {
            app.startForegroundService(Intent(app, McpServer::class.java))
            return
        }
        val pending = goAsync()
        thread {
            try {
                run(app, case, display)
            } catch (e: Throwable) {
                emit(app, case, "probe_error", e.toString())
            } finally {
                pending.finish()
            }
        }
    }

    private fun emit(c: Context, case: String, what: String, value: Any?) {
        val line = JSONObject().put("case", case).put("what", what).put("value", value ?: JSONObject.NULL).toString()
        Log.i("WKPROBE", line)
        File(c.filesDir, "covered-probe.jsonl").appendText(line + "\n")
    }

    private fun windows(svc: AppBotA11yService): JSONArray {
        val out = JSONArray()
        for ((display, list) in WindowInventory.displays(svc)) for (w in list) {
            val b = android.graphics.Rect().also { w.getBoundsInScreen(it) }
            val root = w.root
            out.put("d$display:${root?.packageName}:type${w.type}:${b.toShortString()}:nodes${root?.let { count(it) } ?: 0}")
        }
        return out
    }

    private fun count(n: AccessibilityNodeInfo): Int = 1 + (0 until n.childCount).sumOf { i -> n.getChild(i)?.let(::count) ?: 0 }

    private fun target() = Intent(Intent.ACTION_MAIN)
        .setComponent(ComponentName(FIXTURE, "kr.kivilab.appbot.kakaofixture.FixtureActivity"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun launch(c: Context, case: String, name: String, intent: Intent, display: Int?) {
        val options = display?.let { ActivityOptions.makeBasic().setLaunchDisplayId(it).toBundle() }
        if (display != null) {
            val am = c.getSystemService(ActivityManager::class.java)
            emit(c, case, "$name.isActivityStartAllowedOnDisplay", runCatching { am.isActivityStartAllowedOnDisplay(c, display, intent) }
                .fold({ it.toString() }, { it.toString() }))
        }
        emit(c, case, "$name.startActivity", try {
            c.startActivity(intent, options)
            "returned"
        } catch (e: Exception) {
            e.toString()
        })
    }

    private fun run(c: Context, case: String, display: Int) {
        val svc = AppBotA11yService.instance ?: return emit(c, case, "probe_error", "no accessibility service")
        emit(c, case, "sdk", Build.VERSION.SDK_INT)
        when (case) {
            "windows" -> emit(c, case, "windows", windows(svc))
            // Road 4: keep a live node, so a later call can show what it is worth once the app is covered.
            "hold" -> {
                held = svc.rootOfPackage(FIXTURE)
                emit(c, case, "held", held?.let { "nodes=${count(it)}" })
                val t0 = System.nanoTime()
                val dump = held?.let { svc.dumpTree().toString() }
                emit(c, case, "dumpTree", "chars=${dump?.length} ms=${(System.nanoTime() - t0) / 1_000_000}")
            }
            "covered" -> {
                emit(c, case, "windows", windows(svc))
                emit(c, case, "rootOfPackage", svc.rootOfPackage(FIXTURE)?.packageName?.toString())
                val h = held
                emit(c, case, "held.refresh", h?.refresh())
                emit(c, case, "held.visibleToUser", h?.isVisibleToUser)
                emit(c, case, "held.childCount", h?.childCount)
                emit(c, case, "held.firstChildReadable", h?.takeIf { it.childCount > 0 }?.getChild(0) != null)
            }
            // Road 1a: the app's own virtual display, with every flag set a normal app could ask for.
            "own-display" -> {
                val dm = c.getSystemService(DisplayManager::class.java)
                val variants = listOf(
                    "private" to 0,
                    "presentation+ownContent" to (DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY),
                    "public+ownContent" to (DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY),
                    "public" to DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC,
                    "trusted(hidden 1<<10)" to (DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or (1 shl 10)),
                )
                for ((name, flags) in variants) {
                    val reader = ImageReader.newInstance(720, 1280, PixelFormat.RGBA_8888, 2)
                    var vd: VirtualDisplay? = null
                    try {
                        vd = dm.createVirtualDisplay("wkprobe", 720, 1280, 240, reader.surface, flags)
                        val d = vd!!.display
                        emit(c, case, "$name.created", "displayId=${d.displayId} flags=0x${Integer.toHexString(d.flags)}")
                        Thread.sleep(1500)
                        emit(c, case, "$name.a11yListsDisplay", WindowInventory.displays(svc).any { it.first == d.displayId })
                        launch(c, case, "$name.otherApp", target(), d.displayId)
                        launch(c, case, "$name.systemApp", Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), d.displayId)
                        launch(c, case, "$name.ownApp", Intent(c, DebugImeFixtureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), d.displayId)
                        Thread.sleep(3000)
                        emit(c, case, "$name.windowsAfter", windows(svc))
                    } catch (e: Exception) {
                        emit(c, case, "$name.refused", e.toString())
                    } finally {
                        vd?.release()
                        reader.close()
                        Thread.sleep(1500)
                    }
                }
            }
            // Road 1b: a display the system owns (DeX / external monitor; the emulator console's multidisplay).
            "system-display" -> {
                emit(c, case, "displayFlags", "0x" + Integer.toHexString(c.getSystemService(DisplayManager::class.java).getDisplay(display)?.flags ?: -1))
                emit(c, case, "before", windows(svc))
                launch(c, case, "otherApp", target(), display)
                Thread.sleep(3000)
                emit(c, case, "after", windows(svc))
            }
            // Road 2: split screen. Records the foreground window's bounds before and after.
            "split-global" -> {
                emit(c, case, "before", windows(svc))
                emit(c, case, "GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN", svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN))
                Thread.sleep(3000)
                emit(c, case, "after", windows(svc))
            }
            "split-adjacent" -> {
                emit(c, case, "before", windows(svc))
                launch(c, case, "otherApp", target().addFlags(Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT), null)
                Thread.sleep(3000)
                emit(c, case, "after", windows(svc))
            }
            "freeform-bounds" -> {
                emit(c, case, "before", windows(svc))
                emit(c, case, "startActivity", runCatching {
                    c.startActivity(target(), ActivityOptions.makeBasic().setLaunchBounds(android.graphics.Rect(0, 0, 500, 800)).toBundle())
                    "returned"
                }.getOrElse { it.toString() })
                Thread.sleep(3000)
                emit(c, case, "after", windows(svc))
            }
        }
    }

    companion object {
        private const val FIXTURE = "com.kakao.talk"
        @Volatile private var held: AccessibilityNodeInfo? = null
    }
}
