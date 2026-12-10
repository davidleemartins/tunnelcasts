package com.jomurgel.pocketcasts.ui

import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.playback.NowPlaying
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
        assertTrue(note.endsWith("It plays only after it's downloaded, never streamed directly."))
    }

    @Test
    fun aNotDownloadedEpisodeSaysItWaitsForTheDownload() {
        assertEquals(
            "This show downloads through the tunnel. It plays only after it's downloaded, never streamed directly.",
            tunnelEpisodeNote(true, DownloadState.NONE, null),
        )
        assertTrue(tunnelEpisodeNote(true, DownloadState.DOWNLOADING, null)!!.contains("only after it's downloaded"))
    }

    @Test
    fun playerNoteOnlyForATunnelShowThatIsntDownloaded() {
        val streaming = NowPlaying("e1", "p1", "Episode", "Show", fromDownload = false)
        assertTrue(tunnelPlayerNote(true, streaming)!!.contains("plays only after it's downloaded"))
        assertNull(tunnelPlayerNote(true, streaming.copy(fromDownload = true)))
        assertNull(tunnelPlayerNote(false, streaming))
        assertNull(tunnelPlayerNote(true, null))
    }

    @Test
    fun aDownloadedEpisodeNeedsNoWarning() {
        assertEquals("This show downloads through the tunnel.", tunnelEpisodeNote(true, DownloadState.DONE, null))
    }
}
