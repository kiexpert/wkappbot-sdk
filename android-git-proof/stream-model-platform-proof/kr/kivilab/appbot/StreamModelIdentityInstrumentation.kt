package kr.kivilab.appbot

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import kr.kivilab.appbot.ui.OfflineWhisperSession
import kr.kivilab.appbot.ui.StreamModelIntegrity
import org.json.JSONObject

/** Test APK only: disposable emulator; synthetic files; no mic/model/JNI access. */
class StreamModelIdentityInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        val result = Bundle()
        var root: Path? = null
        try {
            val app = targetContext
            check(app.packageName == "kr.kivilab.appbot.debug")
            check(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
            check(Build.HARDWARE in listOf("ranchu","goldfish"))
            check(app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            val temp = Files.createTempDirectory(app.noBackupFilesDir.toPath(), "stream-identity-proof-")
            root = temp
            val bytes = listOf("encoder-fixture","decoder-fixture","joiner-fixture","tokens-fixture").map { it.toByteArray() }
            val models = bytes.map {
                OfflineWhisperSession.Model(it.size.toLong(),
                    MessageDigest.getInstance("SHA-256").digest(it).joinToString("") { b -> "%02x".format(b) })
            }
            val paths = models.map { temp.resolve(it.sha256 + ".model") }
            paths.forEachIndexed { i,p -> Files.write(p,bytes[i]) }
            val keys = paths.all { Files.readAttributes(it,BasicFileAttributes::class.java,NOFOLLOW_LINKS).fileKey()!=null }
            val changedTimes = paths.all { changed(it)!=null }
            val strong = keys && changedTimes
            val gate = StreamModelIntegrity()
            val original = gate.filesState(temp,models)
            check(original == if(strong) StreamModelIntegrity.FilesState.VERIFIED
                else StreamModelIntegrity.FilesState.VERIFIED_IDENTITY_UNAVAILABLE)
            var created=0
            val handle=gate.createVerified(temp,models,{ supplied ->
                check(strong && supplied==paths); created++;7
            },{ error("Unchanged synthetic files discarded") })
            check(if(strong) handle==7 && created==1 else handle==null && created==0)
            var replacementDiscarded=false
            if(strong){
                val rejected=gate.createVerified(temp,models,{
                    val replacement=temp.resolve("replacement")
                    Files.write(replacement,bytes[0]);Files.move(replacement,paths[0],REPLACE_EXISTING);9
                },{ check(it==9); replacementDiscarded=true })
                check(rejected==null && replacementDiscarded)
                check(gate.filesState(temp,models)==StreamModelIntegrity.FilesState.VERIFIED)
            }
            val oldModified=Files.getLastModifiedTime(paths[0])
            Thread.sleep(1100) // cross even whole-second change-time granularity
            val corrupt=bytes[0].copyOf().also { it[0]=(it[0].toInt() xor 1).toByte() }
            Files.write(paths[0],corrupt);Files.setLastModifiedTime(paths[0],oldModified)
            check(gate.filesState(temp,models)==StreamModelIntegrity.FilesState.INVALID_OR_MISSING)
            check(gate.createVerified<Int>(temp,models,{ error("Corrupt bytes reached surrogate create") },{ error("Corrupt surrogate discarded") })==null)
            check(app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            val payload=JSONObject().put("api",Build.VERSION.SDK_INT).put("file_key_available",keys)
                .put("ctime_available",changedTimes).put("files_state",original.name)
                .put("surrogate_created",created==1).put("replacement_discarded",replacementDiscarded)
                .put("corruption_rejected",true).put("mic_permission",false).put("actual_jni_loaded",false)
            // Cleanup before either result; never touch real offline-models.
            check(cleanup(temp)) { "Synthetic fixture cleanup failed" }
            root=null
            payload.put("cleanup",true)
            result.putString("stream","\nSTREAM_MODEL_PLATFORM_PROOF_JSON: $payload\n")
            finish(Activity.RESULT_OK,result)
        } catch (e:Throwable){
            val cleaned=root?.let { cleanup(it) } ?: true
            result.putString("stream","\nFAIL: stream model platform proof ${e.javaClass.simpleName}; cleanup=${if(cleaned) "ok" else "FAILED"}\n")
            finish(Activity.RESULT_CANCELED,result)
        }
    }

    private fun cleanup(temp:Path):Boolean=try {
        if (Files.exists(temp,NOFOLLOW_LINKS)) {
            Files.list(temp).use { files -> files.forEach { Files.deleteIfExists(it) } }
            Files.deleteIfExists(temp)
        }
        !Files.exists(temp,NOFOLLOW_LINKS)
    } catch (_:IOException) { false }
    catch (_:SecurityException) { false }

    private fun changed(path:Path):FileTime?=try{Files.getAttribute(path,"unix:ctime",NOFOLLOW_LINKS) as? FileTime}
    catch(_:UnsupportedOperationException){null}
    catch(_:IllegalArgumentException){null}
    catch(_:IOException){null}
}
