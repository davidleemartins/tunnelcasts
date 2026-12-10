package com.jomurgel.pocketcasts.ui

import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.playback.NowPlaying
import com.jomurgel.pocketcasts.tunnel.AdCheckRecord
import com.jomurgel.pocketcasts.tunnel.AdResult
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

    @Test
    fun adCheckNotesGiveBothLengths() {
        assertEquals(
            "Ad check: this download has ads. It's 38:20 long, and the episode is listed at 37:20.",
            adCheckNote(AdCheckRecord(AdResult.HAS_ADS, 2_300_000, 2_240_180)),
        )
        assertEquals(
            "Ad check: ad-free. The download is 37:21 long, and the episode is listed at 37:20.",
            adCheckNote(AdCheckRecord(AdResult.AD_FREE, 2_241_000, 2_240_180)),
        )
        assertEquals(
            "Ad check: not checked (not a Spreaker episode).",
            adCheckNote(AdCheckRecord(AdResult.NOT_CHECKED, reason = "not a Spreaker episode")),
        )
        assertNull(adCheckNote(null))
    }

    @Test
    fun rowsAreMarkedOnlyWhenChecked() {
        assertEquals("has ads", adMark(AdCheckRecord(AdResult.HAS_ADS, 2, 1)))
        assertEquals("ad-free", adMark(AdCheckRecord(AdResult.AD_FREE, 1, 1)))
        assertNull(adMark(AdCheckRecord(AdResult.NOT_CHECKED, reason = "x")))
        assertNull(adMark(null))
    }

    @Test
    fun lengthsReadAsClockTimes() {
        assertEquals("0:00", clock(0))
        assertEquals("0:59", clock(59_999))
        assertEquals("37:20", clock(2_240_180))
        assertEquals("1:02:13", clock(3_733_000))
        assertEquals("10:00:00", clock(36_000_000))
    }
}
