package com.jomurgel.pocketcasts

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.jomurgel.pocketcasts.data.ArtworkMode
import com.jomurgel.pocketcasts.data.BadgeMode
import com.jomurgel.pocketcasts.data.EpisodeFilter
import com.jomurgel.pocketcasts.data.EpisodeSort
import com.jomurgel.pocketcasts.data.EpisodeView
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.PodcastOrder
import com.jomurgel.pocketcasts.data.PodcastSort
import com.jomurgel.pocketcasts.data.PodcastsView
import com.jomurgel.pocketcasts.data.StreamOnMetered
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LibraryPrefsTest {

    private fun withPrefs(block: suspend (LibraryPrefs, DataStore<Preferences>) -> Unit) = runTest {
        val dir = Files.createTempDirectory("prefs").toFile()
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "test.preferences_pb") }
        try {
            block(LibraryPrefs(store), store)
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `defaults to name A-Z`() = withPrefs { prefs, _ ->
        assertEquals(PodcastOrder(PodcastSort.NAME, descending = false), prefs.podcastOrder.first())
    }

    @Test
    fun `a picked sort persists in its natural direction`() = withPrefs { prefs, store ->
        prefs.setPodcastSort(PodcastSort.RELEASED)
        assertEquals(PodcastOrder(PodcastSort.RELEASED, descending = true), LibraryPrefs(store).podcastOrder.first())
        prefs.setPodcastSort(PodcastSort.NAME)
        assertEquals(PodcastOrder(PodcastSort.NAME, descending = false), prefs.podcastOrder.first())
    }

    @Test
    fun `a direction saved by an older build is ignored, then dropped on the next pick`() = withPrefs { prefs, store ->
        store.edit {
            it[stringPreferencesKey("podcast_sort")] = "NAME"
            it[booleanPreferencesKey("podcast_sort_desc")] = true
        }
        assertEquals(PodcastOrder(PodcastSort.NAME, descending = false), prefs.podcastOrder.first())

        prefs.setPodcastSort(PodcastSort.ADDED)
        assertEquals(setOf("podcast_sort"), store.data.first().asMap().keys.map { it.name }.toSet())
    }

    @Test
    fun `badge mode defaults to off, keeps a pick, and off clears the key`() = withPrefs { prefs, store ->
        assertEquals(BadgeMode.OFF, prefs.badgeMode.first())
        prefs.setBadgeMode(BadgeMode.UNFINISHED)
        assertEquals(BadgeMode.UNFINISHED, prefs.badgeMode.first())
        prefs.setBadgeMode(BadgeMode.LATEST)
        assertEquals(BadgeMode.LATEST, LibraryPrefs(store).badgeMode.first())
        prefs.setBadgeMode(BadgeMode.OFF)
        assertEquals(BadgeMode.OFF, prefs.badgeMode.first())
        assertTrue(store.data.first().asMap().isEmpty())
    }

    @Test
    fun `an unknown stored badge mode reads as off`() = withPrefs { prefs, store ->
        store.edit { it[stringPreferencesKey("podcast_badge")] = "SPARKLES" }
        assertEquals(BadgeMode.OFF, prefs.badgeMode.first())
    }

    @Test
    fun `each show starts newest first with archived hidden`() = withPrefs { prefs, _ ->
        assertEquals(EpisodeView(EpisodeSort.RELEASED_DESC, showArchived = false), prefs.episodeView("p1").first())
    }

    @Test
    fun `per-show choices stay with that show and persist`() = withPrefs { prefs, store ->
        prefs.cycleEpisodeSort("p1")
        prefs.toggleShowArchived("p1")
        assertEquals(EpisodeView(EpisodeSort.DURATION_DESC, showArchived = true), LibraryPrefs(store).episodeView("p1").first())
        assertEquals(EpisodeView(EpisodeSort.RELEASED_DESC, showArchived = false), prefs.episodeView("p2").first())
    }

    @Test
    fun `going back to a show's defaults stores nothing for it`() = withPrefs { prefs, store ->
        prefs.toggleShowArchived("p1")
        prefs.toggleShowArchived("p1")
        repeat(EpisodeSort.entries.size) { prefs.cycleEpisodeSort("p1") }
        repeat(EpisodeFilter.entries.size) { prefs.cycleEpisodeFilter("p1") }
        assertEquals(emptySet(), store.data.first().asMap().keys.map { it.name }.filter { "p1" in it }.toSet())
    }

    @Test
    fun `pruning drops per-show choices for shows no longer subscribed`() = withPrefs { prefs, store ->
        prefs.toggleShowArchived("kept")
        prefs.cycleEpisodeSort("gone")
        prefs.toggleShowArchived("gone")
        prefs.cycleEpisodeFilter("gone")
        prefs.setPodcastSort(PodcastSort.RELEASED)

        prefs.pruneShows(keep = setOf("kept"))

        val keys = store.data.first().asMap().keys.map { it.name }.toSet()
        assertEquals(setOf("show_archived:kept", "podcast_sort"), keys)
    }

    @Test
    fun `a show's filter is kept per show`() = withPrefs { prefs, store ->
        assertEquals(EpisodeFilter.ALL, prefs.episodeView("p1").first().filter)
        prefs.cycleEpisodeFilter("p1")
        assertEquals(EpisodeFilter.UNPLAYED, LibraryPrefs(store).episodeView("p1").first().filter)
        assertEquals(EpisodeFilter.ALL, prefs.episodeView("p2").first().filter)
    }

    @Test
    fun `auto-show player defaults on and toggles`() = withPrefs { prefs, store ->
        assertEquals(true, prefs.autoShowPlayer.first())
        prefs.toggleAutoShowPlayer()
        assertEquals(false, LibraryPrefs(store).autoShowPlayer.first())
        prefs.toggleAutoShowPlayer()
        assertEquals(true, prefs.autoShowPlayer.first())
    }

    @Test
    fun `an unknown stored sort falls back to the default`() = withPrefs { prefs, store ->
        // e.g. a value written by a newer build after a downgrade
        store.edit { it[stringPreferencesKey("podcast_sort")] = "SHUFFLE" }
        assertEquals(PodcastOrder(), prefs.podcastOrder.first())
    }

    @Test
    fun `artwork starts off and toggles`() = withPrefs { prefs, store ->
        assertEquals(false, prefs.showArtwork.first())
        prefs.toggleShowArtwork()
        assertEquals(true, LibraryPrefs(store).showArtwork.first())
    }

    @Test
    fun `the podcasts view is a list while artwork is off, whatever was picked`() = withPrefs { prefs, _ ->
        assertEquals(PodcastsView.LIST, prefs.podcastsView.first())
        prefs.toggleShowArtwork()
        prefs.setPodcastsView(PodcastsView.LARGE_GRID)
        assertEquals(PodcastsView.LARGE_GRID, prefs.podcastsView.first())
        prefs.toggleShowArtwork()
        assertEquals(PodcastsView.LIST, prefs.podcastsView.first())
        // The pick comes back with the covers.
        prefs.toggleShowArtwork()
        assertEquals(PodcastsView.LARGE_GRID, prefs.podcastsView.first())
    }

    @Test
    fun `default speed starts at 1x and persists`() = withPrefs { prefs, store ->
        assertEquals(1.0f, prefs.defaultSpeed.first())
        prefs.setDefaultSpeed(1.2f)
        assertEquals(1.2f, LibraryPrefs(store).defaultSpeed.first())
        prefs.setDefaultSpeed(1.0f)
        assertEquals(emptySet(), store.data.first().asMap().keys.map { it.name }.toSet())
    }

    @Test
    fun `streaming on mobile data asks until told otherwise`() = withPrefs { prefs, store ->
        assertEquals(StreamOnMetered.ASK, prefs.streamOnMetered.first())
        prefs.setStreamOnMetered(StreamOnMetered.ALWAYS)
        assertEquals(StreamOnMetered.ALWAYS, LibraryPrefs(store).streamOnMetered.first())
    }

    @Test
    fun `each show's artwork mode starts on auto and cycles`() = withPrefs { prefs, store ->
        assertEquals(ArtworkMode.AUTO, prefs.artworkMode("p1").first())
        prefs.cycleArtworkMode("p1")
        assertEquals(ArtworkMode.BLACK_WHITE, LibraryPrefs(store).artworkMode("p1").first())
        prefs.cycleArtworkMode("p1")
        assertEquals(ArtworkMode.GRAYSCALE, prefs.artworkMode("p1").first())
        assertEquals(ArtworkMode.AUTO, prefs.artworkMode("p2").first())
        prefs.cycleArtworkMode("p1")
        assertEquals(emptySet(), store.data.first().asMap().keys.map { it.name }.toSet())
    }

    @Test
    fun `pruning drops artwork modes for shows no longer subscribed`() = withPrefs { prefs, store ->
        prefs.cycleArtworkMode("kept")
        prefs.cycleArtworkMode("gone")
        prefs.pruneShows(keep = setOf("kept"))
        assertEquals(setOf("artwork_mode:kept"), store.data.first().asMap().keys.map { it.name }.toSet())
    }
}
