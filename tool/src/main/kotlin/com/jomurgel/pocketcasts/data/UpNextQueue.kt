package com.jomurgel.pocketcasts.data

import com.jomurgel.pocketcasts.data.db.SyncMetaDao
import com.jomurgel.pocketcasts.data.db.SyncMetaEntity
import com.jomurgel.pocketcasts.data.sync.QueueAction
import com.jomurgel.pocketcasts.data.sync.RemoteQueueChange
import com.jomurgel.pocketcasts.data.sync.RemoteQueueEpisode
import com.jomurgel.pocketcasts.data.sync.SyncBackend
import com.jomurgel.pocketcasts.data.sync.SyncException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * One entry in the Up Next queue. Index 0 is the current episode. Entries can
 * be "skeletons" — episodes queued from another device that aren't in our
 * catalog cache; they carry enough to play.
 */
@Serializable
data class QueueItem(
    val episodeUuid: String,
    val podcastUuid: String,
    val title: String,
    val audioUrl: String,
)

@Serializable
data class QueueChange(
    val action: Int,
    val modifiedAtMs: Long,
    val item: QueueItem?,
    /** The full order, for a REPLACE. */
    val items: List<QueueItem>? = null,
)

private const val KEY_QUEUE = "up_next_queue"
private const val KEY_CHANGES = "up_next_changes"
private const val KEY_WATERMARK = "up_next_server_modified"

private val queueJson = Json { ignoreUnknownKeys = true }

/**
 * The Up Next queue, mirroring Pocket Casts' model: local edits append to a
 * change log; [sync] pushes the log with our watermark and adopts whatever
 * queue the server answers with. The server owns the order — we never diff.
 *
 * Persisted as JSON in sync_meta, next to the watermark it goes with; the
 * queue is small, so a table of its own would buy nothing.
 */
class UpNextQueue(
    private val syncMetaDao: SyncMetaDao,
    private val backend: SyncBackend,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private val mutex = Mutex()

    /** One sync at a time: each clears the changes it sent, so two at once could clear each other's. */
    private val syncing = Mutex()
    private var loaded = false

    /** Bumped by [reset], so a sync begun before it can tell its answer is stale. */
    private var generation = 0

    private val _queue = MutableStateFlow<List<QueueItem>>(emptyList())
    val queue: StateFlow<List<QueueItem>> = _queue.asStateFlow()

    private suspend fun ensureLoaded() {
        if (loaded) return
        _queue.value = readQueue()
        loaded = true
    }

    /**
     * Forget the queue, here and in storage. A sync still in flight was for
     * the account being cleared; its answer is dropped when it lands.
     */
    suspend fun reset() {
        mutex.withLock {
            generation++
            syncMetaDao.delete(listOf(KEY_QUEUE, KEY_CHANGES, KEY_WATERMARK))
            _queue.value = emptyList()
            loaded = false
        }
    }

    /** Current episode across devices = head of the queue. */
    suspend fun head(): QueueItem? {
        mutex.withLock { ensureLoaded() }
        return _queue.value.firstOrNull()
    }

    suspend fun playNow(item: QueueItem) = edit(QueueChange(QueueAction.PLAY_NOW, now(), item))

    suspend fun playNext(item: QueueItem) = edit(QueueChange(QueueAction.PLAY_NEXT, now(), item))

    suspend fun playLast(item: QueueItem) = edit(QueueChange(QueueAction.PLAY_LAST, now(), item))

    suspend fun remove(episodeUuid: String) {
        mutex.withLock {
            ensureLoaded()
            val item = _queue.value.firstOrNull { it.episodeUuid == episodeUuid } ?: return
            applyEdit(QueueChange(QueueAction.REMOVE, now(), item))
        }
    }

    /** Everything after the current episode goes, as one removal per episode. */
    suspend fun clearUpcoming() {
        mutex.withLock {
            ensureLoaded()
            val upcoming = _queue.value.drop(1)
            if (upcoming.isEmpty()) return
            _queue.value = _queue.value.take(1)
            writeQueue(_queue.value)
            writeChanges(readChanges() + upcoming.map { QueueChange(QueueAction.REMOVE, now(), it) })
        }
    }

    /** One place earlier, but never ahead of the episode playing. */
    suspend fun moveUp(episodeUuid: String) = swapWithNeighbour(episodeUuid, -1)

    /** One place later. */
    suspend fun moveDown(episodeUuid: String) = swapWithNeighbour(episodeUuid, +1)

    /**
     * Swaps an upcoming episode with the one beside it and records the whole
     * new order as one REPLACE. The episode playing (index 0) stays put.
     */
    private suspend fun swapWithNeighbour(episodeUuid: String, step: Int) {
        mutex.withLock {
            ensureLoaded()
            val queue = _queue.value
            val from = queue.indexOfFirst { it.episodeUuid == episodeUuid }
            val to = from + step
            if (from < 1 || to < 1 || to > queue.lastIndex) return
            val reordered = queue.toMutableList().apply { add(to, removeAt(from)) }
            _queue.value = reordered
            writeQueue(reordered)
            appendChange(QueueChange(QueueAction.REPLACE, now(), item = null, items = reordered))
        }
    }

    /**
     * Move an upcoming episode to just after the current one: a remove and a
     * play next, as Pocket Casts sends it, made in one step so nothing can
     * change the queue in between.
     */
    suspend fun moveToTop(episodeUuid: String) {
        mutex.withLock {
            ensureLoaded()
            val item = _queue.value.firstOrNull { it.episodeUuid == episodeUuid } ?: return
            applyEdit(QueueChange(QueueAction.REMOVE, now(), item))
            applyEdit(QueueChange(QueueAction.PLAY_NEXT, now(), item))
        }
    }

    private suspend fun edit(change: QueueChange) {
        mutex.withLock {
            ensureLoaded()
            applyEdit(change)
        }
    }

    private suspend fun applyEdit(change: QueueChange) {
        _queue.value = change.applyTo(_queue.value)
        writeQueue(_queue.value)
        appendChange(change)
    }

    /**
     * Push pending changes, adopt the server's queue. Only the changes that
     * were actually sent get cleared. Edits made mid-flight survive: they stay
     * in the log for the next sync and are laid over the server's answer, so
     * the queue on screen doesn't lose them in the meantime.
     */
    suspend fun sync(): Boolean = syncing.withLock { syncOnce() }

    private suspend fun syncOnce(): Boolean {
        val started: Int
        val (watermark, pending) = mutex.withLock {
            ensureLoaded()
            started = generation
            readWatermark() to readChanges()
        }
        val result = try {
            backend.syncUpNext(watermark, supersede(pending).map { it.toRemote() })
        } catch (_: SyncException) {
            return false
        }
        mutex.withLock {
            if (generation != started) return false
            val remaining = readChanges().drop(pending.size)
            result.episodes?.let { episodes ->
                val adopted = episodes.map {
                    QueueItem(
                        episodeUuid = it.uuid,
                        podcastUuid = it.podcastUuid,
                        title = it.title,
                        audioUrl = it.audioUrl,
                    )
                }
                _queue.value = remaining.fold(adopted) { queue, change -> change.applyTo(queue) }
                writeQueue(_queue.value)
            }
            writeWatermark(result.serverModified)
            writeChanges(remaining)
        }
        return true
    }

    // --- persistence ---

    private suspend fun readQueue(): List<QueueItem> =
        syncMetaDao.get(KEY_QUEUE)?.let {
            runCatching {
                queueJson.decodeFromString(ListSerializer(QueueItem.serializer()), it)
            }.getOrDefault(emptyList())
        } ?: emptyList()

    private suspend fun writeQueue(queue: List<QueueItem>) {
        syncMetaDao.put(
            SyncMetaEntity(KEY_QUEUE, queueJson.encodeToString(ListSerializer(QueueItem.serializer()), queue)),
        )
    }

    private suspend fun readChanges(): List<QueueChange> =
        syncMetaDao.get(KEY_CHANGES)?.let {
            runCatching {
                queueJson.decodeFromString(ListSerializer(QueueChange.serializer()), it)
            }.getOrDefault(emptyList())
        } ?: emptyList()

    private suspend fun writeChanges(changes: List<QueueChange>) {
        syncMetaDao.put(
            SyncMetaEntity(KEY_CHANGES, queueJson.encodeToString(ListSerializer(QueueChange.serializer()), changes)),
        )
    }

    private suspend fun appendChange(change: QueueChange) {
        writeChanges(readChanges() + change)
    }

    private suspend fun readWatermark(): Long =
        syncMetaDao.get(KEY_WATERMARK)?.toLongOrNull() ?: 0L

    private suspend fun writeWatermark(value: Long) {
        syncMetaDao.put(SyncMetaEntity(KEY_WATERMARK, value.toString()))
    }
}

/** What this change does to [queue], the same here as on the server. */
internal fun QueueChange.applyTo(queue: List<QueueItem>): List<QueueItem> {
    val target = item
    return when (action) {
        QueueAction.REPLACE -> items ?: queue
        QueueAction.PLAY_NOW -> if (target == null) queue else listOf(target) + queue.without(target)
        QueueAction.PLAY_NEXT -> {
            if (target == null) return queue
            val rest = queue.without(target)
            if (rest.isEmpty()) listOf(target) else listOf(rest.first()) + target + rest.drop(1)
        }
        QueueAction.PLAY_LAST -> if (target == null) queue else queue.without(target) + target
        QueueAction.REMOVE -> if (target == null) queue else queue.without(target)
        else -> queue
    }
}

private fun List<QueueItem>.without(item: QueueItem) = filterNot { it.episodeUuid == item.episodeUuid }

/**
 * A REPLACE carries the whole queue, so anything logged before the last one
 * is already in it. Only that REPLACE and what came after it are sent. The
 * log itself isn't trimmed here: sync clears exactly as many entries as it
 * read, and edits made mid-flight sit after them.
 */
internal fun supersede(changes: List<QueueChange>): List<QueueChange> {
    val last = changes.indexOfLast { it.action == QueueAction.REPLACE }
    return if (last <= 0) changes else changes.drop(last)
}

private fun QueueChange.toRemote() = RemoteQueueChange(
    action = action,
    modifiedAtMs = modifiedAtMs,
    episodeUuid = item?.episodeUuid,
    title = item?.title,
    audioUrl = item?.audioUrl,
    podcastUuid = item?.podcastUuid,
    episodes = items?.map { RemoteQueueEpisode(it.episodeUuid, it.title, it.audioUrl, it.podcastUuid) },
)

fun com.jomurgel.pocketcasts.data.db.EpisodeEntity.toQueueItem(): QueueItem = QueueItem(
    episodeUuid = uuid,
    podcastUuid = podcastUuid,
    title = title,
    audioUrl = audioUrl,
)
