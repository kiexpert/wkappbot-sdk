package kr.kivilab.appbot.ui

import android.content.Context
import android.content.ContextWrapper
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.State
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kr.kivilab.appbot.BuildConfig
import kr.kivilab.appbot.McpServer
import kotlinx.coroutines.delay

private tailrec fun Context.orientationOwner(): ComponentActivity? =
    if (this is ComponentActivity) this else if (this is ContextWrapper && baseContext !== this)
        baseContext.orientationOwner() else null

/** Display-only. No microphone access, geographic location, stored sensor data, or
 * background sampling. Screen disposal, focus/lifecycle change and existing mic
 * authority loss clear the sample. No spatial audio evidence means orientation only. */
@Composable
internal fun rememberDictationOrientation(enabled: Boolean): State<DictationOrientationSample?> {
    val owner = LocalContext.current.orientationOwner()
    val sample = remember(owner, enabled) { mutableStateOf<DictationOrientationObservation?>(null) }
    LaunchedEffect(owner, enabled) {
        if (!enabled || !BuildConfig.OFFLINE_DICTATION || owner == null) return@LaunchedEffect
        val manager = owner.getSystemService(SensorManager::class.java) ?: return@LaunchedEffect
        val controller = DictationOrientationDisplay(owner, manager) { sample.value = it }
        val lifecycle = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY)
                controller.stop()
            else if (event == Lifecycle.Event.ON_RESUME) controller.tick()
        }
        val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (focused) controller.tick() else controller.stop()
        }
        val view = owner.window.decorView
        val tree = view.viewTreeObserver
        owner.lifecycle.addObserver(lifecycle)
        tree.addOnWindowFocusChangeListener(focus)
        try {
            while (true) {
                controller.tick()
                delay(100)
            }
        } finally {
            owner.lifecycle.removeObserver(lifecycle)
            if (tree.isAlive) tree.removeOnWindowFocusChangeListener(focus)
            else view.viewTreeObserver.removeOnWindowFocusChangeListener(focus)
            controller.stop()
        }
    }
    // The caller keeps the State object, not its value. Reading at draw time
    // invalidates only the reference background, not transcript composition.
    return remember(owner, enabled, sample) {
        object : State<DictationOrientationSample?> {
            override val value: DictationOrientationSample?
                get() {
                    val observed = sample.value
                    if (!enabled || owner == null || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                        !owner.hasWindowFocus()) return null
                    val service = McpServer.instance ?: return null
                    return observed?.current(service, service.dictationActiveDisplayEpoch(), SystemClock.elapsedRealtimeNanos())
                }
        }
    }
}

private class DictationOrientationDisplay(
    private val owner: ComponentActivity,
    private val manager: SensorManager,
    private val publish: (DictationOrientationObservation?) -> Unit,
) {
    // Everything runs on the owner UI looper. Epoch is local and never persisted.
    private data class Session(val service: McpServer, val epoch: Long)
    private val observer = DictationOrientationObserver()
    private var session: Session? = null
    private var listener: SensorEventListener? = null

    private fun current(): Session? {
        if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !owner.hasWindowFocus()) return null
        val service = McpServer.instance ?: return null
        return service.dictationActiveDisplayEpoch()?.let { Session(service, it) }
    }

    fun tick() {
        val active = current()
        if (active == null) { stop(); return }
        if (active != session) {
            stop()
            session = active
            // Game vector is relative and avoids magnetometer heading. Standard
            // vector is fallback; outputs are session-relative, including the level frame.
            val types = intArrayOf(Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR)
            for (type in types) {
                val sensor = runCatching { manager.getDefaultSensor(type) }.getOrNull() ?: continue
                val started = SystemClock.elapsedRealtimeNanos()
                val candidate = object : SensorEventListener {
                    override fun onSensorChanged(event: SensorEvent) {
                        if (listener !== this) return
                        if (current() != active) { stop(); return }
                        if (event.sensor !== sensor) return
                        if (type == Sensor.TYPE_ROTATION_VECTOR && event.accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) {
                            observer.clear()
                            publish(null)
                            return
                        }
                        @Suppress("DEPRECATION") // minSdk 26, current display orientation (not natural screen)
                        val rotation = owner.windowManager.defaultDisplay.rotation
                        val measured = observer.observe(event.values, event.timestamp, SystemClock.elapsedRealtimeNanos(), started, rotation,
                            gravityReferenced = type == Sensor.TYPE_GAME_ROTATION_VECTOR || type == Sensor.TYPE_ROTATION_VECTOR)
                        publish(measured?.takeIf { current() == active }?.let {
                            DictationOrientationObservation(active.service, active.epoch, it)
                        })
                    }
                    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {
                        if (listener === this && sensor.type == Sensor.TYPE_ROTATION_VECTOR &&
                            accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) {
                            observer.clear()
                            publish(null)
                        }
                    }
                }
                listener = candidate
                if (runCatching { manager.registerListener(candidate, sensor, SensorManager.SENSOR_DELAY_UI) }.getOrDefault(false)) break
                listener = null
                runCatching { manager.unregisterListener(candidate) }
            }
        }
        publish(observer.snapshot(SystemClock.elapsedRealtimeNanos())?.takeIf { current() == active }?.let {
            DictationOrientationObservation(active.service, active.epoch, it)
        })
    }

    fun stop() {
        val previous = listener
        listener = null
        session = null
        if (previous != null) runCatching { manager.unregisterListener(previous) }
        observer.clear()
        publish(null)
    }
}
