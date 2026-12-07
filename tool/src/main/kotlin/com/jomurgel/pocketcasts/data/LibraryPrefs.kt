package com.jomurgel.pocketcasts.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private val KEY_PODCAST_SORT = stringPreferencesKey("podcast_sort")
private val KEY_PODCAST_SORT_DESC = booleanPreferencesKey("podcast_sort_desc")
private val KEY_PODCAST_BADGE = stringPreferencesKey("podcast_badge")

/**
 * How the library is shown on this phone. Lives in the tool's shared store
 * next to the tokens, but sign-out only removes the token keys, so these
 * survive switching accounts. Nothing here syncs to Pocket Casts.
 */
class LibraryPrefs(private val dataStore: DataStore<Preferences>) {

    val podcastOrder: Flow<PodcastOrder> = dataStore.data
        .map { it.podcastOrder() }
        .distinctUntilChanged()

    val badgeMode: Flow<BadgeMode> = dataStore.data
        .map { it.badgeMode() }
        .distinctUntilChanged()

    suspend fun cyclePodcastSort() = updatePodcastOrder { it.nextSort() }

    suspend fun cycleBadgeMode() {
        dataStore.edit { prefs ->
            val modes = BadgeMode.entries
            prefs[KEY_PODCAST_BADGE] = modes[(modes.indexOf(prefs.badgeMode()) + 1) % modes.size].name
        }
    }

    suspend fun togglePodcastDirection() = updatePodcastOrder { it.toggled() }

    private suspend fun updatePodcastOrder(change: (PodcastOrder) -> PodcastOrder) {
        dataStore.edit { prefs ->
            val next = change(prefs.podcastOrder())
            prefs[KEY_PODCAST_SORT] = next.sort.name
            prefs[KEY_PODCAST_SORT_DESC] = next.descending
        }
    }
}

// An unknown value (say, from a newer build) reads as the default.
private fun Preferences.badgeMode(): BadgeMode =
    BadgeMode.entries.firstOrNull { it.name == this[KEY_PODCAST_BADGE] } ?: BadgeMode.OFF

private fun Preferences.podcastOrder(): PodcastOrder {
    val sort = PodcastSort.entries.firstOrNull { it.name == this[KEY_PODCAST_SORT] } ?: return PodcastOrder()
    return PodcastOrder(sort, this[KEY_PODCAST_SORT_DESC] ?: sort.defaultDescending)
}
