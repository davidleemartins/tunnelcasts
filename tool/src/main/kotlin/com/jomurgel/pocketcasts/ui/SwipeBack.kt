package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/** When an edge drag counts as "back". Kept apart from the gesture code so it can be tested. */
internal class EdgeSwipe(
    private val edgePx: Float,
    private val slopPx: Float,
    private val widthPx: Float,
    private val flingPxPerSec: Float,
) {
    fun startsAtEdge(downX: Float): Boolean = downX <= edgePx

    /** Rightward and mostly sideways, so a scroll that starts near the edge stays a scroll. */
    fun claims(dx: Float, dy: Float): Boolean = dx > slopPx && dx > abs(dy)

    fun goesBack(dx: Float, velocityX: Float): Boolean {
        if (velocityX < 0) return false
        return dx >= widthPx * BACK_FRACTION || (velocityX >= flingPxPerSec && dx > slopPx * 2)
    }

    private companion object {
        const val BACK_FRACTION = 0.25f
    }
}

/**
 * Swipe in from the left edge to go back, as the back key does. LightOS
 * doesn't hand tools a back gesture, so each screen with a back button wears
 * this on its root. Once a drag is claimed it's consumed before the content
 * sees it, so the row the finger started on doesn't also take it as a tap.
 */
fun Modifier.swipeBack(onBack: () -> Unit): Modifier = pointerInput(onBack) {
    val swipe = EdgeSwipe(
        edgePx = EDGE_WIDTH.toPx(),
        slopPx = viewConfiguration.touchSlop,
        widthPx = size.width.toFloat(),
        flingPxPerSec = FLING_VELOCITY.toPx(),
    )
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (!swipe.startsAtEdge(down.position.x)) return@awaitEachGesture
        val tracker = VelocityTracker()
        tracker.addPosition(down.uptimeMillis, down.position)
        var claimed = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
            tracker.addPosition(change.uptimeMillis, change.position)
            val dx = change.position.x - down.position.x
            val dy = change.position.y - down.position.y
            if (!claimed) {
                if (abs(dy) > viewConfiguration.touchSlop && abs(dy) >= abs(dx)) return@awaitEachGesture
                claimed = swipe.claims(dx, dy)
            }
            if (claimed) event.changes.forEach { it.consume() }
            if (!change.pressed) {
                if (claimed && swipe.goesBack(dx, tracker.calculateVelocity().x)) onBack()
                return@awaitEachGesture
            }
        }
    }
}

// Wide enough to catch a thumb coming in from off the glass, narrow enough to leave row taps alone.
private val EDGE_WIDTH = 24.dp

// About what Android itself treats as a deliberate fling.
private val FLING_VELOCITY = 1000.dp
