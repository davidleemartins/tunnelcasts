package com.jomurgel.pocketcasts

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.jomurgel.pocketcasts.data.BadgeMode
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
    fun `an unknown stored sort falls back to the default`() = withPrefs { prefs, store ->
        // e.g. a value written by a newer build after a downgrade
        store.edit { it[stringPreferencesKey("podcast_sort")] = "SHUFFLE" }
        assertEquals(PodcastOrder(), prefs.podcastOrder.first())
    }
}
