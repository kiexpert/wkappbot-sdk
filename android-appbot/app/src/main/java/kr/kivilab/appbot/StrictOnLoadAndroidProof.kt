package kr.kivilab.appbot

import android.content.Context
import android.content.pm.ApplicationInfo
import org.json.JSONObject

/** Disposable local proof only. No production-required IDs or catalog. */
internal object StrictOnLoadAndroidProof {
    fun create(context: Context): RequiredSkillBootstrap? {
        if (!BuildConfig.STRICT_ONLOAD_ANDROID_PROOF ||
            (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0
        ) return null
        // The opt-in APK has its own package and its fixture asset is not in ordinary APKs.
        // If the fixture is absent or corrupt during proof, remain enabled with no usable manifest.
        val fixture = try {
            context.assets.open("strict-onload-android-proof.json").bufferedReader(Charsets.UTF_8)
                .use { JSONObject(it.readText()) }
        } catch (_: Exception) { null }
        val version = fixture?.optString("version").orEmpty()
        val raw = fixture?.optJSONObject("skills")
        val bodies = raw?.let { skills ->
            skills.keys().asSequence().mapNotNull { key ->
                (skills.opt(key) as? String)?.takeIf { it.isNotBlank() && it.length <= 32_768 }?.let { key to it }
            }.toMap()
        }.orEmpty()
        val gate = RequiredSkillOnLoad()
        if (raw != null && bodies.size == raw.length()) {
            gate.installManifest(RequiredSkillOnLoad.Manifest.fromConfig(version, bodies.keys.toList()))
        }
        return RequiredSkillBootstrap(gate, object : RequiredSkillBootstrap.LocalCatalog {
            override fun fullText(id: String): String? = bodies[id]
            override fun search(query: List<String>) = bodies.keys
                .filter { key -> query.any { word -> key.contains(word, ignoreCase = true) } }
                .sorted().joinToString("\n")
        }, enabled = true)
    }
}
