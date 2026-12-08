package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.playback.SleepTimer
import com.jomurgel.pocketcasts.playback.label
import com.jomurgel.pocketcasts.playback.next
import com.jomurgel.pocketcasts.playback.remainingMs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SleepTimerTest {

    private val minute = 60_000L

    @Test
    fun `cycles off, 15, 30, 60, end of episode, off`() {
        var timer: SleepTimer = SleepTimer.Off
        val seen = mutableListOf<String>()
        repeat(6) {
            timer = timer.next(nowMs = 1_000)
            seen += timer.label(nowMs = 1_000)
        }
        assertEquals(listOf("SLEEP 15:00", "SLEEP 30:00", "SLEEP 60:00", "SLEEP END", "SLEEP OFF", "SLEEP 15:00"), seen)
    }

    @Test
    fun `each step counts down from the moment it was picked`() {
        val first = SleepTimer.Off.next(nowMs = 0)
        val second = first.next(nowMs = 10 * minute)
        assertEquals(30 * minute, second.remainingMs(nowMs = 10 * minute))
    }

    @Test
    fun `remaining time counts down and never goes below zero`() {
        val timer = SleepTimer.Off.next(nowMs = 0)
        assertEquals(15 * minute - 20_000, timer.remainingMs(nowMs = 20_000))
        assertEquals("SLEEP 14:40", timer.label(nowMs = 20_000))
        assertEquals(0L, timer.remainingMs(nowMs = 20 * minute))
        assertEquals("SLEEP 0:00", timer.label(nowMs = 20 * minute))
    }

    @Test
    fun `the last seconds round up so it never reads zero while running`() {
        val timer = SleepTimer.Off.next(nowMs = 0)
        assertEquals("SLEEP 0:01", timer.label(nowMs = 15 * minute - 400))
    }

    @Test
    fun `off and end of episode have no countdown`() {
        assertNull(SleepTimer.Off.remainingMs(0))
        assertNull(SleepTimer.EndOfEpisode.remainingMs(0))
    }
}
