package com.jomurgel.pocketcasts.data

import com.jomurgel.pocketcasts.data.db.EpisodeDao
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PodcastBadgeStats
import com.jomurgel.pocketcasts.data.db.PodcastDao
import com.jomurgel.pocketcasts.data.db.PodcastEntity
import com.jomurgel.pocketcasts.data.db.ServerEpisodeChange
import com.jomurgel.pocketcasts.data.db.ServerEpisodeState
import com.jomurgel.pocketcasts.data.db.SyncMetaDao
import com.jomurgel.pocketcasts.data.db.SyncMetaEntity
import com.jomurgel.pocketcasts.data.sync.RemoteEpisode
import com.jomurgel.pocketcasts.data.sync.RemoteNewEpisodes
import com.jomurgel.pocketcasts.data.sync.RemotePodcast
import com.jomurgel.pocketcasts.data.sync.SyncBackend
import com.jomurgel.pocketcasts.data.sync.SyncException
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

sealed interface RefreshState {
    data object Idle : RefreshState
    data object Refreshing : RefreshState
    data class Failed(val message: String) : RefreshState
}

/**
 * Offline-first library: Room is the source of truth, [refresh] reconciles it
 * with the sync backend. Catalog writes never touch playback/download columns
 * (see EpisodeDao), and server progress never overwrites a pending local push.
 */
class LibraryRepository(
    private val backend: SyncBackend,
    private val podcastDao: PodcastDao,
    private val episodeDao: EpisodeDao,
    private val syncMetaDao: SyncMetaDao,
    private val now: () -> Long = { System.currentTimeMillis() },
    /** Drops per-show display choices for shows that left the subscription list. */
    private val pruneShowPrefs: suspend (keep: Set<String>) -> Unit = {},
    /** Cleans up what a show keeps outside the database once it's gone. */
    private val onShowRemoved: suspend (podcastUuid: String) -> Unit = {},
    /**
     * Whether the connection is unmetered. Every show's whole catalog can run
     * to many MB, so that fallback waits for Wi-Fi.
     */
    private val unmetered: () -> Boolean = { true },
) {
    val podcasts: Flow<List<PodcastEntity>> = podcastDao.observeAll()
    val inProgress: Flow<List<EpisodeEntity>> = episodeDao.observeInProgress()
    val inProgressCount: Flow<Int> = episodeDao.observeInProgressCount()
    val starred: Flow<List<EpisodeEntity>> = episodeDao.observeStarred()
    val starredCount: Flow<Int> = episodeDao.observeStarredCount()

    fun observeEpisodes(uuids: List<String>): Flow<List<EpisodeEntity>> = episodeDao.observeMany(uuids)
    val badgeStats: Flow<List<PodcastBadgeStats>> = episodeDao.observeBadgeStats()

    fun episodesFor(podcastUuid: String): Flow<List<EpisodeEntity>> =
        episodeDao.observeByPodcast(podcastUuid)

    suspend fun episode(uuid: String): EpisodeEntity? = episodeDao.get(uuid)

    /**
     * Overlay per-episode account state (progress, archived, starred) for one
     * podcast — called when its episode list opens. Progress respects pending
     * local pushes (DAO guard); flags respect the flag outbox likewise.
     */
    suspend fun refreshEpisodeStates(podcastUuid: String) {
        try {
            pullEpisodeStates(podcastUuid)
        } catch (_: SyncException) {
            // cache stands
        }
    }

    private suspend fun pullEpisodeStates(podcastUuid: String) {
        val states = backend.fetchEpisodeUserStates(podcastUuid).map {
            ServerEpisodeState(it.uuid, it.positionSec, it.playStatus, it.archived, it.starred)
        }
        episodeDao.applyServerStates(states, now())
    }

    fun observeEpisode(uuid: String): Flow<EpisodeEntity?> = episodeDao.observe(uuid)

    suspend fun podcastTitle(uuid: String): String = podcastDao.get(uuid)?.title ?: ""

    /** When a refresh last finished cleanly. Kept with the account, so sign-out clears it. */
    // Room re-emits on any write to sync_meta, which Up Next makes on every edit and sync; only a new time counts.
    val refreshedAt: Flow<Long?> = syncMetaDao.observe(KEY_REFRESHED_AT).map { it?.toLongOrNull() }.distinctUntilChanged()

    private val _refreshState = MutableStateFlow<RefreshState>(RefreshState.Idle)
    val refreshState: StateFlow<RefreshState> = _refreshState.asStateFlow()

    @Volatile
    private var pulling: Job? = null

    /**
     * Subscriptions, then new episodes, then played/archived/starred state,
     * then the in-progress overlay. Only the first refresh after sign-in (or
     * after updating from a version without the watermark) pulls every show.
     */
    suspend fun refresh() {
        if (_refreshState.value == RefreshState.Refreshing) return
        _refreshState.value = RefreshState.Refreshing
        try {
            // A job of its own, so stopRefresh can end the pull without
            // cancelling whoever asked for it.
            coroutineScope {
                val job = launch { pull() }
                pulling = job
                job.join()
            }
        } catch (error: SyncException) {
            _refreshState.value = RefreshState.Failed(error.toUserMessage())
        } finally {
            // Cancelled (the screen that asked went away) or failed in a way
            // we don't report: never leave the guard above latched.
            if (_refreshState.value == RefreshState.Refreshing) {
                _refreshState.value = RefreshState.Idle
            }
        }
    }

    /** Ends a refresh in flight and returns once it has stopped writing. */
    suspend fun stopRefresh() {
        pulling?.cancelAndJoin()
    }

    private suspend fun pull() {
        val timestamp = now()
        val subscriptions = backend.fetchSubscriptions()

        // Remove unsubscribed podcasts, deleting their downloads first.
        val keepUuids = subscriptions.map { it.uuid }
        val removedUuids = podcastDao.allUuids().filterNot { it in keepUuids }
        removedUuids.forEach { uuid ->
            episodeDao.downloadedFilePaths(uuid).forEach { path -> File(path).delete() }
            onShowRemoved(uuid)
        }
        // Files and rows go together. An empty list is a real "no
        // subscriptions": a malformed response fails to parse instead.
        podcastDao.deleteNotIn(keepUuids)
        pruneShowPrefs(keepUuids.toSet())

        // Only shows with episodes stored can ask for "what's new since".
        // Never-fetched shows, or every show if that call fails, get their
        // whole catalog instead.
        val newest = episodeDao.newestEpisodes()
            .mapNotNull { row -> row.episodeUuid?.let { row.podcastUuid to it } }
            .toMap()
        val known = subscriptions.mapNotNull { podcast -> newest[podcast.uuid]?.let { podcast.uuid to it } }.toMap()
        val updates: Map<String, RemoteNewEpisodes>? = try {
            if (known.isEmpty()) emptyMap() else backend.fetchNewEpisodes(known)
        } catch (error: SyncException) {
            if (error is SyncException.SignedOut) throw error
            null
        }

        // Without a watermark there's no "changed since", so every show's
        // state is pulled once. The watermark starts a little before this
        // refresh to cover any gap between this clock and the server's;
        // changes in the overlap are applied twice, which is harmless.
        val watermark = syncMetaDao.get(KEY_EPISODE_WATERMARK)?.toLongOrNull()

        // With "what's new" unanswered, every known show would need its whole
        // catalog. On mobile data they keep what's saved, and the next refresh asks again.
        val keepSaved = updates == null && !unmetered()

        // A single podcast failing shouldn't sink the whole refresh; remember
        // the failure, keep going.
        var failures = 0
        subscriptions.forEach { podcast ->
            val isNew = podcast.uuid !in known
            val fresh = updates?.get(podcast.uuid)
            if (!isNew && keepSaved) {
                podcastDao.updateSubscription(podcast.uuid, podcast.title, podcast.author, timestamp, podcast.dateAddedMs)
            } else if (isNew || updates == null || fresh?.complete == false) {
                val episodes = try {
                    backend.fetchEpisodes(podcast.uuid)
                } catch (error: SyncException) {
                    if (error is SyncException.SignedOut) throw error
                    failures++
                    return@forEach
                }
                storeCatalog(podcast, episodes, timestamp)
            } else {
                podcastDao.updateSubscription(podcast.uuid, podcast.title, podcast.author, timestamp, podcast.dateAddedMs)
                if (fresh != null && fresh.episodes.isNotEmpty()) {
                    episodeDao.upsertCatalog(fresh.episodes.map { it.toEntity() })
                    podcastDao.recountEpisodes(podcast.uuid)
                }
            }
            if (watermark == null || isNew) {
                try {
                    pullEpisodeStates(podcast.uuid)
                } catch (error: SyncException) {
                    if (error is SyncException.SignedOut) throw error
                    failures++
                }
            }
        }

        var changesFailed = false
        if (watermark == null) {
            // A show whose state didn't arrive would stay stale until opened,
            // so the full pull runs again next time instead.
            if (failures == 0) {
                syncMetaDao.put(SyncMetaEntity(KEY_EPISODE_WATERMARK, (timestamp - WATERMARK_MARGIN_MS).toString()))
            }
        } else {
            try {
                val result = backend.fetchEpisodeChanges(watermark)
                episodeDao.applyServerChanges(
                    result.changes.map {
                        ServerEpisodeChange(it.uuid, it.positionSec, it.playStatus, it.archived, it.starred)
                    },
                    timestamp,
                )
                // Only once they're stored: a failure above asks again from the old one.
                syncMetaDao.put(SyncMetaEntity(KEY_EPISODE_WATERMARK, result.watermarkMs.toString()))
            } catch (error: SyncException) {
                if (error is SyncException.SignedOut) throw error
                changesFailed = true
            }
        }

        // Server progress overlay (skips episodes with pending local pushes).
        backend.fetchInProgress().forEach { state ->
            episodeDao.applyServerProgress(
                uuid = state.uuid,
                positionSec = state.positionSec,
                playStatus = state.playStatus,
                updatedAt = timestamp,
            )
        }

        _refreshState.value = when {
            failures > 0 -> RefreshState.Failed("$failures show(s) failed to refresh")
            keepSaved -> RefreshState.Failed("Couldn't check for new episodes. Showing saved library.")
            changesFailed -> RefreshState.Failed("Played and archived changes didn't sync. Try again.")
            else -> RefreshState.Idle
        }
        if (_refreshState.value == RefreshState.Idle) {
            syncMetaDao.put(SyncMetaEntity(KEY_REFRESHED_AT, timestamp.toString()))
        }
    }

    private suspend fun storeCatalog(podcast: RemotePodcast, episodes: List<RemoteEpisode>, timestamp: Long) {
        podcastDao.upsertAll(
            listOf(
                PodcastEntity(
                    uuid = podcast.uuid,
                    title = podcast.title,
                    author = podcast.author,
                    episodeCount = episodes.size,
                    latestEpisodeAt = episodes.maxOfOrNull { it.publishedAtMs },
                    updatedAt = timestamp,
                    dateAdded = podcast.dateAddedMs,
                ),
            ),
        )
        episodeDao.upsertCatalog(episodes.map { it.toEntity() })
    }

    /**
     * Leaves the show on the account first. Only once the server agrees do its
     * episodes, downloads, notes and per-show choices go from the phone, so a
     * failure changes nothing. Up Next is left as the server has it.
     */
    suspend fun unsubscribe(podcastUuid: String): Boolean {
        try {
            backend.unsubscribe(podcastUuid)
        } catch (_: SyncException) {
            return false
        }
        episodeDao.downloadedFilePaths(podcastUuid).forEach { path -> File(path).delete() }
        podcastDao.delete(podcastUuid)
        onShowRemoved(podcastUuid)
        pruneShowPrefs(podcastDao.allUuids().toSet())
        return true
    }

    fun clearRefreshError() {
        if (_refreshState.value is RefreshState.Failed) {
            _refreshState.value = RefreshState.Idle
        }
    }
}

private fun SyncException.toUserMessage(): String = when (this) {
    is SyncException.Network -> "No connection. Showing saved library."
    is SyncException.Server -> "Pocket Casts is unavailable ($status). Showing saved library."
    is SyncException.SignedOut -> "Session expired. Sign in again."
}

private fun RemoteEpisode.toEntity() = EpisodeEntity(
    uuid = uuid,
    podcastUuid = podcastUuid,
    title = title,
    publishedAt = publishedAtMs,
    durationSec = durationSec,
    audioUrl = audioUrl,
)

private const val KEY_EPISODE_WATERMARK = "episode_changes_watermark"
private const val KEY_REFRESHED_AT = "library_refreshed_at"
private const val WATERMARK_MARGIN_MS = 10 * 60 * 1000L
