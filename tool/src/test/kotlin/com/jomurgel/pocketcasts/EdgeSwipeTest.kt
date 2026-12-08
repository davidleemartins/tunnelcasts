package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.ui.EdgeSwipe
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EdgeSwipeTest {

    // LP3-ish numbers in px: 1080 wide, 72 px edge, 24 px touch slop.
    private val swipe = EdgeSwipe(edgePx = 72f, slopPx = 24f, widthPx = 1080f, flingPxPerSec = 3000f)

    @Test
    fun `only a touch that starts at the left edge can go back`() {
        assertTrue(swipe.startsAtEdge(downX = 0f))
        assertTrue(swipe.startsAtEdge(downX = 72f))
        assertFalse(swipe.startsAtEdge(downX = 300f))
    }

    @Test
    fun `the drag is claimed once it moves right past the slop, more sideways than up or down`() {
        assertFalse(swipe.claims(dx = 20f, dy = 0f))
        assertTrue(swipe.claims(dx = 40f, dy = 10f))
        assertFalse(swipe.claims(dx = 40f, dy = 60f))
        assertFalse(swipe.claims(dx = -40f, dy = 0f))
    }

    @Test
    fun `a quarter of the screen goes back`() {
        assertTrue(swipe.goesBack(dx = 270f, velocityX = 0f))
        assertFalse(swipe.goesBack(dx = 200f, velocityX = 0f))
    }

    @Test
    fun `a quick flick goes back sooner`() {
        assertTrue(swipe.goesBack(dx = 100f, velocityX = 3500f))
        assertFalse(swipe.goesBack(dx = 100f, velocityX = 1000f))
    }

    @Test
    fun `dragging back toward the edge cancels`() {
        assertFalse(swipe.goesBack(dx = 300f, velocityX = -2000f))
    }
}
