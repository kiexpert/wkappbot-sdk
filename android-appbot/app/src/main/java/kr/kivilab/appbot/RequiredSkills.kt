package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * The skills a session must have read before an action tool runs. ONE list, owned by the gateway Worker (GET /skills/required) and cached by the phone, so
 * both gate on the same thing: [version] names the list (it changes when an id is added or a skill's content changes), and each id carries the content [hash]
 * of the skill as the gateway serves it. Pure Kotlin (no Android types).
 */
class RequiredSkills(val version: String, val skills: Map<String, String>) {
    fun toJson(): JSONObject = JSONObject().put("version", version).put("skills", JSONArray().also { a ->
        skills.forEach { (id, hash) -> a.put(JSONObject().put("id", id).put("hash", hash)) } })

    companion object {
        private val VERSION = Regex("[A-Za-z0-9._-]{1,40}")
        private val ID = Regex("[A-Za-z0-9._-]{1,120}")
        private val HASH = Regex("[0-9a-f]{64}")
        const val MAX_SKILLS = 16

        /** The list from the gateway's JSON, or null when it is malformed (a bad list is never half-applied). */
        fun parse(text: String): RequiredSkills? = runCatching {
            val o = JSONObject(text)
            val version = o.getString("version")
            val arr = o.getJSONArray("skills")
            if (!VERSION.matches(version) || arr.length() > MAX_SKILLS) return null
            val map = LinkedHashMap<String, String>()
            for (i in 0 until arr.length()) {
                val s = arr.getJSONObject(i)
                val id = s.getString("id"); val hash = s.getString("hash")
                if (!ID.matches(id) || !HASH.matches(hash) || id in map) return null
                map[id] = hash
            }
            RequiredSkills(version, map)
        }.getOrNull()
    }
}
