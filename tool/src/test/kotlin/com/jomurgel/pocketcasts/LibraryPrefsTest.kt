package com.jomurgel.pocketcasts

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.jomurgel.pocketcasts.data.BadgeMode
import com.jomurgel.pocketcasts.data.EpisodeSort
import com.jomurgel.pocketcasts.data.EpisodeView
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.PodcastOrder
import com.jomurgel.pocketcasts.data.PodcastSort
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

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
    fun `sort and direction changes persist`() = withPrefs { prefs, store ->
        prefs.cyclePodcastSort()
        assertEquals(PodcastOrder(PodcastSort.RELEASED, descending = true), prefs.podcastOrder.first())
        prefs.togglePodcastDirection()
        assertEquals(PodcastOrder(PodcastSort.RELEASED, descending = false), LibraryPrefs(store).podcastOrder.first())
    }

    @Test
    fun `badge mode defaults to off and cycles unfinished, latest, off`() = withPrefs { prefs, store ->
        assertEquals(BadgeMode.OFF, prefs.badgeMode.first())
        prefs.cycleBadgeMode()
        assertEquals(BadgeMode.UNFINISHED, prefs.badgeMode.first())
        prefs.cycleBadgeMode()
        assertEquals(BadgeMode.LATEST, LibraryPrefs(store).badgeMode.first())
        prefs.cycleBadgeMode()
        assertEquals(BadgeMode.OFF, prefs.badgeMode.first())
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
        assertEquals(emptySet(), store.data.first().asMap().keys.map { it.name }.filter { "p1" in it }.toSet())
    }

    @Test
    fun `pruning drops per-show choices for shows no longer subscribed`() = withPrefs { prefs, store ->
        prefs.toggleShowArchived("kept")
        prefs.cycleEpisodeSort("gone")
        prefs.toggleShowArchived("gone")
        prefs.cyclePodcastSort()

        prefs.pruneShows(keep = setOf("kept"))

        val keys = store.data.first().asMap().keys.map { it.name }.toSet()
        assertEquals(setOf("show_archived:kept", "podcast_sort", "podcast_sort_desc"), keys)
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
}
