package com.jomurgel.pocketcasts

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.TunnelShows
import com.jomurgel.pocketcasts.tunnel.AdCheckRecord
import com.jomurgel.pocketcasts.tunnel.AdResult
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tunnelcasts: the per-show "Download through tunnel" setting and failure messages. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TunnelShowsTest {

    private fun withShows(block: suspend (TunnelShows, LibraryPrefs) -> Unit) = runTest {
        val dir = Files.createTempDirectory("tunnel-shows").toFile()
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "test.preferences_pb") }
        try {
            block(TunnelShows(store), LibraryPrefs(store))
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `off by default`() = withShows { shows, _ ->
        assertFalse(shows.isTunneled("p1"))
        assertFalse(shows.tunneled("p1").first())
    }

    @Test
    fun `turning it on affects only that show`() = withShows { shows, _ ->
        shows.setTunneled("p1", true)
        assertTrue(shows.isTunneled("p1"))
        assertFalse(shows.isTunneled("p2"))
        shows.setTunneled("p1", false)
        assertFalse(shows.isTunneled("p1"))
    }

    @Test
    fun `pruning the library's per-show choices leaves the tunnel setting alone`() = withShows { shows, prefs ->
        shows.setTunneled("gone", true)
        prefs.toggleShowArchived("gone")
        prefs.pruneShows(keep = emptySet())
        assertTrue(shows.isTunneled("gone"))
    }

    @Test
    fun `failure messages are kept per episode and cleared`() = withShows { shows, _ ->
        assertNull(shows.failure("e1").first())
        shows.setFailure("e1", "Tunnel download failed: test.")
        assertEquals("Tunnel download failed: test.", shows.failure("e1").first())
        assertNull(shows.failure("e2").first())
        shows.setFailure("e1", null)
        assertNull(shows.failure("e1").first())
    }

    @Test
    fun `ad check outcomes are kept per episode and cleared`() = withShows { shows, _ ->
        assertNull(shows.adCheck("e1").first())
        val record = AdCheckRecord(AdResult.HAS_ADS, 2_300_000, 2_240_180)
        shows.setAdCheck("e1", record)
        assertEquals(record, shows.adCheck("e1").first())
        assertNull(shows.adCheck("e2").first())
        shows.setAdCheck("e1", null)
        assertNull(shows.adCheck("e1").first())
    }
}
