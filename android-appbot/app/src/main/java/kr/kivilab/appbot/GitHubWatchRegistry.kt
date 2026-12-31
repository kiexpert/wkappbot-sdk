package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * One local, private watch register. Only an authenticated owner-approved repository enrollment
 * may supply [Scope]. Never derive it from CLI arguments, a display name, or a webhook.
 * Registration is not a claim that the gateway or a Dot platform has subscribed.
 */
internal class GitHubWatchRegistry(private val store: Store, private val newId: () -> String = { UUID.randomUUID().toString() }) {
    interface Store { fun read(): String?; fun write(value: String): Boolean }
    data class Scope(val pairingId: String, val repoId: Long, val repo: String)
    data class Spec(val pull: Int?, val events: Set<String>)
    data class Watch(val id: String, val scope: Scope, val spec: Spec, val active: Boolean = false)
    data class Fact(val repoId: Long, val repo: String, val pull: Boolean, val number: Int, val event: String, val action: String)
    data class Reply(val ok: Boolean, val reason: String, val watch: Watch? = null)
    data class Admission(val ok:Boolean,val recipients:Set<String> = emptySet())
    private data class State(val revision: Long,val rows: List<Watch>)
    private val lock = Any()
    private val repoPattern = Regex("^[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}$")
    private val idPattern = Regex("^[A-Za-z0-9_-]{1,128}$")
    private fun validScope(s: Scope) = idPattern.matches(s.pairingId) && s.repoId > 0 && repoPattern.matches(s.repo)
    private fun validSpec(s: Spec) = (s.pull == null || s.pull > 0) && s.events.isNotEmpty() && s.events.all { it in EVENTS }
    private fun validId(s: String) = idPattern.matches(s)
    private fun sameScope(a: Scope, b: Scope) = a.pairingId == b.pairingId && a.repoId == b.repoId &&
        a.repo.equals(b.repo, ignoreCase = true)
    private fun watchJson(w: Watch) = JSONObject().put("id",w.id).put("pairingId",w.scope.pairingId)
        .put("repoId",w.scope.repoId).put("repo",w.scope.repo).put("pull",w.spec.pull ?: JSONObject.NULL)
        .put("events",JSONArray(w.spec.events.sorted())).put("active",w.active)
    private fun load(): State? = runCatching {
        val raw = store.read() ?: return@runCatching State(0,emptyList())
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return@runCatching null
        val root=JSONObject(raw)
        val revision=root.getLong("revision")
        if(revision<1||revision>MAX_REVISION)return@runCatching null
        val a = root.getJSONArray("watches")
        if (a.length() > MAX_WATCHES) return@runCatching null
        val rows = (0 until a.length()).map { i ->
            val o=a.getJSONObject(i); val events=o.getJSONArray("events")
            if(events.length()>EVENTS.size) return@runCatching null
            val spec=Spec(if(o.isNull("pull")) null else o.getInt("pull"),(0 until events.length()).map{events.getString(it)}.toSet())
            Watch(o.getString("id"),Scope(o.getString("pairingId"),o.getLong("repoId"),o.getString("repo")),spec,o.getBoolean("active"))
        }
        if(rows.any{!validId(it.id)||!validScope(it.scope)||!validSpec(it.spec)} || rows.map{it.id}.distinct().size!=rows.size)
            return@runCatching null
        State(revision,rows)
    }.getOrNull()
    private fun save(state: State): Boolean = runCatching {
        if(state.revision<1||state.revision>MAX_REVISION)return@runCatching false
        val raw=JSONObject().put("revision",state.revision).put("watches",JSONArray(state.rows.map(::watchJson))).toString()
        raw.toByteArray(Charsets.UTF_8).size<=MAX_BYTES && store.write(raw)
    }.getOrDefault(false)

    /** Scope is an existing verified owner enrollment and the requesting AI's own approved pairing. */
    fun register(scope: Scope?, spec: Spec): Reply = synchronized(lock) {
        if(scope==null || !validScope(scope)) return@synchronized Reply(false,"owner_scope_required")
        if(!validSpec(spec)) return@synchronized Reply(false,"invalid_filter")
        val state=load() ?: return@synchronized Reply(false,"store_unavailable")
        val rows=state.rows
        rows.firstOrNull{sameScope(it.scope,scope)&&it.spec==spec}?.let{return@synchronized Reply(true,"existing",it)}
        if(rows.size>=MAX_WATCHES) return@synchronized Reply(false,"watch_limit")
        val watch=Watch(newId(),scope,spec)
        if(!validId(watch.id)||rows.any{it.id==watch.id})return@synchronized Reply(false,"id_unavailable")
        if(!save(State(state.revision+1,rows+watch)))return@synchronized Reply(false,"store_unavailable")
        Reply(true,"pending_webhook",watch)
    }
    fun list(pairingId: String?): List<Watch>? = synchronized(lock) {
        if(pairingId==null || !validId(pairingId))return@synchronized null
        load()?.rows?.filter{it.scope.pairingId==pairingId}
    }
    fun remove(pairingId: String?, id: String): Reply = synchronized(lock) {
        if(pairingId==null || !validId(pairingId) || !validId(id))return@synchronized Reply(false,"owner_scope_required")
        val state=load() ?: return@synchronized Reply(false,"store_unavailable")
        val rows=state.rows
        val row=rows.firstOrNull{it.id==id&&it.scope.pairingId==pairingId}?:return@synchronized Reply(false,"not_found")
        if(!save(State(state.revision+1,rows.filter{it.id!=id})))return@synchronized Reply(false,"store_unavailable")
        Reply(true,"removed",row)
    }

    /** Explicitly revoked pairing IDs only, never infer revocation from temporary absence. */
    fun removePairings(ids:Set<String>):Reply = synchronized(lock) {
        if(ids.any{!validId(it)})return@synchronized Reply(false,"invalid_pairing")
        val state=load()?:return@synchronized Reply(false,"store_unavailable")
        val kept=state.rows.filterNot{it.scope.pairingId in ids}
        if(kept.size==state.rows.size) {
            if(state.revision>0 && !save(state))return@synchronized Reply(false,"store_unavailable")
            return@synchronized Reply(true,"already_absent")
        }
        if(!save(state.copy(revision=state.revision+1,rows=kept)))return@synchronized Reply(false,"store_unavailable")
        Reply(true,"removed")
    }

    /**
     * Called ONLY from the existing authenticated bridge's verified GitHub notice route,
     * after its HMAC/owner repository rule check. Pairing registry is independently current.
     * A failed persistence or corrupt store yields no recipients. Never match names only.
     */
    fun acceptVerifiedFact(f: Fact, registered: Set<String>, enqueue: (String)->Boolean = {true}): Admission = synchronized(lock) {
        if(f.repoId<=0||!repoPattern.matches(f.repo)||f.number<=0 || !f.pull || f.event !in EVENTS ||
            f.action !in ACTIONS.getValue(f.event)) return@synchronized Admission(false)
        val state=load()?:return@synchronized Admission(false)
        val rows=state.rows
        val interested=rows.filter{w->w.scope.repoId==f.repoId &&
            w.scope.repo.equals(f.repo,ignoreCase=true) && (w.spec.pull==null||w.spec.pull==f.number) && f.event in w.spec.events}
        if(interested.isEmpty())return@synchronized Admission(true)
        val matching=interested.filter{it.scope.pairingId in registered}
        // Temporary grant expiry and explicit revocation are not safely distinguishable here.
        // Keep the event retryable until the pairing returns or the owner removes the stale watch.
        if(matching.isEmpty())return@synchronized Admission(false)
        val ids=matching.map{it.id}.toSet()
        if(matching.any{!it.active}&&!save(state.copy(rows=rows.map{if(it.id in ids)it.copy(active=true) else it})))return@synchronized Admission(false)
        val recipients=matching.map{it.scope.pairingId}.toSet()
        // Registry lock stays held through enqueue; mailbox methods never call registry.
        val delivered=recipients.map{enqueue(it)}.all{it}
        Admission(delivered && matching.size==interested.size,recipients)
    }

    /** Owner phone UI only; never expose this through the caller-scoped MCP list. */
    internal fun ownerRows():List<Watch>?=synchronized(lock){load()?.rows}

    /** Existing owner bridge only: an authenticated transport sends this, not caller-supplied JSON. */
    fun snapshot(nonce: String, epoch: String): JSONObject? = synchronized(lock) {
        if(!Regex("^[A-Za-z0-9_-]{16,80}$").matches(nonce)||!Regex("^[A-Za-z0-9_-]{16,80}$").matches(epoch))return@synchronized null
        val state=load()?:return@synchronized null
        val interests=state.rows.map{w->JSONObject().put("repo",w.scope.repo.lowercase(java.util.Locale.ROOT))
            .put("repoId",w.scope.repoId).put("pull",w.spec.pull ?: JSONObject.NULL)
            .put("events",JSONArray(w.spec.events.sorted()))}.distinctBy{it.toString()}
        JSONObject().put("type","watch_sync").put("epoch",epoch).put("revision",state.revision).put("nonce",nonce)
            .put("rows",JSONArray(interests))
    }

    companion object {
        const val MAX_WATCHES=64
        const val MAX_BYTES=65536
        const val MAX_REVISION=9007199254740991L
        val ACTIONS=mapOf("pull_request" to setOf("opened","reopened","ready_for_review","closed","synchronize"),
            "issue_comment" to setOf("created"),"pull_request_review" to setOf("submitted"),
            "pull_request_review_comment" to setOf("created"))
        val EVENTS=ACTIONS.keys
        /** Explicitly reject fields the facts-only webhook cannot verify. */
        fun parseSpec(args: JSONObject): Spec?=runCatching {
            val keys=args.keys().asSequence().toSet()
            if(keys.any{it !in setOf("pull","events")})return@runCatching null
            val pull=if(args.has("pull")) {
                val p=args.get("pull"); if(p !is Int || p<=0)return@runCatching null;p
            } else null
            val a=args.getJSONArray("events")
            if(a.length()==0||a.length()>EVENTS.size)return@runCatching null
            val events=(0 until a.length()).map{a.get(it) as? String ?: return@runCatching null}.toSet()
            if(events.size!=a.length()||!events.all{it in EVENTS})return@runCatching null
            Spec(pull,events)
        }.getOrNull()
    }
}
