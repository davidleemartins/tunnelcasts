package com.jomurgel.pocketcasts.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/**
 * Catalog writes must NEVER clobber local playback/download columns, so
 * refresh paths use insert-ignore + targeted UPDATE of catalog columns only.
 */
@Dao
interface PodcastDao {

    @Query("SELECT * FROM podcasts ORDER BY title COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<PodcastEntity>>

    @Query("SELECT * FROM podcasts WHERE uuid = :uuid")
    suspend fun get(uuid: String): PodcastEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(podcasts: List<PodcastEntity>)

    @Query(
        "UPDATE podcasts SET title = :title, author = :author, episode_count = :episodeCount, " +
            "latest_episode_at = :latestEpisodeAt, updated_at = :updatedAt, " +
            // A response missing the date shouldn't erase one we already have.
            "date_added = COALESCE(:dateAdded, date_added) WHERE uuid = :uuid",
    )
    suspend fun updateCatalog(
        uuid: String,
        title: String,
        author: String,
        episodeCount: Int,
        latestEpisodeAt: Long?,
        updatedAt: Long,
        dateAdded: Long?,
    )

    /**
     * NEVER use OnConflictStrategy.REPLACE here: Room implements it as
     * delete+insert, which fires the episodes CASCADE and wipes positions and
     * download paths on every refresh.
     */
    @Transaction
    suspend fun upsertAll(podcasts: List<PodcastEntity>) {
        insertIgnore(podcasts)
        podcasts.forEach {
            updateCatalog(it.uuid, it.title, it.author, it.episodeCount, it.latestEpisodeAt, it.updatedAt, it.dateAdded)
        }
    }

    @Query("DELETE FROM podcasts WHERE uuid NOT IN (:keepUuids)")
    suspend fun deleteNotIn(keepUuids: List<String>)

    @Query("SELECT COUNT(*) FROM podcasts")
    suspend fun count(): Int

    /** Subscription details for a show whose catalog wasn't fetched this time. */
    @Query(
        "UPDATE podcasts SET title = :title, author = :author, updated_at = :updatedAt, " +
            "date_added = COALESCE(:dateAdded, date_added) WHERE uuid = :uuid",
    )
    suspend fun updateSubscription(uuid: String, title: String, author: String, updatedAt: Long, dateAdded: Long?)

    /** Recounts a show from its stored episodes, after new ones were added without a full catalog. */
    @Query(
        "UPDATE podcasts SET " +
            "episode_count = (SELECT COUNT(*) FROM episodes WHERE podcast_uuid = :uuid), " +
            "latest_episode_at = (SELECT MAX(published_at) FROM episodes WHERE podcast_uuid = :uuid) " +
            "WHERE uuid = :uuid",
    )
    suspend fun recountEpisodes(uuid: String)

    @Query("SELECT uuid FROM podcasts")
    suspend fun allUuids(): List<String>

    /** Its episodes, show notes and cover record go with it (foreign key cascades). */
    @Query("DELETE FROM podcasts WHERE uuid = :uuid")
    suspend fun delete(uuid: String)
}

@Dao
interface EpisodeDao {

    @Query("SELECT * FROM episodes WHERE podcast_uuid = :podcastUuid ORDER BY published_at DESC")
    fun observeByPodcast(podcastUuid: String): Flow<List<EpisodeEntity>>

    /** Started and not finished. Archived ones were put aside on purpose, so they stay out. */
    @Query(
        "SELECT * FROM episodes WHERE play_status = ${PlayStatus.IN_PROGRESS} AND is_archived = 0 " +
            "ORDER BY position_updated_at DESC",
    )
    fun observeInProgress(): Flow<List<EpisodeEntity>>

    @Query("SELECT COUNT(*) FROM episodes WHERE play_status = ${PlayStatus.IN_PROGRESS} AND is_archived = 0")
    fun observeInProgressCount(): Flow<Int>

    @Query("SELECT * FROM episodes WHERE starred = 1 ORDER BY published_at DESC")
    fun observeStarred(): Flow<List<EpisodeEntity>>

    @Query("SELECT COUNT(*) FROM episodes WHERE starred = 1")
    fun observeStarredCount(): Flow<Int>

    @Query("SELECT * FROM episodes WHERE download_state = ${DownloadState.DONE} ORDER BY published_at DESC")
    fun observeDownloaded(): Flow<List<EpisodeEntity>>

    @Query("SELECT * FROM episodes WHERE uuid IN (:uuids)")
    fun observeMany(uuids: List<String>): Flow<List<EpisodeEntity>>

    @Query("SELECT * FROM episodes WHERE uuid = :uuid")
    suspend fun get(uuid: String): EpisodeEntity?

    @Query("SELECT * FROM episodes WHERE uuid = :uuid")
    fun observe(uuid: String): Flow<EpisodeEntity?>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(episodes: List<EpisodeEntity>)

    @Query(
        "UPDATE episodes SET title = :title, published_at = :publishedAt, " +
            "duration_sec = :durationSec, audio_url = :audioUrl WHERE uuid = :uuid",
    )
    suspend fun updateCatalog(uuid: String, title: String, publishedAt: Long, durationSec: Long, audioUrl: String)

    @Transaction
    suspend fun upsertCatalog(episodes: List<EpisodeEntity>) {
        insertIgnore(episodes)
        episodes.forEach {
            updateCatalog(it.uuid, it.title, it.publishedAt, it.durationSec, it.audioUrl)
        }
    }

    /**
     * Server overlay: skipped entirely when the episode has a pending local
     * push (local wins until the outbox drains).
     */
    @Query(
        "UPDATE episodes SET position_sec = :positionSec, play_status = :playStatus, " +
            "position_updated_at = :updatedAt WHERE uuid = :uuid " +
            "AND uuid NOT IN (SELECT episode_uuid FROM pending_progress)",
    )
    suspend fun applyServerProgress(uuid: String, positionSec: Long, playStatus: Int, updatedAt: Long)

    @Query("SELECT file_path FROM episodes WHERE podcast_uuid = :podcastUuid AND file_path IS NOT NULL")
    suspend fun downloadedFilePaths(podcastUuid: String): List<String>

    @Query(
        "UPDATE episodes SET position_sec = :positionSec, play_status = :playStatus, " +
            "position_updated_at = :updatedAt WHERE uuid = :uuid",
    )
    suspend fun updateLocalProgress(uuid: String, positionSec: Long, playStatus: Int, updatedAt: Long)

    /** Several finished at once, each at its own end. */
    @Query(
        "UPDATE episodes SET position_sec = duration_sec, play_status = ${PlayStatus.COMPLETE}, " +
            "position_updated_at = :updatedAt WHERE uuid IN (:uuids)",
    )
    suspend fun markCompleted(uuids: List<String>, updatedAt: Long)

    @Query(
        "UPDATE episodes SET download_state = :state, download_progress = :progress, " +
            "file_path = :filePath WHERE uuid = :uuid",
    )
    suspend fun updateDownloadState(uuid: String, state: Int, progress: Int, filePath: String?)

    /** Queued/mid-flight downloads that died with the process become failed. */
    @Query(
        "UPDATE episodes SET download_state = ${DownloadState.FAILED}, download_progress = 0, " +
            "file_path = NULL WHERE download_state IN (${DownloadState.QUEUED}, ${DownloadState.DOWNLOADING})",
    )
    suspend fun resetInterruptedDownloads()

    @Query("SELECT * FROM episodes WHERE download_state = ${DownloadState.DONE}")
    suspend fun downloadedEpisodes(): List<EpisodeEntity>

    /**
     * A show's whole server state in one transaction. Big shows report
     * hundreds of episodes, and a transaction per row makes refresh crawl.
     */
    @Transaction
    suspend fun applyServerStates(states: List<ServerEpisodeState>, updatedAt: Long) {
        states.forEach {
            applyServerProgress(it.uuid, it.positionSec, it.playStatus, updatedAt)
            applyServerFlags(it.uuid, it.archived, it.starred)
        }
    }

    /**
     * Home badges for every subscribed show. The (podcast_uuid, is_archived, play_status) index
     * answers the unfinished count, (podcast_uuid, published_at) the newest episode.
     */
    @Query(
        "SELECT p.uuid AS podcast_uuid, " +
            "(SELECT COUNT(*) FROM episodes e WHERE e.podcast_uuid = p.uuid " +
            "AND e.play_status != ${PlayStatus.COMPLETE} AND e.is_archived = 0) AS unfinished, " +
            "COALESCE((SELECT e.play_status = ${PlayStatus.UNPLAYED} AND e.is_archived = 0 FROM episodes e " +
            "WHERE e.podcast_uuid = p.uuid ORDER BY e.published_at DESC LIMIT 1), 0) AS latest_unplayed " +
            "FROM podcasts p",
    )
    fun observeBadgeStats(): Flow<List<PodcastBadgeStats>>

    @Query(
        "SELECT p.uuid AS podcast_uuid, (SELECT e.uuid FROM episodes e WHERE e.podcast_uuid = p.uuid " +
            "ORDER BY e.published_at DESC LIMIT 1) AS episode_uuid FROM podcasts p",
    )
    suspend fun newestEpisodes(): List<NewestEpisode>

    /**
     * Changes from another device, where each record carries only the fields
     * that changed. Same guards as the full overlay: a pending local push wins.
     */
    @Transaction
    suspend fun applyServerChanges(changes: List<ServerEpisodeChange>, updatedAt: Long) {
        changes.forEach {
            if (it.positionSec != null || it.playStatus != null) {
                applyServerProgressChange(it.uuid, it.positionSec, it.playStatus, updatedAt)
            }
            if (it.archived != null || it.starred != null) {
                applyServerFlagChange(it.uuid, it.archived, it.starred)
            }
        }
    }

    @Query(
        "UPDATE episodes SET position_sec = COALESCE(:positionSec, position_sec), " +
            "play_status = COALESCE(:playStatus, play_status), position_updated_at = :updatedAt " +
            "WHERE uuid = :uuid AND uuid NOT IN (SELECT episode_uuid FROM pending_progress)",
    )
    suspend fun applyServerProgressChange(uuid: String, positionSec: Long?, playStatus: Int?, updatedAt: Long)

    @Query(
        "UPDATE episodes SET is_archived = COALESCE(:archived, is_archived), starred = COALESCE(:starred, starred) " +
            "WHERE uuid = :uuid AND uuid NOT IN (SELECT episode_uuid FROM pending_episode_state)",
    )
    suspend fun applyServerFlagChange(uuid: String, archived: Boolean?, starred: Boolean?)

    /** Server flags overlay; skipped while a local flag push is pending. */
    @Query(
        "UPDATE episodes SET is_archived = :archived, starred = :starred WHERE uuid = :uuid " +
            "AND uuid NOT IN (SELECT episode_uuid FROM pending_episode_state)",
    )
    suspend fun applyServerFlags(uuid: String, archived: Boolean, starred: Boolean)

    @Query("UPDATE episodes SET is_archived = :archived WHERE uuid = :uuid")
    suspend fun updateArchived(uuid: String, archived: Boolean)

    @Query("UPDATE episodes SET starred = :starred WHERE uuid = :uuid")
    suspend fun updateStarred(uuid: String, starred: Boolean)
}

@Dao
interface PendingEpisodeStateDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PendingEpisodeStateEntity)

    @Query("SELECT * FROM pending_episode_state WHERE episode_uuid = :episodeUuid")
    suspend fun get(episodeUuid: String): PendingEpisodeStateEntity?

    @Query("SELECT * FROM pending_episode_state ORDER BY queued_at ASC")
    suspend fun all(): List<PendingEpisodeStateEntity>

    @Query("DELETE FROM pending_episode_state WHERE episode_uuid = :episodeUuid AND queued_at = :queuedAt")
    suspend fun delete(episodeUuid: String, queuedAt: Long)
}

@Dao
interface PendingProgressDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PendingProgressEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<PendingProgressEntity>)

    @Query("SELECT * FROM pending_progress ORDER BY queued_at ASC")
    suspend fun all(): List<PendingProgressEntity>

    /** Delete only if the row hasn't been replaced by a newer update since. */
    @Query("DELETE FROM pending_progress WHERE episode_uuid = :episodeUuid AND queued_at = :queuedAt")
    suspend fun delete(episodeUuid: String, queuedAt: Long)
}

@Dao
interface ShowNotesDao {

    @Query("SELECT * FROM show_notes WHERE episode_uuid = :episodeUuid")
    suspend fun get(episodeUuid: String): ShowNotesEntity?

    // Nothing references show_notes, so a replace here can't cascade anywhere.
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ShowNotesEntity)
}

@Dao
interface ArtworkDao {

    @Query("SELECT * FROM artwork WHERE podcast_uuid = :podcastUuid")
    suspend fun get(podcastUuid: String): ArtworkEntity?

    // Nothing references artwork, so a replace here can't cascade anywhere.
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ArtworkEntity)

    @Query("DELETE FROM artwork")
    suspend fun deleteAll()
}

@Dao
interface SyncMetaDao {

    @Query("SELECT value FROM sync_meta WHERE `key` = :key")
    suspend fun get(key: String): String?

    @Query("SELECT value FROM sync_meta WHERE `key` = :key")
    fun observe(key: String): Flow<String?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entity: SyncMetaEntity)

    @Query("DELETE FROM sync_meta WHERE `key` IN (:keys)")
    suspend fun delete(keys: List<String>)
}
