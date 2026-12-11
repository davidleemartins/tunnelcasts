package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.Connection
import com.jomurgel.pocketcasts.data.NetworkPolicy
import com.jomurgel.pocketcasts.data.StreamOnMetered
import com.jomurgel.pocketcasts.data.toConnection
import com.thelightphone.sdk.NetworkStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkPolicyTest {

    private var connection = Connection.UNMETERED
    private val policy = NetworkPolicy { connection }

    @Test
    fun `background work waits for an unmetered connection`() {
        assertTrue(policy.allowsBackgroundWork())
        connection = Connection.METERED
        assertFalse(policy.allowsBackgroundWork())
        connection = Connection.OFFLINE
        assertFalse(policy.allowsBackgroundWork())
    }

    @Test
    fun `a tapped download goes on any connection`() {
        assertTrue(policy.allowsUserDownload())
        connection = Connection.METERED
        assertTrue(policy.allowsUserDownload())
        connection = Connection.OFFLINE
        assertFalse(policy.allowsUserDownload())
    }

    @Test
    fun `streaming on mobile data asks when set to ask`() {
        connection = Connection.METERED
        assertTrue(policy.shouldAskBeforeStreaming(StreamOnMetered.ASK, downloaded = false))
    }

    @Test
    fun `streaming never asks on wifi, offline, for downloads, or when set to always`() {
        assertFalse(policy.shouldAskBeforeStreaming(StreamOnMetered.ASK, downloaded = false))
        connection = Connection.OFFLINE
        assertFalse(policy.shouldAskBeforeStreaming(StreamOnMetered.ASK, downloaded = false))
        connection = Connection.METERED
        assertFalse(policy.shouldAskBeforeStreaming(StreamOnMetered.ASK, downloaded = true))
        assertFalse(policy.shouldAskBeforeStreaming(StreamOnMetered.ALWAYS, downloaded = false))
    }

    @Test
    fun `one yes covers the rest of the session`() {
        connection = Connection.METERED
        policy.approveStreamingForSession()
        assertFalse(policy.shouldAskBeforeStreaming(StreamOnMetered.ASK, downloaded = false))
    }

    @Test
    fun `a new session asks again`() {
        connection = Connection.METERED
        policy.approveStreamingForSession()
        assertTrue(NetworkPolicy { connection }.shouldAskBeforeStreaming(StreamOnMetered.ASK, downloaded = false))
    }

    @Test
    fun `a hotspot counts as mobile data`() {
        assertEquals(Connection.METERED, NetworkStatus(isConnected = true, isWifi = true, isMetered = true).toConnection())
        assertEquals(Connection.UNMETERED, NetworkStatus(isConnected = true, isWifi = true, isMetered = false).toConnection())
        assertEquals(Connection.METERED, NetworkStatus(isConnected = true, isWifi = false, isMetered = true).toConnection())
        assertEquals(Connection.OFFLINE, NetworkStatus(isConnected = false, isWifi = false, isMetered = true).toConnection())
    }
}
