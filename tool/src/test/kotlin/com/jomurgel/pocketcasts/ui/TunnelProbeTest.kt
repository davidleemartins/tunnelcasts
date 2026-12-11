package com.jomurgel.pocketcasts.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class TunnelProbeTest {
    @Test
    fun readsCountryCityAndIp() {
        val body = """{"ip":"203.0.113.7","city":"Example City","region":"Example","country":"ZZ","org":"AS0 Example"}"""
        assertEquals(TunnelTest.Passed(country = "ZZ", city = "Example City", ip = "203.0.113.7"), parseProbe(body))
    }

    @Test
    fun missingFieldsReadAsUnknown() {
        assertEquals(TunnelTest.Passed("unknown", "unknown", "198.51.100.1"), parseProbe("""{"ip":"198.51.100.1","city":""}"""))
    }

    @Test
    fun somethingElseIsAFailure() {
        assertIs<TunnelTest.Failed>(parseProbe("<html>rate limited</html>"))
        assertIs<TunnelTest.Failed>(parseProbe("[1,2]"))
    }
}
