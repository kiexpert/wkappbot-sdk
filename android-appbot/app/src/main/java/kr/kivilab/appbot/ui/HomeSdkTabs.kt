package kr.kivilab.appbot.ui

import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kr.kivilab.appbot.BrowserController

/** Keep the existing home flow and only attach the browser after choosing the SDK tab. */
@Composable
internal fun HomeSdkTabs(activity: ComponentActivity, guide: @Composable () -> Unit) {
    var sdk by remember { mutableStateOf(false) }
    BackHandler(sdk) { sdk = false }
    Column(Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = if (sdk) 1 else 0) {
            Tab(selected = !sdk, onClick = { sdk = false },
                modifier = Modifier.testTag("appbot_guide_tab"), text = { Text("안내") })
            Tab(selected = sdk, onClick = {
                // Tapping the active tab header returns control without reloading its page.
                if (sdk) BrowserController.humanDone()
                sdk = true
            }, modifier = Modifier.testTag("appbot_sdk_tab"), text = { Text("SDK") })
        }
        Box(Modifier.weight(1f)) {
            if (sdk) SdkPage(activity) else guide()
        }
    }
}

@Composable
private fun SdkPage(activity: ComponentActivity) {
    val host = remember(activity) { FrameLayout(activity) }
    DisposableEffect(activity, host) {
        val restoreSecure = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0
        // Does not expose a signed-in browser page through Android's display capture.
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        fun mount() {
            if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
            val page = BrowserController.sdkTabView(activity)
            if (page.parent === host) return
            (page.parent as? ViewGroup)?.removeView(page)
            page.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) BrowserController.takeOver("직접 조작")
                false
            }
            host.addView(page, FrameLayout.LayoutParams(-1, -1))
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) host.post { if (host.isAttachedToWindow) mount() }
        }
        activity.lifecycle.addObserver(observer)
        mount()
        onDispose {
            activity.lifecycle.removeObserver(observer)
            host.getChildAt(0)?.setOnTouchListener(null)
            host.removeAllViews()
            if (restoreSecure) activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    AndroidView(factory = { host }, modifier = Modifier.fillMaxSize().testTag("appbot_sdk_page"))
}
