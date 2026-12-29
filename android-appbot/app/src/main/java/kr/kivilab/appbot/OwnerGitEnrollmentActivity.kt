package kr.kivilab.appbot

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Owner-operated opt-in UI; not exported. */
class OwnerGitEnrollmentActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger()
    private var handoffId: Long? = null
    private var authorization: Future<*>? = null
    private var ownerChallenge: Pair<() -> Unit, () -> Unit>? = null
    @Volatile private var pollWake: CountDownLatch? = null

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // The single task is reused: a later prompt belongs to this screen too.
        handoffId = GitHubOwnerPrompt.request.value ?: handoffId
        GitHubOwnerPrompt.opened(handoffId)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.OWNER_GIT_RELEASE) { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        handoffId = GitHubOwnerPrompt.request.value ?: run { finish(); return }
        val config = OwnerGitWorkspace.githubSignIn ?: run { finish(); return }
        GitHubOwnerPrompt.opened(handoffId)
        showGitHub(page, config)
    }

    private fun showGitHub(page: LinearLayout, config: GitHubOwnerAuth.Config) {
        val api = GitHubOwnerAuth(config, GitHubEndpoints.current(this))
        fun label(value: String) = TextView(this).apply { text = value; page.addView(this) }
        fun button(value: String) = Button(this).apply { text = value; page.addView(this) }
        label("GitHub 계정을 연결해 사용할 테스트 브랜치 하나를 지정해 주세요. 개인 토큰은 입력하지 않아도 돼요.")
        val status = label("")
        val code = GitHubVerificationCodeView(this, status.currentTextColor).also { page.addView(it) }
        val copied = TextView(this).apply { text = "코드 복사됨"; visibility = View.GONE }.also { page.addView(it) }
        var currentCode: String? = null
        val browser = button("GitHub에서 승인").apply { visibility = View.GONE }
        val start = button("GitHub 로그인")
        val stop = button("연결 끊기")
        val cancel = button("로그인 취소").apply { isEnabled = false }
        val revokeOnline = button("GitHub 권한 관리").apply {
            setOnClickListener { openExternal("https://github.com/settings/apps/authorizations") }
        }
        revokeOnline.isEnabled = true
        fun reset(message: String, outcome: SignInOutcome? = null) {
            outcome?.let { GitHubOwnerPrompt.record(handoffId, it) }
            GitHubOwnerPrompt.setPhase(applicationContext, handoffId, OwnerPromptLedger.Phase.OWNER_APPROVAL_REQUIRED)
            status.text = message
            browser.visibility = View.GONE
            copied.visibility = View.GONE
            currentCode = null
            code.setCode(null)
            BrowserController.cancelOwnerGit()
            cancel.isEnabled = false
            start.isEnabled = true
            stop.isEnabled = true
        }
        fun cancelFlow() {
            generation.incrementAndGet()
            authorization?.cancel(true)
            authorization = null
        }
        cancel.setOnClickListener { cancelFlow(); reset("로그인을 취소했어요. 저장한 연결은 없어요.", SignInOutcome.CANCELED) }
        stop.setOnClickListener {
            cancelFlow()
            start.isEnabled = false
            stop.isEnabled = false
            worker.execute {
                val saved = runCatching { OwnerGitWorkspace.revoke(applicationContext) }.getOrDefault(false)
                runOnUiThread {
                    if (!isDestroyed) reset(if (saved)
                        "이 기기에서 연결을 끊었어요. 브랜치는 그대로예요. GitHub에서도 권한을 해제할 수 있어요."
                        else "이 기기의 연결을 지우지 못했어요.")
                }
            }
        }
        fun beginDeviceFlow() {
            val attempt = generation.incrementAndGet()
            status.text = "GitHub 인증 코드를 요청하고 있어요…"
            start.isEnabled = false
            cancel.isEnabled = true
            fun post(action: () -> Unit) {
                runOnUiThread { if (!isDestroyed && generation.get() == attempt) action() }
            }
            authorization = worker.submit {
                try {
                    val challenge = api.start()
                    post {
                        GitHubOwnerPrompt.setPhase(applicationContext, handoffId,
                            OwnerPromptLedger.Phase.GITHUB_VERIFICATION_PENDING, challenge.lifetime)
                        status.text = "아래 코드를 GitHub에 입력해 주세요."
                        currentCode = challenge.code
                        code.setCode(challenge.code)
                        copyCodeToClipboard(challenge.code)
                        copied.visibility = View.VISIBLE
                        browser.visibility = View.VISIBLE
                    }
                    val end = GitHubDevicePoll.await(challenge, { api.poll(challenge) }, { api.access(it) },
                        SystemClock::elapsedRealtime, ::waitOrWake, { generation.get() == attempt })
                    when (end) {
                        GitHubDevicePoll.End.Canceled -> Unit
                        GitHubDevicePoll.End.Declined -> post { reset("GitHub에서 로그인을 거절했어요.", SignInOutcome.DECLINED) }
                        GitHubDevicePoll.End.Expired -> post { reset("인증 코드가 만료됐어요. 다시 시도해 주세요.", SignInOutcome.EXPIRED) }
                        is GitHubDevicePoll.End.Granted -> post {
                            chooseRepository(end, attempt, status, code, browser, cancel, stop, ::reset, ::post,
                                { copied.visibility = View.GONE; currentCode = null })
                        }
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (_: Exception) {
                    post { reset("GitHub 로그인을 끝내지 못했어요. 저장한 연결은 없어요.", SignInOutcome.FAILED) }
                }
            }
        }
        // The approval page opens in AppBot's own browser; only when that cannot show it does the external browser run.
        browser.setOnClickListener {
            val value = currentCode ?: return@setOnClickListener
            val opened = BrowserController.openOwnerGitDevice(applicationContext, GitHubOwnerAuth.VERIFY_URL, value) {
                GitHubOwnerPrompt.openOwnerScreen(applicationContext)
                pollWake?.countDown()
            }
            if (!opened) openExternal(GitHubOwnerAuth.VERIFY_URL)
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
                ownerChallenge = ::beginDeviceFlow to { reset("본인 확인을 취소했어요.", SignInOutcome.CANCELED) }
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, OWNER_CONFIRM)
                } catch (_: ActivityNotFoundException) {
                    ownerChallenge = null
                    reset("이 기기에서 본인 확인을 열 수 없어요.", SignInOutcome.FAILED)
                }
            }
        }
        setContentView(ScrollView(this).apply { addView(page) })
    }

    private fun chooseRepository(granted: GitHubDevicePoll.End.Granted, attempt: Int, status: TextView,
                                 code: GitHubVerificationCodeView, browser: Button, cancel: Button, stop: Button,
                                 reset: (String, SignInOutcome?) -> Unit, post: (() -> Unit) -> Unit,
                                 clearCode: () -> Unit) {
        val repos = granted.access.repositories
        status.text = "테스트할 저장소를 선택해 주세요."
        browser.visibility = View.GONE
        clearCode()
        code.setCode(null)
        if (repos.isEmpty()) {
            val why = granted.access.refusal ?: GitHubOwnerAuth.Refusal.NO_REPOSITORY
            GitHubOwnerPrompt.record(handoffId, SignInOutcome.FAILED, why.code)
            reset(why.screen, null)
            return
        }
        GitHubOwnerPrompt.setPhase(applicationContext, handoffId, OwnerPromptLedger.Phase.REPOSITORY_SELECTION_REQUIRED)
        GitHubOwnerPrompt.grantArrived(applicationContext)
        val preferred = runCatching { OwnerGitWorkspace.rememberedGitHubRepo(applicationContext) }.getOrDefault(0L)
        val selected = intArrayOf(repos.indexOfFirst { it.id == preferred }.coerceAtLeast(0))
        cancel.isEnabled = false
        stop.isEnabled = false
        val notSaved = { reset("저장한 연결이 없어요.", SignInOutcome.CANCELED) }
        AlertDialog.Builder(this).setTitle("앱봇에 테스트 브랜치 하나 허용")
            .setSingleChoiceItems(repos.map { it.fullName }.toTypedArray(), selected[0]) { _, i -> selected[0] = i }
            .setNegativeButton("취소") { _, _ -> notSaved() }
            .setOnCancelListener { notSaved() }
            .setPositiveButton("이 저장소 연결") { _, _ ->
                GitHubOwnerPrompt.setPhase(applicationContext, handoffId, OwnerPromptLedger.Phase.SAVING)
                status.text = "GitHub 권한을 확인하고 있어요…"
                worker.execute {
                    val branch = runCatching {
                        if (generation.get() != attempt) null
                        else OwnerGitWorkspace.enrollGitHub(applicationContext, repos[selected[0]], granted.session)
                    }.getOrNull()
                    post {
                        if (branch != null) {
                            GitHubOwnerPrompt.record(handoffId, SignInOutcome.CONNECTED)
                            handoffId?.let { GitHubOwnerPrompt.clear(applicationContext, it) }
                            reset("GitHub에 연결했어요. 현재 작업 브랜치는 ${branch}예요.", null)
                        } else reset("저장소 권한을 확인하지 못했어요. 연결하지 않았어요.", SignInOutcome.FAILED)
                    }
                }
            }.show()
    }

    @Deprecated("Android device credential challenge result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != OWNER_CONFIRM) return
        val pending = ownerChallenge ?: return
        ownerChallenge = null
        if (resultCode == RESULT_OK) pending.first() else pending.second()
    }

    /** Sleeps one poll interval; the approval page in the in-app browser wakes it, so the next poll runs at once. */
    private fun waitOrWake(ms: Long) {
        val signal = CountDownLatch(1)
        pollWake = signal
        try {
            signal.await(ms, TimeUnit.MILLISECONDS)
        } finally {
            if (pollWake === signal) pollWake = null
        }
    }

    /** Copies the device code for pasting; the log only ever sees its masked form. */
    private fun copyCodeToClipboard(value: String) {
        val text = OwnerGitDeviceFlow.clipboardCode(value) ?: return
        val copied = runCatching {
            val clipboard = getSystemService(ClipboardManager::class.java) ?: return@runCatching false
            clipboard.setPrimaryClip(ClipData.newPlainText("GitHub device code", text))
            true
        }.getOrDefault(false)
        if (copied) {
            Toast.makeText(this, "코드 복사됨", Toast.LENGTH_SHORT).show()
            Log.i("OwnerGit", "device code copied (${OwnerGitDeviceFlow.masked(text)})")
        }
    }

    private fun openExternal(address: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "브라우저가 없어요.", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        if (isFinishing) handoffId?.let {
            if (authorization?.isDone == false) GitHubOwnerPrompt.record(it, SignInOutcome.CANCELED)
            GitHubOwnerPrompt.clear(applicationContext, it)
        }
        generation.incrementAndGet()
        ownerChallenge = null
        pollWake = null
        authorization?.cancel(true)
        BrowserController.cancelOwnerGit()
        worker.shutdown()
        super.onDestroy()
    }

    private companion object { const val OWNER_CONFIRM = 7115 }
}
