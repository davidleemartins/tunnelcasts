package com.jomurgel.pocketcasts.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private val KEY_PODCAST_SORT = stringPreferencesKey("podcast_sort")
// Written by 0.2.x, when the direction could be flipped. Only ever removed now.
private val KEY_PODCAST_SORT_DESC = booleanPreferencesKey("podcast_sort_desc")
private val KEY_PODCAST_BADGE = stringPreferencesKey("podcast_badge")
private val KEY_AUTO_SHOW_PLAYER = booleanPreferencesKey("auto_show_player")
private val KEY_SHOW_ARTWORK = booleanPreferencesKey("show_artwork")
private val KEY_PODCASTS_VIEW = stringPreferencesKey("podcasts_view")
private val KEY_DEFAULT_SPEED = floatPreferencesKey("default_speed")
private val KEY_STREAM_ON_METERED = stringPreferencesKey("stream_on_metered")
private const val NORMAL_SPEED = 1.0f

// Per-show keys. Only non-default values are stored, so untouched shows cost nothing.
private const val EPISODE_SORT_PREFIX = "episode_sort:"
private const val SHOW_ARCHIVED_PREFIX = "show_archived:"
private const val EPISODE_FILTER_PREFIX = "episode_filter:"
private const val ARTWORK_MODE_PREFIX = "artwork_mode:"
private val PER_SHOW_PREFIXES =
    listOf(EPISODE_SORT_PREFIX, SHOW_ARCHIVED_PREFIX, EPISODE_FILTER_PREFIX, ARTWORK_MODE_PREFIX)
private fun episodeSortKey(podcastUuid: String) = stringPreferencesKey(EPISODE_SORT_PREFIX + podcastUuid)
private fun episodeFilterKey(podcastUuid: String) = stringPreferencesKey(EPISODE_FILTER_PREFIX + podcastUuid)
private fun showArchivedKey(podcastUuid: String) = booleanPreferencesKey(SHOW_ARCHIVED_PREFIX + podcastUuid)
private fun artworkModeKey(podcastUuid: String) = stringPreferencesKey(ARTWORK_MODE_PREFIX + podcastUuid)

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

    suspend fun cycleEpisodeFilter(podcastUuid: String) {
        dataStore.edit { prefs ->
            val next = prefs.episodeView(podcastUuid).filter.next()
            val key = episodeFilterKey(podcastUuid)
            if (next == EpisodeFilter.ALL) prefs.remove(key) else prefs[key] = next.name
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
                    val prefix = PER_SHOW_PREFIXES.firstOrNull { key.name.startsWith(it) } ?: return@filter false
                    key.name.removePrefix(prefix) !in keep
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

    /** Covers across the tool. Off by default: they cost a download per show. */
    val showArtwork: Flow<Boolean> = dataStore.data
        .map { it[KEY_SHOW_ARTWORK] ?: false }
        .distinctUntilChanged()

    suspend fun toggleShowArtwork() {
        dataStore.edit { prefs ->
            if (prefs[KEY_SHOW_ARTWORK] == true) prefs.remove(KEY_SHOW_ARTWORK) else prefs[KEY_SHOW_ARTWORK] = true
        }
    }

    /**
     * The grids need covers, so they read as LIST while artwork is off. The
     * pick itself is kept, so turning covers back on brings the grid back.
     */
    val podcastsView: Flow<PodcastsView> = dataStore.data
        .map { prefs ->
            if (prefs[KEY_SHOW_ARTWORK] != true) {
                PodcastsView.LIST
            } else {
                PodcastsView.entries.firstOrNull { it.name == prefs[KEY_PODCASTS_VIEW] } ?: PodcastsView.LIST
            }
        }
        .distinctUntilChanged()

    suspend fun setPodcastsView(view: PodcastsView) {
        dataStore.edit { prefs ->
            if (view == PodcastsView.LIST) prefs.remove(KEY_PODCASTS_VIEW) else prefs[KEY_PODCASTS_VIEW] = view.name
        }
    }

    /** Speed each newly loaded episode starts at. The player's own button only changes the episode playing. */
    val defaultSpeed: Flow<Float> = dataStore.data
        .map { it[KEY_DEFAULT_SPEED] ?: NORMAL_SPEED }
        .distinctUntilChanged()

    suspend fun setDefaultSpeed(speed: Float) {
        dataStore.edit { prefs ->
            if (speed == NORMAL_SPEED) prefs.remove(KEY_DEFAULT_SPEED) else prefs[KEY_DEFAULT_SPEED] = speed
        }
    }

    val streamOnMetered: Flow<StreamOnMetered> = dataStore.data
        .map { prefs -> StreamOnMetered.entries.firstOrNull { it.name == prefs[KEY_STREAM_ON_METERED] } ?: StreamOnMetered.ASK }
        .distinctUntilChanged()

    suspend fun setStreamOnMetered(setting: StreamOnMetered) {
        dataStore.edit { prefs ->
            if (setting == StreamOnMetered.ASK) prefs.remove(KEY_STREAM_ON_METERED) else prefs[KEY_STREAM_ON_METERED] = setting.name
        }
    }

    fun artworkMode(podcastUuid: String): Flow<ArtworkMode> = dataStore.data
        .map { it.artworkMode(podcastUuid) }
        .distinctUntilChanged()

    suspend fun cycleArtworkMode(podcastUuid: String) {
        dataStore.edit { prefs ->
            val next = prefs.artworkMode(podcastUuid).next()
            val key = artworkModeKey(podcastUuid)
            if (next == ArtworkMode.AUTO) prefs.remove(key) else prefs[key] = next.name
        }
    }

    /**
     * The menu offers each field in its natural direction only. A direction an
     * older build saved is dropped here and ignored on read, so the list
     * always runs the way the menu says.
     */
    suspend fun setPodcastSort(sort: PodcastSort) {
        dataStore.edit { prefs ->
            prefs[KEY_PODCAST_SORT] = sort.name
            prefs.remove(KEY_PODCAST_SORT_DESC)
        }
    }

    suspend fun cycleBadgeMode() {
        dataStore.edit { prefs ->
            val modes = BadgeMode.entries
            prefs[KEY_PODCAST_BADGE] = modes[(modes.indexOf(prefs.badgeMode()) + 1) % modes.size].name
        }
    }

}

// An unknown value (say, from a newer build) reads as the default.
private fun Preferences.badgeMode(): BadgeMode =
    BadgeMode.entries.firstOrNull { it.name == this[KEY_PODCAST_BADGE] } ?: BadgeMode.OFF

private fun Preferences.episodeView(podcastUuid: String) = EpisodeView(
    sort = EpisodeSort.entries.firstOrNull { it.name == this[episodeSortKey(podcastUuid)] } ?: EpisodeSort.DEFAULT,
    showArchived = this[showArchivedKey(podcastUuid)] ?: false,
    filter = EpisodeFilter.entries.firstOrNull { it.name == this[episodeFilterKey(podcastUuid)] } ?: EpisodeFilter.ALL,
)

private fun Preferences.artworkMode(podcastUuid: String): ArtworkMode =
    ArtworkMode.entries.firstOrNull { it.name == this[artworkModeKey(podcastUuid)] } ?: ArtworkMode.AUTO

private fun Preferences.podcastOrder(): PodcastOrder {
    val sort = PodcastSort.entries.firstOrNull { it.name == this[KEY_PODCAST_SORT] } ?: return PodcastOrder()
    return PodcastOrder(sort)
}
