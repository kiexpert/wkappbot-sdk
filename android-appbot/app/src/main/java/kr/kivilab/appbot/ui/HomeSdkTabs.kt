package kr.kivilab.appbot.ui

import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TextButton
import androidx.compose.material3.Button
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kr.kivilab.appbot.BrowserController
import kr.kivilab.appbot.GitHubOwnerPrompt
import kr.kivilab.appbot.SignInOutcome
import kr.kivilab.appbot.OwnPage
import kr.kivilab.appbot.R
import kr.kivilab.appbot.TabStatus
import kr.kivilab.appbot.TabStrip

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
    // A tap on a browser slot card or the mini lens asks for the tab it shows: the SDK tab (-1) or a numbered tab in the strip.
    val openSlot by BrowserController.openSlotRequest
    LaunchedEffect(openSlot) {
        val slot = openSlot ?: return@LaunchedEffect
        if (!BrowserController.consumeOpenSlot(slot)) return@LaunchedEffect
        onLeaveGuide()
        if (slot > 1) {
            // Closed since the tap: stay on the current tab instead of falling back to the SDK tab.
            if (BrowserController.extraTabs.none { it.id == slot }) return@LaunchedEffect
            // The owner tapped the card to work in this tab himself: hand the tab over at once.
            BrowserController.takeExtraTab(slot)
            BrowserController.selectExtraTab(slot)
        }
        selected = if (slot == 1) -1 else slot
    }
    val extra = BrowserController.extraTabs
    val extraIndex = extra.indexOfFirst { it.id == selected }
    val entries = TabStrip.entries(extra)
    val selectedEntry = TabStrip.selectedEntry(entries, selected)
    LaunchedEffect(Unit) { BrowserController.closeAgedTabs() }
    LaunchedEffect(selected, extraIndex) { if (selected > 0 && extraIndex < 0) selected = -1 } // closed under us
    val onGuide = selected == 0
    SideEffect { OwnPage.current.report(OwnPage.GUIDE_TAB, onGuide) }
    BackHandler(selected != 0) { selected = 0 }
    val selectedColor = MaterialTheme.colorScheme.primary
    val unselectedColor = MaterialTheme.colorScheme.onSurfaceVariant
    val rowScroll = rememberScrollState()
    // Content edges of each tab, so the selected tab can be brought into view without any slot index.
    val tabEdges = remember { mutableStateMapOf<String, Pair<Int, Int>>() }
    LaunchedEffect(selectedEntry, entries.size) {
        val (left, right) = tabEdges[TabStrip.key(selectedEntry)] ?: return@LaunchedEffect
        val viewport = rowScroll.viewportSize
        val target = when {
            left < rowScroll.value -> left
            right > rowScroll.value + viewport -> right - viewport
            else -> return@LaunchedEffect
        }
        rowScroll.animateScrollTo(target.coerceIn(0, rowScroll.maxValue))
    }
    Column(Modifier.fillMaxSize()) {
        // A plain scrolling Row, not Material3's scrollable tab row: a tab moving between the owner's and the AI's
        // groups changes the row's tab count (3 <-> 4 when the AI header comes and goes), and the Material3 row
        // indexed its previous layout's tab position list with the new selected index, crashing the process with
        // IndexOutOfBoundsException: Index 3 out of bounds for length 3. Selection is taken per entry from
        // TabStrip.selectedEntry (matched by tab id), so nothing is indexed by row slot at all.
        Row(Modifier.fillMaxWidth().horizontalScroll(rowScroll).selectableGroup()) {
            entries.forEach { entry ->
                key(TabStrip.key(entry)) {
                    val tabModifier = Modifier
                        .defaultMinSize(minWidth = 90.dp)
                        .onGloballyPositioned {
                            val left = it.positionInParent().x.toInt()
                            tabEdges[TabStrip.key(entry)] = left to left + it.size.width
                        }
                        .tabUnderline(entry == selectedEntry, selectedColor)
                    when (entry) {
                        TabStrip.Entry.Guide -> Tab(selected = entry == selectedEntry, onClick = { selected = 0 },
                            modifier = tabModifier.testTag("appbot_guide_tab"),
                            selectedContentColor = selectedColor, unselectedContentColor = unselectedColor,
                            text = { Text("안내") })
                        TabStrip.Entry.Sdk -> {
                            val status = BrowserController.sdkTabStatus?.let { " · " + statusWord(it) }.orEmpty()
                            Tab(selected = entry == selectedEntry, onClick = {
                                onLeaveGuide()
                                BrowserController.markSlotUsed(1)
                                if (selected == -1 && gitRequest == null) BrowserController.humanDone()
                                selected = -1
                            }, modifier = tabModifier.testTag("appbot_sdk_tab"),
                                selectedContentColor = selectedColor, unselectedContentColor = unselectedColor,
                                text = { Text(if (gitRequest == null) "1 SDK$status" else "GitHub 로그인") })
                        }
                        TabStrip.Entry.AiHeader -> Tab(selected = false, onClick = {}, enabled = false,
                            modifier = tabModifier.testTag("appbot_ai_tabs"),
                            text = { Text(stringResource(R.string.tab_group_ai)) })
                        is TabStrip.Entry.Page -> {
                            val tab = entry.tab
                            Tab(selected = entry == selectedEntry, onClick = {
                                onLeaveGuide()
                                if (selected == tab.id) BrowserController.resumeExtraTab(tab.id)
                                BrowserController.selectExtraTab(tab.id)
                                selected = tab.id
                            }, modifier = tabModifier.testTag("appbot_web_tab_${tab.id}"),
                                selectedContentColor = selectedColor, unselectedContentColor = unselectedColor,
                                text = { Text("${tab.id} ${tab.label} · ${statusWord(tab.shown)}") })
                        }
                    }
                }
            }
        }
        HorizontalDivider()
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

/** A 3.dp bar along the bottom of the selected tab. Draws only; never reads a row position. */
private fun Modifier.tabUnderline(selected: Boolean, color: Color): Modifier =
    if (!selected) this else drawBehind {
        val bar = 3.dp.toPx()
        drawRect(color = color, topLeft = Offset(0f, size.height - bar), size = Size(size.width, bar))
    }

@Composable
private fun statusWord(status: TabStatus): String = stringResource(when (status) {
    TabStatus.LOADING -> R.string.tab_status_loading
    TabStatus.DONE -> R.string.tab_status_done
    TabStatus.FAILED -> R.string.tab_status_failed
    TabStatus.LOGIN -> R.string.tab_status_login
    TabStatus.HELD -> R.string.tab_status_held
})

@Composable
internal fun SdkPage(activity: ComponentActivity, extraId: Int?) {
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
        TextButton(onClick = {
                GitHubOwnerPrompt.record(GitHubOwnerPrompt.request.value, SignInOutcome.CANCELED)
                GitHubOwnerPrompt.clear(activity)
            }) { Text("취소") }
    }
}
