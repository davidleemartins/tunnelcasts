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
private val KEY_AUTO_SHOW_PLAYER = booleanPreferencesKey("auto_show_player")

// Per-show keys. Only non-default values are stored, so untouched shows cost nothing.
private const val EPISODE_SORT_PREFIX = "episode_sort:"
private const val SHOW_ARCHIVED_PREFIX = "show_archived:"
private fun episodeSortKey(podcastUuid: String) = stringPreferencesKey(EPISODE_SORT_PREFIX + podcastUuid)
private fun showArchivedKey(podcastUuid: String) = booleanPreferencesKey(SHOW_ARCHIVED_PREFIX + podcastUuid)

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

    fun episodeView(podcastUuid: String): Flow<EpisodeView> = dataStore.data
        .map { it.episodeView(podcastUuid) }
        .distinctUntilChanged()

    suspend fun cycleEpisodeSort(podcastUuid: String) {
        dataStore.edit { prefs ->
            val next = prefs.episodeView(podcastUuid).sort.next()
            val key = episodeSortKey(podcastUuid)
            if (next == EpisodeSort.DEFAULT) prefs.remove(key) else prefs[key] = next.name
        }
    }

    suspend fun toggleShowArchived(podcastUuid: String) {
        dataStore.edit { prefs ->
            val key = showArchivedKey(podcastUuid)
            if (prefs.episodeView(podcastUuid).showArchived) prefs.remove(key) else prefs[key] = true
        }
    }

    /** Forget per-show choices for shows that are no longer subscribed. */
    suspend fun pruneShows(keep: Set<String>) {
        dataStore.edit { prefs ->
            prefs.asMap().keys
                .filter { key ->
                    val uuid = key.name.removePrefix(EPISODE_SORT_PREFIX).removePrefix(SHOW_ARCHIVED_PREFIX)
                    uuid != key.name && uuid !in keep
                }
                .forEach { prefs.remove(it) }
        }
    }

    /** Whether PLAY NOW opens the player, like Pocket Casts' "open player automatically". */
    val autoShowPlayer: Flow<Boolean> = dataStore.data
        .map { it[KEY_AUTO_SHOW_PLAYER] ?: true }
        .distinctUntilChanged()

    suspend fun toggleAutoShowPlayer() {
        dataStore.edit { prefs ->
            // On is the default, so only "off" needs storing.
            if (prefs[KEY_AUTO_SHOW_PLAYER] == false) prefs.remove(KEY_AUTO_SHOW_PLAYER) else prefs[KEY_AUTO_SHOW_PLAYER] = false
        }
    }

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

private fun Preferences.episodeView(podcastUuid: String) = EpisodeView(
    sort = EpisodeSort.entries.firstOrNull { it.name == this[episodeSortKey(podcastUuid)] } ?: EpisodeSort.DEFAULT,
    showArchived = this[showArchivedKey(podcastUuid)] ?: false,
)

private fun Preferences.podcastOrder(): PodcastOrder {
    val sort = PodcastSort.entries.firstOrNull { it.name == this[KEY_PODCAST_SORT] } ?: return PodcastOrder()
    return PodcastOrder(sort, this[KEY_PODCAST_SORT_DESC] ?: sort.defaultDescending)
}
