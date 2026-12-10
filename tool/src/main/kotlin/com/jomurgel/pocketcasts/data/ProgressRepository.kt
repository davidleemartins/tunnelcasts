package com.jomurgel.pocketcasts.data

import com.jomurgel.pocketcasts.data.api.EpisodeSyncRequestDto
import com.jomurgel.pocketcasts.data.api.PocketCastsSyncApi
import com.jomurgel.pocketcasts.data.db.EpisodeDao
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PendingProgressDao
import com.jomurgel.pocketcasts.data.db.PendingProgressEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.data.sync.SyncException
import java.util.concurrent.atomic.AtomicLong

private const val BATCH_SIZE = 500

/**
 * An episode is "played" when within this many seconds of its end, or a tenth
 * of its length for one shorter than five minutes, so a 20-second trailer
 * isn't finished the moment it starts.
 */
const val COMPLETE_THRESHOLD_SEC = 30L

fun progressStatus(positionSec: Long, durationSec: Long): Int {
    val threshold = minOf(COMPLETE_THRESHOLD_SEC, durationSec / 10)
    return when {
        positionSec <= 0 -> PlayStatus.UNPLAYED
        durationSec > 0 && positionSec >= durationSec - threshold -> PlayStatus.COMPLETE
        else -> PlayStatus.IN_PROGRESS
    }
}

/**
 * Records listening progress locally and drains the outbox to the sync
 * service. Local write and outbox write happen together; the push job runs
 * whenever [schedulePush] fires and retries via WorkManager backoff.
 */
class ProgressRepository(
    private val episodeDao: EpisodeDao,
    private val pendingProgressDao: PendingProgressDao,
    private val syncApi: PocketCastsSyncApi?,
    private val schedulePush: () -> Unit,
    private val now: () -> Long = { System.currentTimeMillis() },
) {

    /** [push] false saves the position here and leaves it for the next push to carry. */
    suspend fun record(episodeUuid: String, podcastUuid: String, positionSec: Long, durationSec: Long, push: Boolean = true) {
        write(episodeUuid, podcastUuid, positionSec, durationSec, progressStatus(positionSec, durationSec), schedule = push)
    }

    /**
     * The episode played through to its end. Says so outright instead of
     * deriving it from position and duration, which reads as "unplayed" when
     * the duration isn't known (episodes queued from another device).
     */
    suspend fun recordCompleted(episodeUuid: String, podcastUuid: String, durationSec: Long) {
        write(episodeUuid, podcastUuid, durationSec, durationSec, PlayStatus.COMPLETE)
    }

    /**
     * Several finished at once, as "mark all played" does: written in batches
     * rather than two writes an episode, since every write wakes every screen
     * watching the episodes. One push job covers them all.
     */
    suspend fun recordAllCompleted(episodes: List<EpisodeEntity>) {
        if (episodes.isEmpty()) return
        val timestamp = nextStamp()
        // Kept under SQLite's oldest limit on bound values in one statement.
        episodes.chunked(BATCH_SIZE).forEach { batch ->
            episodeDao.markCompleted(batch.map { it.uuid }, timestamp)
            pendingProgressDao.upsertAll(
                batch.map {
                    PendingProgressEntity(
                        episodeUuid = it.uuid,
                        podcastUuid = it.podcastUuid,
                        positionSec = it.durationSec,
                        durationSec = it.durationSec,
                        status = PlayStatus.COMPLETE,
                        queuedAt = timestamp,
                    )
                },
            )
        }
        schedulePush()
    }

    /** Back to the start and not started, as if it had never been played. */
    suspend fun recordUnplayed(episodeUuid: String, podcastUuid: String, durationSec: Long) {
        write(episodeUuid, podcastUuid, 0, durationSec, PlayStatus.UNPLAYED)
    }

    /**
     * The last outbox stamp handed out. Each is later than the one before,
     * even within a millisecond: drain deletes a row only if its stamp is the
     * one it pushed, and a tie would delete the newer position unsent.
     */
    private val lastStamp = AtomicLong(0)

    private fun nextStamp(): Long {
        val time = now()
        return lastStamp.updateAndGet { previous -> maxOf(time, previous + 1) }
    }

    private suspend fun write(
        episodeUuid: String,
        podcastUuid: String,
        positionSec: Long,
        durationSec: Long,
        status: Int,
        schedule: Boolean = true,
    ) {
        val timestamp = nextStamp()
        episodeDao.updateLocalProgress(episodeUuid, positionSec, status, timestamp)
        pendingProgressDao.upsert(
            PendingProgressEntity(
                episodeUuid = episodeUuid,
                podcastUuid = podcastUuid,
                positionSec = positionSec,
                durationSec = durationSec,
                status = status,
                queuedAt = timestamp,
            ),
        )
        if (schedule) schedulePush()
    }

    sealed interface DrainResult {
        data object Done : DrainResult
        data object Retry : DrainResult
        data object SignedOut : DrainResult
    }

    /** Push every pending row; rows replaced mid-flight survive for next time. */
    suspend fun drain(): DrainResult {
        val api = syncApi ?: return DrainResult.Done
        val pending = pendingProgressDao.all()
        var retry = false
        for (row in pending) {
            try {
                api.pushEpisodeProgress(
                    EpisodeSyncRequestDto(
                        uuid = row.episodeUuid,
                        podcast = row.podcastUuid,
                        position = row.positionSec,
                        duration = row.durationSec,
                        status = row.status,
                    ),
                )
                pendingProgressDao.delete(row.episodeUuid, row.queuedAt)
            } catch (error: SyncException) {
                when (error) {
                    is SyncException.SignedOut -> return DrainResult.SignedOut
                    else -> retry = true
                }
            }
        }
        return if (retry) DrainResult.Retry else DrainResult.Done
    }
}
