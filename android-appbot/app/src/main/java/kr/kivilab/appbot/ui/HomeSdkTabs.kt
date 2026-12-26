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
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.TextButton
import androidx.compose.material3.Button
import androidx.compose.runtime.key
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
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
import kr.kivilab.appbot.GitHubOwnerPrompt
import kr.kivilab.appbot.OwnPage

/** Keep the existing home flow and only attach the browser after choosing the SDK tab. */
@Composable
internal fun HomeSdkTabs(
    activity: ComponentActivity,
    onLeaveGuide: () -> Unit,
    guide: @Composable () -> Unit,
) {
    var selected by remember { mutableStateOf(0) } // 안내=0, SDK=-1, extra pages > 0.
    val gitRequest by GitHubOwnerPrompt.request.collectAsState()
    LaunchedEffect(gitRequest) {
        if (gitRequest != null) {
            onLeaveGuide()
            selected = -1
        }
    }
    val extra = BrowserController.extraTabs
    val extraIndex = extra.indexOfFirst { it.id == selected }
    val selectedIndex = when (selected) {
        0 -> 0
        -1 -> 1
        else -> if (extraIndex >= 0) extraIndex + 2 else 1
    }
    val onGuide = selected == 0
    SideEffect { OwnPage.current.report(OwnPage.GUIDE_TAB, onGuide) }
    BackHandler(selected != 0) { selected = 0 }
    Column(Modifier.fillMaxSize()) {
        ScrollableTabRow(selectedTabIndex = selectedIndex, edgePadding = 0.dp) {
            Tab(selected = selected == 0, onClick = { selected = 0 },
                modifier = Modifier.testTag("appbot_guide_tab"), text = { Text("안내") })
            Tab(selected = selectedIndex == 1, onClick = {
                onLeaveGuide()
                if (selected == -1 && gitRequest == null) BrowserController.humanDone()
                selected = -1
            }, modifier = Modifier.testTag("appbot_sdk_tab"), text = { Text(if (gitRequest == null) "1 SDK" else "GitHub 로그인") })
            extra.forEach { tab ->
                key(tab.id) {
                    Tab(selected = selected == tab.id, onClick = {
                        onLeaveGuide()
                        if (selected == tab.id) BrowserController.resumeExtraTab(tab.id)
                        BrowserController.selectExtraTab(tab.id)
                        selected = tab.id
                    }, modifier = Modifier.testTag("appbot_web_tab_${tab.id}"), text = { Text("${tab.id} ${tab.label}") })
                }
            }
        }
        if (extraIndex >= 0) TextButton(onClick = {
            BrowserController.closeExtraTab(selected)
            selected = -1
        }) { Text("탭 닫기") }
        Box(Modifier.weight(1f)) {
            if (selected == 0) guide()
            else if (selected == -1 && gitRequest != null) GitHubSignInHandoff(activity)
            else key(selected, BrowserController.sdkGeneration) { SdkPage(activity, extra.getOrNull(extraIndex)?.id) }
        }
    }
}

@Composable
private fun SdkPage(activity: ComponentActivity, extraId: Int?) {
    val host = remember(activity) { FrameLayout(activity) }
    DisposableEffect(activity, host) {
        val restoreSecure = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0
        // Does not expose a signed-in browser page through Android's display capture.
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        fun mount() {
            if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
            val page = if (extraId == null) BrowserController.sdkTabView(activity)
                else BrowserController.extraTabView(extraId) ?: return
            if (page.parent === host) return
            (page.parent as? ViewGroup)?.removeView(page)
            page.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    if (extraId == null) BrowserController.takeOver("직접 조작")
                    else BrowserController.takeExtraTab(extraId)
                }
                false
            }
            host.addView(page, FrameLayout.LayoutParams(-1, -1))
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) host.post { if (host.isAttachedToWindow) mount() }
            if (event == Lifecycle.Event.ON_PAUSE && extraId != null) BrowserController.hideExtraTab(extraId)
        }
        activity.lifecycle.addObserver(observer)
        mount()
        onDispose {
            activity.lifecycle.removeObserver(observer)
            if (extraId != null) BrowserController.hideExtraTab(extraId)
            host.getChildAt(0)?.setOnTouchListener(null)
            host.removeAllViews()
            if (restoreSecure) activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    AndroidView(factory = { host }, modifier = Modifier.fillMaxSize().testTag("appbot_sdk_page"))
}


@Composable
private fun GitHubSignInHandoff(activity: ComponentActivity) {
    Column {
        Text("GitHub에서 본인 확인이 필요해요.")
        Button(onClick = { GitHubOwnerPrompt.openOwnerScreen(activity) },
            modifier = Modifier.testTag("appbot_github_continue")) { Text("GitHub 로그인 계속") }
        TextButton(onClick = { GitHubOwnerPrompt.clear(activity) }) { Text("취소") }
    }
}
