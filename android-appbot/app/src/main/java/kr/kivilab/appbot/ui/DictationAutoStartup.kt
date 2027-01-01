package kr.kivilab.appbot.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kr.kivilab.appbot.BuildConfig
import kr.kivilab.appbot.DeviceChecks
import kr.kivilab.appbot.McpServer

internal object DictationAutoStartup {
    private const val PREFS = "dictation_preferences"
    private const val ENABLED = "start_on_open"
    private const val EXTERNAL_ASR = "external_asr_opt_in"
    internal enum class Setup { IDLE, MODELS, CONNECTION, FAILED_MODEL, FAILED_START }
    var setup by mutableStateOf(Setup.IDLE)
        private set
    var revision by mutableStateOf(0)
        private set

    /** Call from Activity.onCreate before setContent creates the first composition snapshot.
     * The object delegates are created once outside any abandoned composition. This performs
     * no preference write, microphone action, service request or model loading. */
    fun initializeBeforeComposition() {
        revision
        setup
    }

    fun enabled(context: Context): Boolean {
        revision // Observe a new preference write in Compose.
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply()
        setup = Setup.IDLE
        revision++
    }

    fun stop(context: Context) {
        // Disable rearming before stopping, even if preparation hasn't reached the microphone.
        setEnabled(context, false)
        McpServer.instance?.stopDictationCanary()
    }

    /** Explicit owner opt-in for the earlier external sentence models (whisper.cpp + SenseVoice/Zipformer + fusion).
     * Default OFF: the default capture is the pure wkhush acoustic path with no external ASR/LM intervention.
     * Takes effect at the next capture start. */
    fun externalAsrEnabled(context: Context): Boolean {
        revision // Observe a new preference write in Compose.
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(EXTERNAL_ASR, false)
    }

    fun setExternalAsrEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(EXTERNAL_ASR, enabled).apply()
        revision++
    }

    @Composable
    fun Run(owner: ComponentActivity, foreground: Boolean) {
        val request = revision
        LaunchedEffect(owner, foreground, request) {
            try {
                if (!BuildConfig.OFFLINE_DICTATION || !foreground || !enabled(owner) ||
                    !McpServer.offlineDictationEngineAvailable() ||
                    owner.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
                    !DeviceChecks.hasNotificationPermission(owner)
                ) return@LaunchedEffect
                if (McpServer.instance?.dictationCanaryPhase?.let { it != DictationForegroundGate.Phase.OFF } == true) {
                    return@LaunchedEffect
                }
                setup = Setup.MODELS
                if (!DictationCanaryModels.prepareInstalled(owner.applicationContext, externalAsrEnabled(owner))) {
                    if (revision == request && enabled(owner)) setup = Setup.FAILED_MODEL
                    return@LaunchedEffect
                }

                if (!DictationStartupPolicy.mayContinue(request, revision, enabled(owner))) return@LaunchedEffect
                setup = Setup.CONNECTION
                var requestedService = false
                // Allow the activity to regain focus after the normal Android permission dialogue.
                // Do not start from a receiver, a background worker, a remote command or a different app.
                repeat(40) {
                    if (!DictationStartupPolicy.mayContinue(request, revision, enabled(owner)) ||
                        owner.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
                        !DeviceChecks.hasNotificationPermission(owner)
                    ) return@LaunchedEffect
                    if (owner.hasWindowFocus()) {
                        val service = McpServer.instance
                        if (service?.running == true) {
                            setup = if (service.startDictationCanary(owner)) Setup.IDLE else Setup.FAILED_START
                            return@LaunchedEffect
                        }
                        if (service == null && !requestedService) {
                            requestedService = true
                            try {
                                owner.startForegroundService(Intent(owner, McpServer::class.java))
                            } catch (_: IllegalStateException) {
                                setup = Setup.FAILED_START
                                return@LaunchedEffect
                            } catch (_: SecurityException) {
                                setup = Setup.FAILED_START
                                return@LaunchedEffect
                            }
                        }
                    }
                    delay(250)
                }
                if (enabled(owner)) setup = Setup.FAILED_START
            } finally {
                if (revision == request && (setup == Setup.MODELS || setup == Setup.CONNECTION)) {
                    setup = Setup.IDLE
                }
            }
        }
    }
}
