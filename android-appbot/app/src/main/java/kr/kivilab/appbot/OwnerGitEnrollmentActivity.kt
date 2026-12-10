package kr.kivilab.appbot

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

/** Owner-operated opt-in UI; not exported. */
class OwnerGitEnrollmentActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.OWNER_GIT_RELEASE) { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        fun addText(value: String) = TextView(this).apply { text = value; page.addView(this) }
        fun field(label: String, secret: Boolean = false) = EditText(this).apply {
            hint = label
            isSingleLine = true
            isSaveEnabled = false
            if (secret) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
                setLongClickable(false)
            }
            page.addView(this)
        }
        addText("AppBot Git lab: enroll only a separate test repository. Device Bridge clients can commit and push to the shown test branch after enrollment. Main is never a push destination.")
        val repo = field("GitHub owner/repository")
        val branch = field("Test branch slug")
        val token = field("Fine-grained repo-only token", true)
        val status = addText("")
        val arm = Button(this).apply { text = "Enroll isolated test branch" }
        val stop = Button(this).apply { text = "Revoke Git enrollment" }
        page.addView(arm)
        page.addView(stop)
        fun run(action: () -> Boolean, ok: String) {
            arm.isEnabled = false
            stop.isEnabled = false
            worker.execute {
                val result = runCatching(action).getOrDefault(false)
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    status.text = if (result) ok else "No change. Check repository, branch and token format."
                    arm.isEnabled = true
                    stop.isEnabled = true
                }
            }
        }
        arm.setOnClickListener {
            val selectedRepo = repo.text.toString().trim()
            val selectedBranch = branch.text.toString().trim()
            if (!selectedRepo.matches(Regex("[A-Za-z0-9_/-]{3,120}")) ||
                !selectedBranch.matches(Regex("[A-Za-z0-9_-]{1,48}"))) {
                status.text = "Enter a repository and test branch slug."
                return@setOnClickListener
            }
            AlertDialog.Builder(this).setTitle("Allow AppBot Git writes?")
                .setMessage("Repository: $selectedRepo\nOnly refs/heads/appbot-test/$selectedBranch\nUse a fine-grained token authorized only for this test repository.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Allow this test branch") { _, _ ->
                    val credential = token.text.toString().trim()
                    token.text.clear()
                    run({ OwnerGitWorkspace.enroll(applicationContext, selectedRepo, selectedBranch, credential) },
                        "Enrolled. No remote write has occurred.")
                }.show()
        }
        stop.setOnClickListener {
            run({ OwnerGitWorkspace.revoke(applicationContext) }, "Enrollment revoked. Existing repos and branches were kept.")
        }
        setContentView(ScrollView(this).apply { addView(page) })
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }
}
