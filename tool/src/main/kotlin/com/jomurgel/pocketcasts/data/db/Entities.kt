package com.jomurgel.pocketcasts.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

object PlayStatus {
    const val UNPLAYED = 1
    const val IN_PROGRESS = 2
    const val COMPLETE = 3
}

object DownloadState {
    const val NONE = 0
    const val QUEUED = 1
    const val DOWNLOADING = 2
    const val DONE = 3
    const val FAILED = 4
}

@Entity(tableName = "podcasts")
data class PodcastEntity(
    @PrimaryKey @ColumnInfo(name = "uuid") val uuid: String,
    @ColumnInfo(name = "title") val title: String,
    @ColumnInfo(name = "author") val author: String = "",
    @ColumnInfo(name = "episode_count") val episodeCount: Int = 0,
    @ColumnInfo(name = "latest_episode_at") val latestEpisodeAt: Long? = null,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    // When the account subscribed; null until a refresh after the 0.2.0 upgrade fills it in.
    @ColumnInfo(name = "date_added") val dateAdded: Long? = null,
)

@Entity(
    tableName = "episodes",
    foreignKeys = [
        ForeignKey(
            entity = PodcastEntity::class,
            parentColumns = ["uuid"],
            childColumns = ["podcast_uuid"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["podcast_uuid", "published_at"]),
        Index(value = ["play_status", "position_updated_at"]),
        Index(value = ["download_state"]),
        // The badges' unfinished count, and Starred's list and count, without scanning every episode.
        Index(value = ["podcast_uuid", "is_archived", "play_status"]),
        Index(value = ["starred", "published_at"]),
    ],
)
data class EpisodeEntity(
    @PrimaryKey @ColumnInfo(name = "uuid") val uuid: String,
    @ColumnInfo(name = "podcast_uuid") val podcastUuid: String,
    @ColumnInfo(name = "title") val title: String,
    @ColumnInfo(name = "published_at") val publishedAt: Long,
    @ColumnInfo(name = "duration_sec") val durationSec: Long = 0,
    @ColumnInfo(name = "audio_url") val audioUrl: String,
    // playback state (synced)
    @ColumnInfo(name = "position_sec") val positionSec: Long = 0,
    @ColumnInfo(name = "play_status") val playStatus: Int = PlayStatus.UNPLAYED,
    @ColumnInfo(name = "position_updated_at") val positionUpdatedAt: Long = 0,
    // account flags (synced)
    @ColumnInfo(name = "is_archived") val isArchived: Boolean = false,
    @ColumnInfo(name = "starred") val starred: Boolean = false,
    // download state (local only)
    @ColumnInfo(name = "download_state") val downloadState: Int = DownloadState.NONE,
    @ColumnInfo(name = "download_progress") val downloadProgress: Int = 0,
    @ColumnInfo(name = "file_path") val filePath: String? = null,
)

/** On the phone, so it plays without the network. */
val EpisodeEntity.isDownloaded: Boolean
    get() = downloadState == DownloadState.DONE && filePath != null

/** Outbox for progress pushes; PK-upsert keeps only the newest per episode. */
@Entity(tableName = "pending_progress")
data class PendingProgressEntity(
    @PrimaryKey @ColumnInfo(name = "episode_uuid") val episodeUuid: String,
    @ColumnInfo(name = "podcast_uuid") val podcastUuid: String,
    @ColumnInfo(name = "position_sec") val positionSec: Long,
    @ColumnInfo(name = "duration_sec") val durationSec: Long,
    @ColumnInfo(name = "status") val status: Int,
    @ColumnInfo(name = "queued_at") val queuedAt: Long,
)

/** Outbox for archive/starred pushes via /user/sync/update records. */
@Entity(tableName = "pending_episode_state")
data class PendingEpisodeStateEntity(
    @PrimaryKey @ColumnInfo(name = "episode_uuid") val episodeUuid: String,
    @ColumnInfo(name = "podcast_uuid") val podcastUuid: String,
    @ColumnInfo(name = "archived") val archived: Boolean?,
    @ColumnInfo(name = "starred") val starred: Boolean?,
    @ColumnInfo(name = "queued_at") val queuedAt: Long,
)

/** Per-show numbers behind the Home badges, computed in one query. */
data class PodcastBadgeStats(
    @ColumnInfo(name = "podcast_uuid") val podcastUuid: String,
    /** Unplayed or in progress, and not archived. */
    @ColumnInfo(name = "unfinished") val unfinished: Int,
    /** The newest episode hasn't been started and isn't archived. */
    @ColumnInfo(name = "latest_unplayed") val latestUnplayed: Boolean,
)

/** One episode's account state as the server reports it. */
data class ServerEpisodeState(
    val uuid: String,
    val positionSec: Long,
    val playStatus: Int,
    val archived: Boolean,
    val starred: Boolean,
)

/** One episode's changed server state; null fields stay as they are. */
data class ServerEpisodeChange(
    val uuid: String,
    val positionSec: Long? = null,
    val playStatus: Int? = null,
    val archived: Boolean? = null,
    val starred: Boolean? = null,
)

/** A show's newest stored episode, or null when none has been fetched yet. */
data class NewestEpisode(
    @ColumnInfo(name = "podcast_uuid") val podcastUuid: String,
    @ColumnInfo(name = "episode_uuid") val episodeUuid: String?,
)

/** Single-table key/value store for sync watermarks. */
@Entity(tableName = "sync_meta")
data class SyncMetaEntity(
    @PrimaryKey @ColumnInfo(name = "key") val key: String,
    @ColumnInfo(name = "value") val value: String,
)

/** Show notes, broken into blocks and saved as JSON, so an episode opened offline still has them. */
@Entity(
    tableName = "show_notes",
    foreignKeys = [
        ForeignKey(
            entity = EpisodeEntity::class,
            parentColumns = ["uuid"],
            childColumns = ["episode_uuid"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class ShowNotesEntity(
    @PrimaryKey @ColumnInfo(name = "episode_uuid") val episodeUuid: String,
    @ColumnInfo(name = "text") val text: String,
    @ColumnInfo(name = "fetched_at") val fetchedAt: Long,
)

/**
 * When each show's cover was last checked. The images themselves are files;
 * this only decides when to ask the server again.
 */
@Entity(
    tableName = "artwork",
    foreignKeys = [
        ForeignKey(
            entity = PodcastEntity::class,
            parentColumns = ["uuid"],
            childColumns = ["podcast_uuid"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class ArtworkEntity(
    @PrimaryKey @ColumnInfo(name = "podcast_uuid") val podcastUuid: String,
    @ColumnInfo(name = "etag") val etag: String? = null,
    @ColumnInfo(name = "fetched_at") val fetchedAt: Long,
    // No cover, or one that couldn't be converted: draw the placeholder until the next weekly check.
    @ColumnInfo(name = "missing", defaultValue = "0") val missing: Boolean = false,
)
