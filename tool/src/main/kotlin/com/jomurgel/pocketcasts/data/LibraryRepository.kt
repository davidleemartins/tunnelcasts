package com.jomurgel.pocketcasts.data

import com.jomurgel.pocketcasts.data.db.EpisodeDao
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PodcastBadgeStats
import com.jomurgel.pocketcasts.data.db.PodcastDao
import com.jomurgel.pocketcasts.data.db.PodcastEntity
import com.jomurgel.pocketcasts.data.db.ServerEpisodeState
import com.jomurgel.pocketcasts.data.sync.SyncBackend
import com.jomurgel.pocketcasts.data.sync.SyncException
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private val now: () -> Long = { System.currentTimeMillis() },
    /** Drops per-show display choices for shows that left the subscription list. */
    private val pruneShowPrefs: suspend (keep: Set<String>) -> Unit = {},
) {
    val podcasts: Flow<List<PodcastEntity>> = podcastDao.observeAll()
    val inProgress: Flow<List<EpisodeEntity>> = episodeDao.observeInProgress()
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

    private val _refreshState = MutableStateFlow<RefreshState>(RefreshState.Idle)
    val refreshState: StateFlow<RefreshState> = _refreshState.asStateFlow()

    @Volatile
    private var pulling: Job? = null

    /** Full pull: subscriptions, per-podcast catalogs, then progress overlay. */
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
        }
        // Files and rows go together. An empty list is a real "no
        // subscriptions": a malformed response fails to parse instead.
        podcastDao.deleteNotIn(keepUuids)
        pruneShowPrefs(keepUuids.toSet())

        // Per-podcast catalogs, then that show's played/archived state so
        // badges reflect other devices. A single podcast failing shouldn't
        // sink the whole refresh; remember the failure, keep going.
        var failures = 0
        subscriptions.forEach { podcast ->
            val episodes = try {
                backend.fetchEpisodes(podcast.uuid)
            } catch (error: SyncException) {
                if (error is SyncException.SignedOut) throw error
                failures++
                return@forEach
            }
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
            episodeDao.upsertCatalog(
                episodes.map {
                    EpisodeEntity(
                        uuid = it.uuid,
                        podcastUuid = it.podcastUuid,
                        title = it.title,
                        publishedAt = it.publishedAtMs,
                        durationSec = it.durationSec,
                        audioUrl = it.audioUrl,
                    )
                },
            )
            try {
                pullEpisodeStates(podcast.uuid)
            } catch (error: SyncException) {
                if (error is SyncException.SignedOut) throw error
                failures++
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

        _refreshState.value = if (failures > 0) {
            RefreshState.Failed("$failures show(s) failed to refresh")
        } else {
            RefreshState.Idle
        }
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
