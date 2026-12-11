package com.jomurgel.pocketcasts.data.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

@Serializable
internal class EmptyRequestDto

@Serializable
internal data class PodcastUuidRequestDto(
    @SerialName("uuid") val uuid: String,
)

@Serializable
internal data class ShowNotesResponseDto(
    @SerialName("show_notes") val showNotes: String? = null,
)

@Serializable
internal data class PodcastListRequestDto(
    @SerialName("v") val v: String = "1",
)

@Serializable
internal data class PodcastListResponseDto(
    // Required on purpose: an absent list must fail parsing rather than read as
    // "no subscriptions", which would remove the whole library.
    @SerialName("podcasts") val podcasts: List<PodcastDto>,
)

@Serializable
internal data class PodcastDto(
    @SerialName("uuid") val uuid: String,
    @SerialName("title") val title: String = "",
    @SerialName("author") val author: String = "",
    @SerialName("dateAdded") val dateAdded: String? = null,
)

@Serializable
internal data class InProgressResponseDto(
    @SerialName("episodes") val episodes: List<EpisodeStateDto> = emptyList(),
)

@Serializable
internal data class EpisodeStateDto(
    @SerialName("uuid") val uuid: String,
    @SerialName("podcastUuid") val podcastUuid: String? = null,
    @SerialName("playedUpTo") val playedUpTo: Long = 0,
    @SerialName("playingStatus") val playingStatus: Int = 2,
    @SerialName("duration") val duration: Double = 0.0,
)

// --- cache.pocketcasts.com catalog ---

@Serializable
internal data class CachePodcastResponseDto(
    @SerialName("podcast") val podcast: CachePodcastDto,
)

@Serializable
internal data class CachePodcastDto(
    @SerialName("uuid") val uuid: String,
    @SerialName("title") val title: String? = null,
    @SerialName("author") val author: String? = null,
    @SerialName("episodes") val episodes: List<CacheEpisodeDto> = emptyList(),
)

@Serializable
internal data class CacheEpisodeDto(
    @SerialName("uuid") val uuid: String,
    @SerialName("title") val title: String? = null,
    @SerialName("url") val url: String? = null,
    @SerialName("duration") val duration: Double? = null,
    @SerialName("published") val published: String? = null,
)

// --- progress push (/sync/update_episode) ---

@Serializable
internal data class EpisodeSyncRequestDto(
    @SerialName("uuid") val uuid: String,
    @SerialName("podcast") val podcast: String,
    @SerialName("position") val position: Long,
    @SerialName("duration") val duration: Long,
    @SerialName("status") val status: Int,
)

// --- up next sync (/up_next/sync) ---

@Serializable
internal data class UpNextSyncRequestDto(
    @SerialName("deviceTime") val deviceTime: Long,
    @SerialName("version") val version: String = "2",
    @SerialName("upNext") val upNext: UpNextBodyDto,
)

@Serializable
internal data class UpNextBodyDto(
    @SerialName("serverModified") val serverModified: Long,
    @SerialName("changes") val changes: List<UpNextChangeDto>,
)

@Serializable
internal data class UpNextChangeDto(
    @SerialName("action") val action: Int,
    @SerialName("modified") val modified: Long,
    @SerialName("uuid") val uuid: String? = null,
    @SerialName("title") val title: String? = null,
    @SerialName("url") val url: String? = null,
    @SerialName("published") val published: String? = null,
    @SerialName("podcast") val podcast: String? = null,
    @SerialName("episodes") val episodes: List<UpNextReplaceEpisodeDto>? = null,
)

/** One episode in a REPLACE change's full order. */
@Serializable
internal data class UpNextReplaceEpisodeDto(
    @SerialName("uuid") val uuid: String,
    @SerialName("title") val title: String,
    @SerialName("url") val url: String,
    @SerialName("podcast") val podcast: String,
)

@Serializable
internal data class UpNextSyncResponseDto(
    @SerialName("serverModified") val serverModified: Long = 0,
    @SerialName("episodes") val episodes: List<QueueEpisodeDto>? = null,
)

@Serializable
internal data class QueueEpisodeDto(
    @SerialName("uuid") val uuid: String,
    @SerialName("title") val title: String? = null,
    @SerialName("url") val url: String? = null,
    @SerialName("podcast") val podcast: String? = null,
    @SerialName("published") val published: String? = null,
)

// --- record sync push (/user/sync/update, proto3 JSON mapping) ---

@Serializable
internal data class SyncUpdateRequestDto(
    @SerialName("deviceUtcTimeMs") val deviceUtcTimeMs: Long,
    @SerialName("lastModified") val lastModified: Long = 0,
    @SerialName("deviceId") val deviceId: String,
    @SerialName("records") val records: List<RecordDto>,
)

@Serializable
internal data class RecordDto(
    @SerialName("episode") val episode: EpisodeRecordDto,
)

@Serializable
internal data class EpisodeRecordDto(
    @SerialName("uuid") val uuid: String,
    @SerialName("podcastUuid") val podcastUuid: String,
    @SerialName("isDeleted") val isDeleted: Boolean? = null,
    @SerialName("isDeletedModified") val isDeletedModified: Long? = null,
    @SerialName("starred") val starred: Boolean? = null,
    @SerialName("starredModified") val starredModified: Long? = null,
)

// --- per-podcast user state (/user/podcast/episodes) ---

@Serializable
internal data class PodcastEpisodesRequestDto(
    @SerialName("uuid") val uuid: String,
)

@Serializable
internal data class PodcastEpisodesResponseDto(
    @SerialName("episodes") val episodes: List<EpisodeUserStateDto> = emptyList(),
)

@Serializable
internal data class EpisodeUserStateDto(
    @SerialName("uuid") val uuid: String,
    @SerialName("playingStatus") val playingStatus: Int = 1,
    @SerialName("playedUpTo") val playedUpTo: Long = 0,
    @SerialName("isDeleted") val isDeleted: Boolean = false,
    @SerialName("starred") val starred: Boolean = false,
)

// --- sync changes since a watermark (/user/sync/update read, proto3 JSON: int64s are strings) ---

@Serializable
internal data class SyncUpdateResponseDto(
    @SerialName("lastModified") val lastModified: JsonPrimitive? = null,
    @SerialName("records") val records: List<SyncRecordDto> = emptyList(),
)

/** One record per change; only episode records are read, the other kinds are skipped. */
@Serializable
internal data class SyncRecordDto(
    @SerialName("episode") val episode: EpisodeChangeDto? = null,
)

/** Only the fields that changed are present. */
@Serializable
internal data class EpisodeChangeDto(
    @SerialName("uuid") val uuid: String,
    @SerialName("podcastUuid") val podcastUuid: String = "",
    @SerialName("playingStatus") val playingStatus: Int? = null,
    @SerialName("playedUpTo") val playedUpTo: JsonPrimitive? = null,
    @SerialName("isDeleted") val isDeleted: Boolean? = null,
    @SerialName("starred") val starred: Boolean? = null,
)

// --- new episodes across shows (refresh.pocketcasts.com/user/update, form-encoded) ---

@Serializable
internal data class RefreshEnvelopeDto(
    @SerialName("status") val status: String = "",
    @SerialName("message") val message: String? = null,
    @SerialName("result") val result: RefreshResultDto? = null,
)

@Serializable
internal data class RefreshResultDto(
    // An object keyed by podcast uuid. Kept loose so an empty array, which some
    // servers send for an empty map, reads as nothing new instead of an error.
    @SerialName("podcast_updates") val podcastUpdates: JsonElement? = null,
)

@Serializable
internal data class RefreshEpisodeDto(
    @SerialName("uuid") val uuid: String,
    @SerialName("url") val url: String? = null,
    @SerialName("title") val title: String? = null,
    @SerialName("duration_in_secs") val durationSecs: Double? = null,
    /** "2026-12-08 09:00:00", in UTC. */
    @SerialName("published_at") val publishedAt: String? = null,
)
