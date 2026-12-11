package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.ui.TwoTap
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TwoTapTest {

    @Test
    fun `the second tap runs it and the first only arms it`() = runTest {
        val confirm = TwoTap<String>(backgroundScope)
        var ran = 0

        confirm.tap("clear") { ran++ }
        assertEquals("clear", confirm.armed.value)
        assertEquals(0, ran)

        confirm.tap("clear") { ran++ }
        assertEquals(1, ran)
        assertNull(confirm.armed.value)
    }

    @Test
    fun `waiting too long disarms it`() = runTest {
        val confirm = TwoTap<String>(backgroundScope, windowMs = 3_000)
        var ran = 0

        confirm.tap("clear") { ran++ }
        advanceTimeBy(3_001)
        runCurrent()
        assertNull(confirm.armed.value)

        confirm.tap("clear") { ran++ }
        assertEquals(0, ran)
    }

    @Test
    fun `tapping something else arms that instead`() = runTest {
        val confirm = TwoTap<String>(backgroundScope)
        var ran = ""

        confirm.tap("clear") { ran = "clear" }
        confirm.tap("sign out") { ran = "sign out" }
        assertEquals("sign out", confirm.armed.value)
        assertEquals("", ran)
    }
}
