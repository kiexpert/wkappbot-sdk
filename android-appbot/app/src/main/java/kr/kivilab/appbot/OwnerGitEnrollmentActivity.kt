package kr.kivilab.appbot

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

/** Owner-operated opt-in UI; not exported. */
class OwnerGitEnrollmentActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger()
    private var handoffId: Long? = null
    private var authorization: Future<*>? = null
    private var ownerChallenge: Pair<() -> Unit, () -> Unit>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.OWNER_GIT_RELEASE) { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        handoffId = GitHubOwnerPrompt.request.value ?: run { finish(); return }
        val config = OwnerGitWorkspace.githubSignIn ?: run { finish(); return }
        showGitHub(page, config)
    }

    private fun showGitHub(page: LinearLayout, config: GitHubOwnerAuth.Config) {
        val api = GitHubOwnerAuth(config)
        fun label(value: String) = TextView(this).apply { text = value; page.addView(this) }
        fun button(value: String) = Button(this).apply { text = value; page.addView(this) }
        label("GitHub 계정을 연결해 사용할 테스트 브랜치 하나를 지정해 주세요. 개인 토큰은 입력하지 않아도 돼요.")
        val status = label("")
        val code = GitHubVerificationCodeView(this, status.currentTextColor).also { page.addView(it) }
        val browser = button("GitHub에서 승인하기").apply { visibility = View.GONE }
        val start = button("Sign in to GitHub")
        val stop = button("Disconnect GitHub on this device")
        val cancel = button("Cancel sign-in").apply { isEnabled = false }
        val revokeOnline = button("Manage GitHub authorization").apply {
            setOnClickListener { openExternal("https://github.com/settings/apps/authorizations") }
        }
        revokeOnline.isEnabled = true
        browser.setOnClickListener { openExternal(GitHubOwnerAuth.VERIFY_URL) }
        fun reset(message: String) {
            GitHubOwnerPrompt.setPhase(handoffId, GitHubOwnerPrompt.Phase.OWNER_APPROVAL_REQUIRED)
            status.text = message
            browser.visibility = View.GONE
            code.setCode(null)
            cancel.isEnabled = false
            start.isEnabled = true
            stop.isEnabled = true
        }
        fun cancelFlow() {
            generation.incrementAndGet()
            authorization?.cancel(true)
            authorization = null
        }
        cancel.setOnClickListener { cancelFlow(); reset("Sign-in canceled. No new enrollment was saved.") }
        stop.setOnClickListener {
            cancelFlow()
            start.isEnabled = false
            stop.isEnabled = false
            worker.execute {
                val saved = runCatching { OwnerGitWorkspace.revoke(applicationContext) }.getOrDefault(false)
                runOnUiThread {
                    if (!isDestroyed) reset(if (saved)
                        "Disconnected on this device. Existing branches were kept. You can also revoke the app on GitHub."
                        else "Could not clear the local connection.")
                }
            }
        }
        fun beginDeviceFlow() {
            val attempt = generation.incrementAndGet()
            status.text = "Requesting a short GitHub verification code…"
            start.isEnabled = false
            cancel.isEnabled = true
            fun post(action: () -> Unit) {
                runOnUiThread { if (!isDestroyed && generation.get() == attempt) action() }
            }
            authorization = worker.submit {
                try {
                    val epoch = OwnerGitWorkspace.deviceFlowEpoch()
                    val challenge = api.start()
                    post {
                        GitHubOwnerPrompt.setPhase(handoffId, GitHubOwnerPrompt.Phase.GITHUB_VERIFICATION_PENDING)
                        status.text = "Enter the displayed code on GitHub."
                        code.setCode(challenge.code)
                        browser.visibility = View.VISIBLE
                    }
                    val until = SystemClock.elapsedRealtime() + challenge.lifetime * 1000L
                    var interval = challenge.interval
                    while (generation.get() == attempt) {
                        val wait = interval * 1000L
                        if (SystemClock.elapsedRealtime() + wait >= until) break
                        Thread.sleep(wait)
                        if (generation.get() != attempt || SystemClock.elapsedRealtime() >= until) break
                        when (val reply = api.poll(challenge)) {
                            GitHubOwnerAuth.Poll.Pending -> Unit
                            GitHubOwnerAuth.Poll.SlowDown -> interval += 5
                            GitHubOwnerAuth.Poll.Expired -> break
                            GitHubOwnerAuth.Poll.Denied -> {
                                post { reset("GitHub sign-in was declined.") }
                                return@submit
                            }
                            is GitHubOwnerAuth.Poll.Granted -> {
                                val repos = api.repositories(reply.session)
                                post {
                                    status.text = "테스트할 저장소를 선택해 주세요."
                                    browser.visibility = View.GONE
                                    code.setCode(null)
                                    if (repos.isEmpty()) { reset("No approved writable repository is available."); return@post }
                                    GitHubOwnerPrompt.setPhase(handoffId, GitHubOwnerPrompt.Phase.REPOSITORY_SELECTION_REQUIRED)
                                    val preferred = runCatching { OwnerGitWorkspace.rememberedGitHubRepo(applicationContext) }
                                        .getOrDefault(0L)
                                    val selected = intArrayOf(repos.indexOfFirst { it.id == preferred }.coerceAtLeast(0))
                                    cancel.isEnabled = false
                                    stop.isEnabled = false
                                    AlertDialog.Builder(this).setTitle("앱봇에 테스트 브랜치 하나 허용")
                                        .setSingleChoiceItems(repos.map { it.fullName }.toTypedArray(), selected[0]) { _, i -> selected[0] = i }
                                        .setNegativeButton("Cancel") { _, _ -> reset("No new enrollment was saved.") }
                                        .setOnCancelListener { reset("No new enrollment was saved.") }
                                        .setPositiveButton("이 저장소 연결") { _, _ ->
                                            GitHubOwnerPrompt.setPhase(handoffId, GitHubOwnerPrompt.Phase.SAVING)
                                            status.text = "Verifying GitHub access…"
                                            worker.execute {
                                                val branch = runCatching {
                                                    if (generation.get() != attempt) null
                                                    else OwnerGitWorkspace.enrollGitHub(applicationContext, repos[selected[0]], reply.session, epoch)
                                                }.getOrNull()
                                                post {
                                                    if (branch != null) {
                                                        handoffId?.let { GitHubOwnerPrompt.clear(applicationContext, it) }
                                                        reset("GitHub에 연결했어요. 현재 작업 브랜치는 ${branch}예요.")
                                                    } else reset("저장소 권한을 확인하지 못했어요. 연결하지 않았어요.")
                                                }
                                            }
                                        }.show()
                                }
                                return@submit
                            }
                        }
                    }
                    post { reset("GitHub verification expired. Try again.") }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (_: Exception) {
                    post { reset("GitHub sign-in could not be completed. No new enrollment was saved.") }
                }
            }
        }
        start.setOnClickListener {
            val keyguard = getSystemService(KeyguardManager::class.java)
            @Suppress("DEPRECATION")
            val intent = keyguard.createConfirmDeviceCredentialIntent("GitHub 로그인",
                "GitHub 계정을 연결하려면 이 기기에서 본인 확인을 해 주세요.")
            if (intent == null || !keyguard.isDeviceSecure) {
                // No mandatory WKAppBot screen-lock policy. GitHub still requests owner authorization.
                beginDeviceFlow()
            } else {
                start.isEnabled = false
                ownerChallenge = ::beginDeviceFlow to { reset("Owner verification canceled.") }
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, OWNER_CONFIRM)
                } catch (_: ActivityNotFoundException) {
                    ownerChallenge = null
                    reset("Android owner verification is unavailable.")
                }
            }
        }
        setContentView(ScrollView(this).apply { addView(page) })
    }

    @Deprecated("Android device credential challenge result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != OWNER_CONFIRM) return
        val pending = ownerChallenge ?: return
        ownerChallenge = null
        if (resultCode == RESULT_OK) pending.first() else pending.second()
    }

    private fun openExternal(address: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "No browser is available.", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        if (isFinishing) handoffId?.let { GitHubOwnerPrompt.clear(applicationContext, it) }

        generation.incrementAndGet()
        ownerChallenge = null
        authorization?.cancel(true)
        worker.shutdown()
        super.onDestroy()
    }

    private companion object { const val OWNER_CONFIRM = 7115 }
}
