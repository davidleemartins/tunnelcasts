package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.Connection
import com.jomurgel.pocketcasts.data.NetworkPolicy
import com.jomurgel.pocketcasts.data.StreamOnMetered
import com.jomurgel.pocketcasts.ui.StreamGate
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StreamGateTest {

    private var connection = Connection.METERED
    private var setting = StreamOnMetered.ASK
    private val started = mutableListOf<String>()

    private fun TestScope.gate() = StreamGate(
        network = NetworkPolicy { connection },
        setting = { setting },
        streamAlways = { setting = StreamOnMetered.ALWAYS },
        scope = backgroundScope,
    )

    @Test
    fun `on wifi it plays straight away`() = runTest {
        connection = Connection.UNMETERED
        val gate = gate()

        gate.guard(downloaded = false) { started += "e1" }

        assertEquals(listOf("e1"), started)
        assertFalse(gate.asking.value)
    }

    @Test
    fun `a downloaded episode never asks`() = runTest {
        val gate = gate()

        gate.guard(downloaded = true) { started += "e1" }

        assertEquals(listOf("e1"), started)
    }

    @Test
    fun `on mobile data it waits for STREAM, and one yes covers the session`() = runTest {
        val gate = gate()

        gate.guard(downloaded = false) { started += "e1" }
        assertTrue(gate.asking.value)
        assertEquals(emptyList(), started)

        gate.stream(dontAskAgain = false)
        runCurrent()
        assertEquals(listOf("e1"), started)
        assertFalse(gate.asking.value)
        assertEquals(StreamOnMetered.ASK, setting)

        gate.guard(downloaded = false) { started += "e2" }
        assertEquals(listOf("e1", "e2"), started)
    }

    @Test
    fun `don't ask again changes the setting`() = runTest {
        val gate = gate()

        gate.guard(downloaded = false) { started += "e1" }
        gate.stream(dontAskAgain = true)
        runCurrent()

        assertEquals(StreamOnMetered.ALWAYS, setting)
        assertEquals(listOf("e1"), started)
    }

    @Test
    fun `cancel plays nothing and asks again next time`() = runTest {
        val gate = gate()

        gate.guard(downloaded = false) { started += "e1" }
        assertTrue(gate.cancel())
        runCurrent()
        assertEquals(emptyList(), started)
        assertFalse(gate.cancel())

        gate.guard(downloaded = false) { started += "e2" }
        assertTrue(gate.asking.value)
    }

    @Test
    fun `set to always, it never asks`() = runTest {
        setting = StreamOnMetered.ALWAYS
        val gate = gate()

        gate.guard(downloaded = false) { started += "e1" }

        assertEquals(listOf("e1"), started)
    }
}
