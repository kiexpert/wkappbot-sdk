package kr.kivilab.appbot

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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
    private var deviceCode: String? = null
    private var signInClient = ""
    @Volatile private var pollWake: CountDownLatch? = null
    private var statusLine: TextView? = null
    private var pageRetries = 0

    private var inFront = false

    override fun onResume() {
        super.onResume()
        inFront = true
    }

    override fun onPause() {
        inFront = false
        super.onPause()
    }

    /** AppBot's own page needs a separate WebView directory (Android 9+); older phones use their browser. */
    private fun openApprovalPage() {
        if (deviceCode == null) return
        if (Build.VERSION.SDK_INT < 28) { openExternal(GitHubOwnerAuth.VERIFY_URL); return }
        if (openInApp(null)) { pageRetries = 0; return }
        // Android 9+ never leaves the app here: retry inside it a few times, with one line on the screen.
        if (pageRetries++ < PAGE_RETRIES) {
            statusLine?.text = "GitHub 페이지를 앱 안에서 다시 열고 있어요."
            window.decorView.postDelayed({ openApprovalPage() }, PAGE_RETRY_MS)
        } else statusLine?.text = "GitHub 페이지를 앱 안에서 열지 못했어요. 다시 눌러 주세요."
    }

    /** Opens [target] (null = the device-code page) inside AppBot's own sign-in page; Android 9+ only. */
    private fun openInApp(target: String?): Boolean {
        val run = OwnerSignInCodeRuns.issue()
        return OwnerSignInPage.open(SystemClock.elapsedRealtime()) {
            startActivityForResult(Intent(this, OwnerSignInPageActivity::class.java)
                .putExtra(OwnerSignInPageActivity.EXTRA_CODE, deviceCode)
                .putExtra(OwnerSignInPageActivity.EXTRA_CLIENT, signInClient)
                .putExtra(OwnerSignInCodeBridge.EXTRA_RUN, run)
                .putExtra(OwnerSignInPageActivity.EXTRA_PAGE, target), SIGN_IN_PAGE)
        }
    }

    /** The permission page opens in the same in-app sign-in page on Android 9+; Android 8 uses the outside browser. */
    private fun openManagement() {
        if (Build.VERSION.SDK_INT < 28) { openExternal(GITHUB_PERMISSIONS); return }
        if (!openInApp(GITHUB_PERMISSIONS)) statusLine?.text = "GitHub 권한 페이지를 앱 안에서 열지 못했어요."
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // The single task is reused: a later prompt belongs to this screen too.
        handoffId = GitHubOwnerPrompt.request.value ?: handoffId
        GitHubOwnerPrompt.opened(handoffId)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!OwnerGitWorkspace.signInBuild) { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        handoffId = GitHubOwnerPrompt.request.value ?: run { finish(); return }
        val config = OwnerGitWorkspace.githubSignIn ?: run { finish(); return }
        GitHubOwnerPrompt.opened(handoffId)
        showGitHub(page, config)
    }

    private fun showGitHub(page: LinearLayout, config: GitHubOwnerAuth.Config) {
        val api = GitHubOwnerAuth(config, GitHubEndpoints.current(this))
        signInClient = config.clientId
        fun label(value: String) = TextView(this).apply { text = value; page.addView(this) }
        fun button(value: String) = Button(this).apply { text = value; page.addView(this) }
        label("GitHub에 로그인하면 앱봇이 쓸 저장소가 모두 선택된 채로 보여요. 한 번 누르면 연결돼요. 토큰은 입력하지 않아요.")
        val status = label("").also { statusLine = it }
        val code = GitHubVerificationCodeView(this, status.currentTextColor).also { page.addView(it) }
        val browser = button("GitHub에서 승인").apply { visibility = View.GONE }
        val external = button("다른 브라우저에서 승인").apply { visibility = View.GONE }
        val start = button("GitHub 로그인")
        val stop = button("연결 끊기")
        val cancel = button("로그인 취소").apply { isEnabled = false }
        val revokeOnline = button("GitHub 권한 관리").apply {
            setOnClickListener { openManagement() }
        }
        revokeOnline.isEnabled = true
        external.setOnClickListener { openExternal(GitHubOwnerAuth.VERIFY_URL) }
        browser.setOnClickListener { openApprovalPage() }
        fun reset(message: String, outcome: SignInOutcome? = null) {
            outcome?.let { GitHubOwnerPrompt.record(handoffId, it) }
            GitHubOwnerPrompt.setPhase(applicationContext, handoffId, OwnerPromptLedger.Phase.OWNER_APPROVAL_REQUIRED)
            status.text = message
            browser.visibility = View.GONE
            external.visibility = View.GONE
            deviceCode = null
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
                        code.setCode(challenge.code)
                        deviceCode = challenge.code
                        browser.visibility = View.VISIBLE
                        // The other-browser button exists only where the outside browser is the sole option (Android 8).
                        external.visibility = if (Build.VERSION.SDK_INT < 28) View.VISIBLE else View.GONE
                        // The owner just pressed sign-in: go on to the page. The buttons stay for a retry.
                        if (inFront) openApprovalPage()
                    }
                    val end = GitHubDevicePoll.await(challenge, { api.poll(challenge) }, { api.access(it) },
                        SystemClock::elapsedRealtime, ::awaitApproval, { generation.get() == attempt })
                    when (end) {
                        GitHubDevicePoll.End.Canceled -> Unit
                        GitHubDevicePoll.End.Declined -> post { reset("GitHub에서 로그인을 거절했어요.", SignInOutcome.DECLINED) }
                        GitHubDevicePoll.End.Expired -> post { reset("인증 코드가 만료됐어요. 다시 시도해 주세요.", SignInOutcome.EXPIRED) }
                        is GitHubDevicePoll.End.Granted -> post {
                            finishActivity(SIGN_IN_PAGE) // if still open: the repository list comes to the front
                            external.visibility = View.GONE
                            deviceCode = null
                            chooseRepository(end, attempt, status, code, browser, cancel, stop, ::reset, ::post)
                        }
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (_: Exception) {
                    post { reset("GitHub 로그인을 끝내지 못했어요. 저장한 연결은 없어요.", SignInOutcome.FAILED) }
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
                                 reset: (String, SignInOutcome?) -> Unit, post: (() -> Unit) -> Unit) {
        val repos = granted.access.repositories
        status.text = "저장소를 확인하고 연결해 주세요."
        browser.visibility = View.GONE
        code.setCode(null)
        if (repos.isEmpty()) {
            val why = granted.access.refusal ?: GitHubOwnerAuth.Refusal.NO_REPOSITORY
            GitHubOwnerPrompt.record(handoffId, SignInOutcome.FAILED, why.code)
            reset(why.screen, null)
            return
        }
        GitHubOwnerPrompt.setPhase(applicationContext, handoffId, OwnerPromptLedger.Phase.REPOSITORY_SELECTION_REQUIRED)
        GitHubOwnerPrompt.grantArrived(applicationContext)
        // Every offered repository is ticked from the start; the owner may untick.
        val ticked = BooleanArray(repos.size) { true }
        cancel.isEnabled = false
        stop.isEnabled = false
        val notSaved = { reset("저장한 연결이 없어요.", SignInOutcome.CANCELED) }
        val dialog = AlertDialog.Builder(this).setTitle("앱봇에 허용할 저장소")
            .setMultiChoiceItems(repos.map { it.fullName }.toTypedArray(), ticked) { shown, i, on ->
                ticked[i] = on
                (shown as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = ticked.any { it }
            }
            .setNegativeButton("취소") { _, _ -> notSaved() }
            .setOnCancelListener { notSaved() }
            .setPositiveButton("선택한 저장소 연결") { _, _ ->
                GitHubOwnerPrompt.setPhase(applicationContext, handoffId, OwnerPromptLedger.Phase.SAVING)
                status.text = "GitHub 권한을 확인하고 있어요…"
                worker.execute {
                    val enrolled = runCatching {
                        if (generation.get() != attempt) null
                        else OwnerGitWorkspace.enrollGitHub(applicationContext, repos.filterIndexed { i, _ -> ticked[i] }, granted.session)
                    }.getOrNull()
                    post {
                        if (enrolled != null) {
                            GitHubOwnerPrompt.record(handoffId, SignInOutcome.CONNECTED)
                            handoffId?.let { GitHubOwnerPrompt.clear(applicationContext, it) }
                            reset("GitHub에 연결했어요. 저장소 ${enrolled.size}개를 쓸 수 있어요.", null)
                        } else reset("저장소 권한을 확인하지 못했어요. 연결하지 않았어요.", SignInOutcome.FAILED)
                    }
                }
            }.create()
        dialog.show()
    }

    @Deprecated("Android device credential challenge result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == SIGN_IN_PAGE) {
            OwnerSignInPage.closed()
            if (resultCode == RESULT_OK) pollWake?.countDown() // the approved page: ask GitHub now
            return
        }
        if (requestCode != OWNER_CONFIRM) return
        val pending = ownerChallenge ?: return
        ownerChallenge = null
        if (resultCode == RESULT_OK) pending.first() else pending.second()
    }

    /** The wait between polls, cut short when the sign-in page reports the approval. */
    private fun awaitApproval(millis: Long) {
        val signal = CountDownLatch(1)
        pollWake = signal
        signal.await(millis, TimeUnit.MILLISECONDS)
    }

    private fun openExternal(address: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "브라우저가 없어요.", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        if (isFinishing) OwnerSignInPage.closed()
        if (isFinishing) handoffId?.let {
            if (authorization?.isDone == false) GitHubOwnerPrompt.record(it, SignInOutcome.CANCELED)
            GitHubOwnerPrompt.clear(applicationContext, it)
        }
        generation.incrementAndGet()
        ownerChallenge = null
        authorization?.cancel(true)
        worker.shutdown()
        super.onDestroy()
    }

    private companion object {
        const val OWNER_CONFIRM = 7115; const val SIGN_IN_PAGE = 7116
        const val PAGE_RETRIES = 3; const val PAGE_RETRY_MS = 1_000L
        const val GITHUB_PERMISSIONS = "https://github.com/settings/apps/authorizations"
    }
}
