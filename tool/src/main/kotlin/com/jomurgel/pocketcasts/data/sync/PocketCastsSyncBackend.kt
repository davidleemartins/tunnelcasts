package com.jomurgel.pocketcasts.data.sync

import com.jomurgel.pocketcasts.data.api.PocketCastsSyncApi
import com.jomurgel.pocketcasts.data.api.UpNextBodyDto
import com.jomurgel.pocketcasts.data.api.UpNextChangeDto
import com.jomurgel.pocketcasts.data.api.UpNextReplaceEpisodeDto
import com.jomurgel.pocketcasts.data.api.EpisodeRecordDto
import com.jomurgel.pocketcasts.data.api.RecordDto
import com.jomurgel.pocketcasts.data.api.SyncUpdateRequestDto
import com.jomurgel.pocketcasts.data.api.UpNextSyncRequestDto
import com.jomurgel.pocketcasts.data.db.PlayStatus
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Maps Pocket Casts wire types to the backend-neutral domain types. */
class PocketCastsSyncBackend(
    private val api: PocketCastsSyncApi,
    private val now: () -> Long = { System.currentTimeMillis() },
) : SyncBackend {

    override suspend fun fetchSubscriptions(): List<RemotePodcast> =
        api.podcastList().podcasts.map {
            RemotePodcast(
                uuid = it.uuid,
                title = it.title,
                author = it.author,
                dateAddedMs = isoToEpochMsOrNull(it.dateAdded),
            )
        }

    override suspend fun fetchEpisodes(podcastUuid: String): List<RemoteEpisode> {
        val podcast = api.podcastCatalog(podcastUuid).podcast
        return podcast.episodes.mapNotNull { episode ->
            val url = episode.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            RemoteEpisode(
                uuid = episode.uuid,
                podcastUuid = podcastUuid,
                title = episode.title.orEmpty(),
                publishedAtMs = isoToEpochMs(episode.published),
                durationSec = (episode.duration ?: 0.0).toLong(),
                audioUrl = url,
            )
        }
    }

    override suspend fun syncUpNext(serverModified: Long, changes: List<RemoteQueueChange>): RemoteQueueResult {
        val response = api.upNextSync(
            UpNextSyncRequestDto(
                deviceTime = now(),
                upNext = UpNextBodyDto(
                    serverModified = serverModified,
                    changes = changes.map {
                        UpNextChangeDto(
                            action = it.action,
                            modified = it.modifiedAtMs,
                            uuid = it.episodeUuid,
                            title = it.title,
                            url = it.audioUrl,
                            podcast = it.podcastUuid,
                            published = it.publishedIso,
                            episodes = it.episodes?.map { episode ->
                                UpNextReplaceEpisodeDto(episode.uuid, episode.title, episode.audioUrl, episode.podcastUuid)
                            },
                        )
                    },
                ),
            ),
        )
        return RemoteQueueResult(
            serverModified = response.serverModified,
            episodes = response.episodes?.mapNotNull { episode ->
                val podcastUuid = episode.podcast ?: return@mapNotNull null
                RemoteQueueEpisode(
                    uuid = episode.uuid,
                    title = episode.title.orEmpty(),
                    audioUrl = episode.url.orEmpty(),
                    podcastUuid = podcastUuid,
                )
            },
        )
    }

    override suspend fun fetchEpisodeUserStates(podcastUuid: String): List<RemoteEpisodeUserState> =
        api.podcastEpisodes(podcastUuid).episodes.map {
            RemoteEpisodeUserState(
                uuid = it.uuid,
                positionSec = it.playedUpTo,
                playStatus = it.playingStatus.coerceIn(PlayStatus.UNPLAYED, PlayStatus.COMPLETE),
                archived = it.isDeleted,
                starred = it.starred,
            )
        }

    override suspend fun pushEpisodeFlags(changes: List<RemoteEpisodeFlagChange>) {
        if (changes.isEmpty()) return
        api.pushEpisodeRecords(
            SyncUpdateRequestDto(
                deviceUtcTimeMs = now(),
                deviceId = DEVICE_ID,
                records = changes.map {
                    RecordDto(
                        EpisodeRecordDto(
                            uuid = it.episodeUuid,
                            podcastUuid = it.podcastUuid,
                            isDeleted = it.archived,
                            isDeletedModified = it.archived?.let { _ -> it.modifiedAtMs },
                            starred = it.starred,
                            starredModified = it.starred?.let { _ -> it.modifiedAtMs },
                        ),
                    )
                },
            ),
        )
    }

    override suspend fun fetchNewEpisodes(newestKnown: Map<String, String>): Map<String, RemoteNewEpisodes> {
        val result = mutableMapOf<String, RemoteNewEpisodes>()
        newestKnown.entries.chunked(REFRESH_BATCH_SIZE).forEach { batch ->
            api.podcastUpdates(batch.map { it.key }, batch.map { it.value }).forEach { (podcastUuid, episodes) ->
                result[podcastUuid] = RemoteNewEpisodes(
                    episodes = episodes.mapNotNull { episode ->
                        val url = episode.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        RemoteEpisode(
                            uuid = episode.uuid,
                            podcastUuid = podcastUuid,
                            title = episode.title.orEmpty(),
                            publishedAtMs = utcToEpochMs(episode.publishedAt),
                            durationSec = (episode.durationSecs ?: 0.0).toLong(),
                            audioUrl = url,
                        )
                    },
                    complete = episodes.size < REFRESH_EPISODE_CAP,
                )
            }
        }
        return result
    }

    override suspend fun fetchEpisodeChanges(sinceMs: Long): RemoteEpisodeChanges {
        val response = api.syncChanges(
            SyncUpdateRequestDto(
                deviceUtcTimeMs = now(),
                lastModified = sinceMs,
                deviceId = DEVICE_ID,
                records = emptyList(),
            ),
        )
        val watermark = response.lastModified?.content?.toLongOrNull()
            ?: throw SyncException.Server(200, "Sync response had no lastModified")
        return RemoteEpisodeChanges(
            watermarkMs = watermark,
            changes = response.records.mapNotNull { it.episode }.map {
                RemoteEpisodeChange(
                    uuid = it.uuid,
                    podcastUuid = it.podcastUuid,
                    positionSec = it.playedUpTo?.content?.toDoubleOrNull()?.toLong(),
                    playStatus = it.playingStatus?.coerceIn(PlayStatus.UNPLAYED, PlayStatus.COMPLETE),
                    archived = it.isDeleted,
                    starred = it.starred,
                )
            },
        )
    }

    override suspend fun unsubscribe(podcastUuid: String) = api.unsubscribe(podcastUuid)

    override suspend fun fetchInProgress(): List<RemoteEpisodeState> =
        api.inProgress().episodes.mapNotNull { state ->
            val podcastUuid = state.podcastUuid ?: return@mapNotNull null
            RemoteEpisodeState(
                uuid = state.uuid,
                podcastUuid = podcastUuid,
                positionSec = state.playedUpTo,
                playStatus = state.playingStatus.coerceIn(PlayStatus.UNPLAYED, PlayStatus.COMPLETE),
            )
        }
}

private const val DEVICE_ID = "lightphone-pocketcasts"

// The Pocket Casts app sends at least 100 shows per refresh request.
private const val REFRESH_BATCH_SIZE = 100

// The refresh server returns at most this many new episodes per show; a show
// that hits it may have more, so the caller fetches its whole catalog.
private const val REFRESH_EPISODE_CAP = 10

private val UTC_TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC)

/** "2026-12-08 09:00:00" as the refresh server writes it, in UTC. */
internal fun utcToEpochMs(value: String?): Long {
    if (value.isNullOrBlank()) return 0
    return try {
        Instant.from(UTC_TIMESTAMP.parse(value)).toEpochMilli()
    } catch (_: Exception) {
        isoToEpochMs(value)
    }
}

internal fun isoToEpochMs(value: String?): Long = isoToEpochMsOrNull(value) ?: 0

internal fun isoToEpochMsOrNull(value: String?): Long? {
    if (value.isNullOrBlank()) return null
    return try {
        Instant.parse(value).toEpochMilli()
    } catch (_: Exception) {
        try {
            OffsetDateTime.parse(value).toInstant().toEpochMilli()
        } catch (_: Exception) {
            null
        }
    }
}
