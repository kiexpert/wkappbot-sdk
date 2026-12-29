package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * The repositories one owner sign-in covers. Each keeps its own checkout identity and working branch; none of this is
 * secret. [current] is the one the native Git verbs work on. No Android type, so it is unit-tested.
 */
internal data class OwnerGitBindings(val entries: List<Entry>, val current: String?) {
    /** [branch] may be null or [exact] false for an entry carried over from an older app. */
    data class Entry(val repo: String, val id: Long, val branch: String?, val exact: Boolean, val legacy: String?, val lease: String?)

    fun find(repo: String): Entry? = entries.firstOrNull { it.repo == repo }
    fun byId(id: Long): Entry? = entries.firstOrNull { it.id == id }
    fun selected(): Entry? = current?.let(::find) ?: entries.firstOrNull()
    fun use(repo: String): OwnerGitBindings? = find(repo)?.let { copy(current = it.repo) }
    fun with(entry: Entry): OwnerGitBindings = copy(entries = entries.map { if (it.repo == entry.repo) entry else it })

    /**
     * The bindings after the owner ticked [chosen]: a repository seen before keeps its checkout and branch, a new one
     * gets its own from [newLease] and [newBranch]; an unticked one is gone. The current repository stays if ticked.
     */
    fun enroll(chosen: List<Pair<Long, String>>, newLease: () -> String, newBranch: () -> String): OwnerGitBindings {
        val next = chosen.map { (id, name) ->
            val old = entries.firstOrNull { it.id == id && it.repo == name }
            Entry(name, id, old?.branch ?: newBranch(), old?.branch == null || old.exact,
                old?.legacy ?: old?.branch?.takeIf { !old.exact }, old?.lease ?: newLease())
        }
        return OwnerGitBindings(next, current?.takeIf { c -> next.any { it.repo == c } } ?: next.firstOrNull()?.repo)
    }

    fun encode(): String = JSONObject().put("current", current ?: JSONObject.NULL).put("entries", JSONArray().also { list ->
        entries.forEach {
            list.put(JSONObject().put("repo", it.repo).put("id", it.id).put("branch", it.branch ?: JSONObject.NULL)
                .put("exact", it.exact).put("legacy", it.legacy ?: JSONObject.NULL).put("lease", it.lease ?: JSONObject.NULL))
        }
    }).toString()

    companion object {
        val EMPTY = OwnerGitBindings(emptyList(), null)

        /** null when the stored text is not readable: then nothing is enrolled, never a guess. */
        fun decode(text: String): OwnerGitBindings? = runCatching {
            val o = JSONObject(text)
            fun JSONObject.text(key: String) = if (isNull(key)) null else getString(key)
            val list = o.getJSONArray("entries")
            OwnerGitBindings((0 until list.length()).map { list.getJSONObject(it) }.map {
                Entry(it.getString("repo"), it.getLong("id"), it.text("branch"), it.getBoolean("exact"), it.text("legacy"), it.text("lease"))
            }, o.text("current"))
        }.getOrNull()

        /** The single enrollment an older app saved, as a list of one. */
        fun single(repo: String?, id: Long, branch: String?, exact: Boolean, legacy: String?, lease: String?): OwnerGitBindings =
            if (repo.isNullOrEmpty()) EMPTY else OwnerGitBindings(listOf(Entry(repo, id, branch, exact, legacy, lease)), repo)
    }
}
