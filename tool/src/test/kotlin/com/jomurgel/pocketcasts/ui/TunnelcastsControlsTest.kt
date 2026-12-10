package com.jomurgel.pocketcasts.ui

import com.jomurgel.pocketcasts.data.db.DownloadState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TunnelcastsControlsTest {
    @Test
    fun toggleLabels() {
        assertEquals("DOWNLOAD THROUGH TUNNEL: OFF", tunnelToggleLabel(false))
        assertEquals("DOWNLOAD THROUGH TUNNEL: ON", tunnelToggleLabel(true))
    }

    @Test
    fun noNoteForOtherShows() {
        assertNull(tunnelEpisodeNote(false, DownloadState.FAILED, "Tunnel download failed: x."))
    }

    @Test
    fun aFailedTunnelDownloadSaysWhy() {
        val note = tunnelEpisodeNote(true, DownloadState.FAILED, "Tunnel download failed: no tunnel config is loaded.")!!
        assertTrue(note.startsWith("Tunnel download failed: no tunnel config is loaded."))
        assertTrue(note.contains("streams it directly"))
    }

    @Test
    fun aDownloadedEpisodeNeedsNoWarning() {
        assertEquals("This show downloads through the tunnel.", tunnelEpisodeNote(true, DownloadState.DONE, null))
    }
}
