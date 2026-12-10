package kr.kivilab.appbot

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import java.io.File

/** CI fixture only. The shell driver uninstalls/reinstalls a disposable debug app between phases. */
class SkillRecoveryInstrumentation : Instrumentation() {
    private var phase: String? = null
    private var snapshot: String? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        phase = arguments?.getString("phase")
        snapshot = arguments?.getString("snapshot")
        start()
    }

    override fun onStart() {
        val report = Bundle()
        try {
            val ctx = targetContext
            val store = SkillRecoveryStore(ctx)
            val id = "fixture/reinstall"
            val backup = File(ctx.cacheDir, "skill-recovery-fixture.json")
            fun fields(value: String) = SkillRecoveryStore.parseFields(value)
            val original = fields("""{"title":"original","steps":["old"],"remove":"yes"}""")
            val edits = fields("""{"title":"original","steps":["kept across uninstall"]}""")
            if (phase == "seed") {
                check(store.load(id) == null)
                val edit = SkillRecoveryStore.Edit(id, original, edits)
                val head = store.save(edit, null)
                check(store.load(id)?.head == head)
                backup.writeBytes(SkillRecoveryStore.encode(checkNotNull(store.load(id)).edit))
                report.putString("stream", "\nPASS: debug app committed the local skill and exported its portable checkpoint\n")
            } else if (phase == "restore") {
                check(store.load(id) == null) { "Expected a fresh app after uninstall" }
                val lab = startActivitySync(Intent(ctx, DebugSkillRecoveryActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                check(lab is DebugSkillRecoveryActivity)
                val saved = SkillRecoveryStore.decode(backup.readBytes())
                val updatedCatalog = fields("""{"title":"new catalog title","steps":["old"],"remove":"yes"}""")
                val clean = store.preview(id, updatedCatalog, saved)
                check(clean.result.conflicts.isEmpty())
                check(store.load(id) == null) { "Preview must not write" }
                val head = store.apply(clean)
                check(store.load(id)?.edit?.fields == fields(
                    """{"title":"new catalog title","steps":["kept across uninstall"]}"""))
                check(store.apply(store.preview(id, updatedCatalog, saved)) == head) { "Repeat restore changed HEAD" }
                val collision = SkillRecoveryStore.Edit(id, original, fields("""{"steps":["backup collision"]}"""))
                val conflict = store.preview(id, updatedCatalog, collision)
                check(conflict.result.conflicts["steps"]?.local == """["kept across uninstall"]""")
                check(conflict.result.conflicts["steps"]?.incoming == """["backup collision"]""")
                check(runCatching { store.apply(conflict) }.isFailure && store.load(id)?.head == head)
                check(runCatching { fields("""{"steps":[],"steps":[]}""") }.isFailure)
                check(runCatching { store.preview("fixture/other", updatedCatalog, saved) }.isFailure)
                report.putString("stream", "\nPASS: restored skill after actual debug APK reinstall; verified merge, conflict preservation and no duplicate commit\n")
            } else if (phase == "saf-backup") {
                SkillSafPickerProof(this).backup()
                report.putString("stream", "\nPASS: real Documents picker, opt-in changed commits and revoked grant\n")
            } else if (phase == "saf-restore") {
                SkillSafPickerProof(this).restore(checkNotNull(snapshot))
                report.putString("stream", "\nPASS: real Documents file picker, preview, and explicit Apply after reinstall\n")
            } else {
                error("Specify seed, restore, saf-backup or saf-restore phase")
            }
            finish(Activity.RESULT_OK, report)
        } catch (e: Throwable) {
            report.putString("stream", "\nFAIL: skill recovery proof: ${e.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED, report)
        }
    }
}
