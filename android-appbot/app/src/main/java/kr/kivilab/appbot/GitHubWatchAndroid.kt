package kr.kivilab.appbot

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.concurrent.thread

/** Private registration state. A remote AI can propose only for its own verified pairing. */
internal object GitHubWatchAndroid {
    data class Draft(val id:String,val pairing:AiPairing,val scope:GitHubWatchRegistry.Scope,val spec:GitHubWatchRegistry.Spec,val revokeId:String?=null)
    @Volatile private var instance:GitHubWatchRegistry?=null
    private val pending=LinkedHashMap<String,Draft>()
    private const val MAX_PENDING=16
    fun registry(ctx:Context):GitHubWatchRegistry=instance?:synchronized(this){
        instance?:GitHubWatchRegistry(object:GitHubWatchRegistry.Store{
            private val prefs by lazy {
                val c=ctx.applicationContext
                EncryptedSharedPreferences.create(c,"github_watch_registry",
                    MasterKey.Builder(c).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
            }
            override fun read()=prefs.getString("watches",null)
            override fun write(value:String)=prefs.edit().putString("watches",value).commit()
        }).also{instance=it}
    }
    private fun failure(reason:String)=JSONObject().put("ok",false).put("reason",reason)
    private fun row(w:GitHubWatchRegistry.Watch)=JSONObject().put("id",w.id).put("repo",w.scope.repo)
        .put("repoId",w.scope.repoId).put("pull",w.spec.pull?:JSONObject.NULL)
        .put("events",JSONArray(w.spec.events.sorted())).put("state",if(w.active)"webhook_observed" else "pending_webhook")
    fun call(ctx:Context, pairing:AiPairing, name:String, args:JSONObject):JSONObject {
        return when(name){
            "github_watch_list" -> {
                if(args.length()!=0)return failure("invalid_arguments")
                val rows=registry(ctx).list(pairing.id)?:return failure("store_unavailable")
                JSONObject().put("ok",true).put("watches",JSONArray(rows.map(::row)))
                    .put("gatewaySync",DeviceBridge.watchSyncState)
            }
            "github_unwatch" -> {
                if(args.length()!=1 || args.opt("id") !is String)return failure("invalid_arguments")
                val result=registry(ctx).remove(pairing.id,args.getString("id"))
                if(result.ok)DeviceBridge.notifyWatchesChanged(ctx)
                JSONObject().put("ok",result.ok).put("reason",result.reason)
            }
            "github_watch" -> {
                val repo=args.opt("repo") as? String ?:return failure("invalid_arguments")
                if(!Regex("^[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}$").matches(repo))return failure("invalid_arguments")
                val filters=JSONObject(args.toString()).also{it.remove("repo")}
                val spec=GitHubWatchRegistry.parseSpec(filters)?:return failure("unsupported_or_invalid_filter")
                val verified=OwnerGitWorkspace.verifyWatchRepo(ctx,repo)
                if(!verified.optBoolean("ok"))return failure("owner_repository_not_verified")
                val scope=GitHubWatchRegistry.Scope(pairing.id,verified.getLong("repoId"),verified.getString("repo"))
                val mine=registry(ctx).list(pairing.id)?:return failure("store_unavailable")
                val existing=mine.firstOrNull{it.scope==scope&&it.spec==spec}
                if(existing!=null){DeviceBridge.notifyWatchesChanged(ctx);return JSONObject().put("ok",true).put("watch",row(existing))}
                val draft=synchronized(this){
                    pending.values.firstOrNull{it.scope==scope&&it.spec==spec&&it.revokeId==null}?:run {
                        if(pending.size>=MAX_PENDING)return failure("pending_limit")
                        Draft(UUID.randomUUID().toString(),pairing,scope,spec).also{pending[it.id]=it}
                    }
                }
                JSONObject().put("ok",false).put("reason","owner_confirmation_required").put("requestId",draft.id)
                    .put("remedy","Open Connected AIs > GitHub watches on the phone and confirm the exact repository and filters with the screen lock.")
            }
            else -> failure("unknown_watch_tool")
        }
    }
    /** Local owner UI can inspect and request revocation of any watch; confirmation still needs screen lock. */
    fun ownerRows(ctx:Context)=registry(ctx).ownerRows().orEmpty()
    fun requestOwnerRemoval(ctx:Context,id:String):String? {
        val watch=registry(ctx).ownerRows()?.firstOrNull{it.id==id}?:return null
        val pairing=AiNotificationTools.registeredPairings(ctx).firstOrNull{it.id==watch.scope.pairingId}
            ?:AiPairing(watch.scope.pairingId,"revoked pairing")
        return synchronized(this){
            pending.values.firstOrNull{it.revokeId==id}?.id ?: run{
                if(pending.size>=MAX_PENDING)return@synchronized null
                Draft(UUID.randomUUID().toString(),pairing,watch.scope,watch.spec,id).also{pending[it.id]=it}.id
            }
        }
    }
    @Synchronized fun drafts():List<Draft> = pending.values.toList()
    @Synchronized fun draft(id:String)=pending[id]
    @Synchronized fun deny(id:String){pending.remove(id)}
    fun approvalIntent(ctx:Context,id:String)=Intent(ctx,OwnerWatchConsentActivity::class.java).putExtra("watch",id)
    /** Only the non-exported screen-lock activity calls after a successful exact approval. Reverify authorization before commit. */
    fun confirm(ctx:Context,id:String):Boolean {
        val draft=synchronized(this){pending.remove(id)}?:return false
        if(draft.revokeId!=null) {
            val result=registry(ctx).remove(draft.pairing.id,draft.revokeId)
            if(result.ok)DeviceBridge.notifyWatchesChanged(ctx)
            return result.ok
        }
        if(draft.pairing.id !in AiNotificationTools.registeredPairings(ctx).map{it.id})return false
        val verified=OwnerGitWorkspace.verifyWatchRepo(ctx,draft.scope.repo)
        if(!verified.optBoolean("ok") || verified.optLong("repoId")!=draft.scope.repoId ||
            verified.optString("repo")!=draft.scope.repo)return false
        val result=registry(ctx).register(draft.scope,draft.spec)
        if(result.ok)DeviceBridge.notifyWatchesChanged(ctx)
        return result.ok
    }
}

/** A remote accessibility tap must not approve itself. No lock, no grant. No external activity export. */
class OwnerWatchConsentActivity:Activity(){
    private var id=""
    private var asked=false
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        id=savedInstanceState?.getString("id")?:intent.getStringExtra("watch").orEmpty()
        asked=savedInstanceState?.getBoolean("asked")?:false
        val draft=GitHubWatchAndroid.draft(id)?:run{finish();return}
        val page=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(32,48,32,32)}
        fun label(text:String){page.addView(TextView(this).apply{this.text=text;textSize=16f})}
        label(if(draft.revokeId==null)"Approve GitHub watch" else "Revoke GitHub watch")
        label("Recipient: "+draft.pairing.name+" · "+draft.pairing.id.takeLast(6))
        label(draft.scope.repo+" (#"+draft.scope.repoId+")")
        label(draft.spec.pull?.let{"PR #$it"}?:"All pull requests")
        label(draft.spec.events.sorted().joinToString(", "))
        label(if(draft.revokeId==null)"Only facts are sent to this registered pairing. No titles, bodies or comments." else "Stop new notices for this exact watch.")
        page.addView(Button(this).apply{text="Confirm with screen lock";filterTouchesWhenObscured=true;setOnClickListener{confirmLock()}})
        page.addView(Button(this).apply{text="Deny";setOnClickListener{GitHubWatchAndroid.deny(id);finish()}})
        setContentView(page)
    }
    @Suppress("DEPRECATION")
    private fun confirmLock(){
        if(asked||GitHubWatchAndroid.draft(id)==null)return
        val guard=getSystemService(KeyguardManager::class.java)
        val intent=if(guard.isDeviceSecure)guard.createConfirmDeviceCredentialIntent("Approve GitHub watch","Confirm the watch shown on the phone") else null
        if(intent==null){Toast.makeText(this,"A screen lock is required",Toast.LENGTH_LONG).show();return}
        asked=true
        startActivityForResult(intent,1)
    }
    override fun onSaveInstanceState(outState:Bundle){super.onSaveInstanceState(outState);outState.putString("id",id);outState.putBoolean("asked",asked)}
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode!=1||!asked)return
        asked=false
        if(resultCode!=RESULT_OK)return
        val exact=id
        thread(name="github-watch-approval",isDaemon=true){
            val ok=GitHubWatchAndroid.confirm(applicationContext,exact)
            runOnUiThread{Toast.makeText(this,if(ok)"Watch updated" else "Watch not changed",Toast.LENGTH_LONG).show();finish()}
        }
    }
}
