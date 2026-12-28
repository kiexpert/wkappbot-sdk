package kr.kivilab.appbot.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.collect

/** Shared tail follow for current and archived speaker lines, and for the strip of live rows.
 * A gesture or accessibility scroll away from the suffix keeps the reading
 * anchor. The user regains automatic follow by scrolling back to the suffix. */
@Composable
internal fun rememberDictationTailScroll(): ScrollState {
    val scroll = rememberScrollState()
    data class Sample(val position: Int, val max: Int, val moving: Boolean, val automatic: Boolean)
    var requested by remember(scroll) { mutableStateOf<DictationFollowPolicy.HorizontalRequest?>(null) }
    var automatic by remember(scroll) { mutableStateOf(false) }
    LaunchedEffect(scroll) {
        // Observe movement and bounds before publishing any auto-follow request.
        // A max-only effect could race this observer and snap away a manual step.
        var observation = DictationFollowPolicy.Horizontal()
        snapshotFlow { Sample(scroll.value, scroll.maxValue, scroll.isScrollInProgress, automatic) }.collect { sample ->
            // Do not interpret intermediate programmatic scroll as user motion,
            // or cancel this effect by clearing its request during its own scroll.
            if (sample.automatic) return@collect
            observation = DictationFollowPolicy.observeHorizontal(observation, sample.position, sample.max,
                sample.moving, automatic = false)
            requested = DictationFollowPolicy.requestHorizontal(observation, sample.moving)
        }
    }
    LaunchedEffect(requested) {
        val target = requested ?: return@LaunchedEffect
        // Reject a stale request if the user or layout has moved since sampling.
        if (DictationFollowPolicy.requestStillCurrent(target, scroll.value, scroll.maxValue, scroll.isScrollInProgress)) {
            automatic = true
            // Default priority never overrides UserInput. A competing gesture
            // cancels this effect; the observer remains independent.
            try { scroll.scrollTo(target.end) } finally { automatic = false }
        }
    }
    return scroll
}
