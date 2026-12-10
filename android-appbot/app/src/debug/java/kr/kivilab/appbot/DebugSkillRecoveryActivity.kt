package kr.kivilab.appbot

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

/** Debug-only local restore lab. It does not expose documents or writes over MCP. */
class DebugSkillRecoveryActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val buttons = mutableListOf<Button>()
    private lateinit var store: SkillRecoveryStore
    private lateinit var autoBackup: DebugSkillAutoBackup
    private lateinit var backupStatus: TextView
    private lateinit var skillId: EditText
    private lateinit var base: EditText
    private lateinit var edited: EditText
    private lateinit var status: TextView
    private var loadedId: String? = null
    private var head: String? = null
    private var pending: SkillRecoveryStore.Preview? = null
    private var previewInput: List<String>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SkillRecoveryStore(this)
        autoBackup = DebugSkillAutoBackup(this)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        fun field(label: String, initial: String, lines: Int) = EditText(this).apply {
            hint = label
            setText(initial)
            minLines = lines
            contentDescription = label
            body.addView(this)
        }
        fun button(label: String, action: () -> Unit) {
            val item = Button(this).apply { text = label; setOnClickListener { action() } }
            buttons += item
            body.addView(item)
        }
        skillId = field("Exact skill ID", "fixture/local-skill", 1)
        base = field("Original or current catalog skill JSON", "{}", 3)
        edited = field("Local skill JSON", "{}", 4)
        status = TextView(this).apply { setTextIsSelectable(true) }
        button("Load local history") {
            val id = skillId.text.toString().trim()
            work({ store.load(id) }) { value ->
                loadedId = id
                head = value?.head
                pending = null
                base.setText(SkillRecoveryStore.fieldsText(value?.edit?.base.orEmpty()))
                edited.setText(SkillRecoveryStore.fieldsText(value?.edit?.fields.orEmpty()))
                status.text = if (value == null) "No local edit yet" else "Local revision ${value.head.take(12)}"
            }
        }
        button("Commit local edit") {
            val id = skillId.text.toString().trim()
            if (id != loadedId) { status.text = "Load this skill ID first"; return@button }
            val original = base.text.toString()
            val update = edited.text.toString()
            val expected = head
            work({
                val previous = store.load(id)?.edit
                val edit = SkillRecoveryStore.Edit(id, previous?.base ?: SkillRecoveryStore.parseFields(original),
                    SkillRecoveryStore.parseFields(update))
                val revision = store.save(edit, expected)
                revision to autoBackup.afterCommit(store, id, expected, revision)
            }) { (newHead, backup) ->
                head = newHead
                pending = null
                status.text = "Local revision ${newHead.take(12)}" + backupNote(backup)
                showBackupState()
            }
        }
        backupStatus = TextView(this)
        body.addView(backupStatus)
        button("Choose Documents folder and enable auto-backup") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, SafStore.pickerHint("documents")), ENABLE_AUTO_BACKUP)
        }
        button("Turn off auto-backup") {
            work({ autoBackup.disable() }) {
                status.text = "Auto-backup turned off. Existing snapshots were kept."
                showBackupState()
            }
        }
        button("Choose backup folder and export") {
            if (skillId.text.toString().trim() != loadedId || head == null) {
                status.text = "Load a committed skill first"
                return@button
            }
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION), EXPORT)
        }
        button("Choose backup file and preview restore") {
            pending = null
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/json")
                .addCategory(Intent.CATEGORY_OPENABLE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, SafStore.pickerHint("documents")), IMPORT)
        }
        button("Apply conflict-free preview") {
            val selected = pending
            if (selected == null || selected.edit.id != skillId.text.toString().trim() ||
                selected.result.conflicts.isNotEmpty() ||
                previewInput != listOf(base.text.toString(), edited.text.toString())) {
                status.text = "Choose a conflict-free preview for this skill first"
                return@button
            }
            work({
                val revision = store.apply(selected)
                revision to autoBackup.afterCommit(store, selected.edit.id, selected.expectedHead, revision)
            }) { (revision, backup) ->
                loadedId = selected.edit.id
                head = revision
                pending = null
                base.setText(SkillRecoveryStore.fieldsText(selected.edit.base))
                edited.setText(SkillRecoveryStore.fieldsText(selected.edit.fields))
                status.text = "Restored local revision ${revision.take(12)}" + backupNote(backup)
                showBackupState()
            }
        }
        body.addView(status)
        setContentView(ScrollView(this).apply { addView(body) })
        showBackupState()
    }

    private fun showBackupState() {
        backupStatus.text = when (autoBackup.state()) {
            DebugSkillAutoBackup.State.OFF -> "Auto-backup off. Opt in to save each new local revision to a folder you choose."
            DebugSkillAutoBackup.State.ON -> "Auto-backup on. New local revisions create new snapshots in the chosen folder."
            DebugSkillAutoBackup.State.NO_GRANT -> "Auto-backup paused. Folder access was removed; turn it off before choosing again."
        }
    }

    private fun backupNote(outcome: DebugSkillAutoBackup.Result) = when (outcome) {
        DebugSkillAutoBackup.Result.NO_WRITE -> ""
        DebugSkillAutoBackup.Result.VERIFIED -> ". Automatic backup created and verified."
        DebugSkillAutoBackup.Result.NO_GRANT -> ". Local revision saved; no backup: folder access was removed."
        DebugSkillAutoBackup.Result.FAILED -> ". Local revision saved; automatic backup could not be verified."
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (result != RESULT_OK) return
        val incoming = data ?: return
        val uri = incoming.data ?: return
        val id = skillId.text.toString().trim()
        when (request) {
            ENABLE_AUTO_BACKUP -> work({ autoBackup.enable(uri, incoming.flags) }) {
                status.text = "Auto-backup enabled. No snapshot has been written yet."
                showBackupState()
            }
            EXPORT -> if (id == loadedId) work({ store.exportNew(id, uri) }) {
                status.text = "Backup created and verified"
            }
            IMPORT -> {
                val catalog = base.text.toString()
                val localDraft = edited.text.toString()
                work({
                    val latest = store.load(id)?.edit?.fields.orEmpty()
                    check(latest == SkillRecoveryStore.parseFields(localDraft)) {
                        "Commit local changes before restoring a backup"
                    }
                    store.preview(id, SkillRecoveryStore.parseFields(catalog), store.importDocument(uri))
                }) { preview ->
                    pending = preview
                    previewInput = listOf(catalog, localDraft)
                    val conflicts = preview.result.conflicts.entries.joinToString("\n") { (field, detail) ->
                        "$field: local=${detail.local}; backup=${detail.incoming}"
                    }
                    status.text = if (conflicts.isEmpty())
                        "Preview only. Apply to commit.\n${SkillRecoveryStore.fieldsText(preview.edit.fields)}"
                    else "Not applied. Both versions are preserved.\n$conflicts"
                }
            }
        }
    }

    private fun <T> work(job: () -> T, done: (T) -> Unit) {
        buttons.forEach { it.isEnabled = false }
        listOf(skillId, base, edited).forEach { it.isEnabled = false }
        worker.execute {
            val outcome = runCatching { job() }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                buttons.forEach { it.isEnabled = true }
                listOf(skillId, base, edited).forEach { it.isEnabled = true }
                outcome.onSuccess(done).onFailure { status.text = "No change applied: ${it.message.orEmpty()}" }
            }
        }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val EXPORT = 710
        private const val IMPORT = 711
        private const val ENABLE_AUTO_BACKUP = 712
    }
}
