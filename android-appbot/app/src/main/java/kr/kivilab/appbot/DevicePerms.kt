package kr.kivilab.appbot

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject

/** Runtime permissions the phone tools can ask for in context: notifications and media read. */
object DevicePerms {
    /** Short name -> the runtime permission that applies on this Android version (null when none does). */
    fun resolve(name: String): String? = when (name.lowercase()) {
        "notifications" -> if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null
        "media_images" -> if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
        "media_video" -> if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE
        "media_audio" -> if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        else -> null
    }

    private val NAMES = listOf("notifications", "media_images", "media_video", "media_audio")

    private fun state(ctx: Context, name: String): String {
        val p = resolve(name) ?: return "not_required"
        return if (ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) "granted" else "denied"
    }

    /** granted, denied or not_required for each permission this app can request. */
    fun status(ctx: Context): String {
        val o = JSONObject()
        for (n in NAMES) o.put(n, state(ctx, n))
        return JSONObject().put("ok", true).put("permissions", o).toString()
    }

    /** Open the one-tap system permission dialog for a name from status(). */
    fun launchRequest(ctx: Context, name: String): String {
        val p = resolve(name) ?: return JSONObject().put("ok", false)
            .put("error", "unknown or not required on this Android version: $name; use one of $NAMES").toString()
        if (ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) {
            return JSONObject().put("ok", true).put("name", name).put("state", "granted").toString()
        }
        // One system dialog at a time: begin()/finished() are owned here only; while a request
        // screen is still open (auto request or perm_request), another call answers launched:false
        // instead of stacking a second popup.
        if (!PermAutoRequest.begin()) {
            return JSONObject().put("ok", true).put("name", name).put("launched", false).put("state", "denied").toString()
        }
        val launched = try {
            ctx.startActivity(Intent(ctx, PermRequestActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("name", name))
            true
        } catch (_: Exception) {
            PermAutoRequest.finished()
            false
        }
        return JSONObject().put("ok", true).put("name", name).put("launched", launched).put("state", "denied").toString()
    }
}
