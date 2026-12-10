package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.QueueItem
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.jomurgel.pocketcasts.data.db.SyncMetaDao
import com.jomurgel.pocketcasts.data.db.SyncMetaEntity
import com.jomurgel.pocketcasts.data.sync.QueueAction
import com.jomurgel.pocketcasts.data.sync.RemoteEpisode
import com.jomurgel.pocketcasts.data.sync.RemoteEpisodeState
import com.jomurgel.pocketcasts.data.sync.RemotePodcast
import com.jomurgel.pocketcasts.data.sync.RemoteQueueChange
import com.jomurgel.pocketcasts.data.sync.RemoteQueueEpisode
import com.jomurgel.pocketcasts.data.sync.RemoteQueueResult
import com.jomurgel.pocketcasts.data.sync.SyncBackend
import com.jomurgel.pocketcasts.data.sync.SyncException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FakeSyncMetaDao : SyncMetaDao {
    val store = MutableStateFlow<Map<String, String>>(emptyMap())

    override suspend fun get(key: String): String? = store.value[key]

    override fun observe(key: String): Flow<String?> = store.map { it[key] }

    override suspend fun put(entity: SyncMetaEntity) {
        store.value = store.value + (entity.key to entity.value)
    }

    override suspend fun delete(keys: List<String>) {
        store.value = store.value - keys.toSet()
    }
}

private class FakeQueueBackend : SyncBackend {
    override suspend fun unsubscribe(podcastUuid: String) = Unit

    var lastWatermark: Long? = null
    var lastChanges: List<RemoteQueueChange> = emptyList()
    var response: RemoteQueueResult = RemoteQueueResult(0, null)
    var throwOnSync = false
    var syncCalls = 0

    /** When set, a sync waits here for the "server" to answer. */
    var answer: CompletableDeferred<Unit>? = null

    override suspend fun fetchSubscriptions(): List<RemotePodcast> = emptyList()
    override suspend fun fetchEpisodes(podcastUuid: String): List<RemoteEpisode> = emptyList()
    override suspend fun fetchInProgress(): List<RemoteEpisodeState> = emptyList()

    override suspend fun syncUpNext(serverModified: Long, changes: List<RemoteQueueChange>): RemoteQueueResult {
        syncCalls++
        answer?.await()
        if (throwOnSync) throw SyncException.Network(RuntimeException("offline"))
        lastWatermark = serverModified
        lastChanges = changes
        return response
    }

    override suspend fun fetchEpisodeUserStates(podcastUuid: String): List<com.jomurgel.pocketcasts.data.sync.RemoteEpisodeUserState> = emptyList()

    override suspend fun pushEpisodeFlags(changes: List<com.jomurgel.pocketcasts.data.sync.RemoteEpisodeFlagChange>) = Unit

    override suspend fun fetchNewEpisodes(newestKnown: Map<String, String>) =
        emptyMap<String, com.jomurgel.pocketcasts.data.sync.RemoteNewEpisodes>()

    override suspend fun fetchEpisodeChanges(sinceMs: Long) =
        com.jomurgel.pocketcasts.data.sync.RemoteEpisodeChanges(sinceMs, emptyList())
}

private fun item(uuid: String) = QueueItem(uuid, "p-$uuid", "Episode $uuid", "https://cdn.test/$uuid.mp3")

private fun remoteEp(uuid: String) = RemoteQueueEpisode(uuid, "Episode $uuid", "https://cdn.test/$uuid.mp3", "p-$uuid")

class UpNextQueueTest {

    private val dao = FakeSyncMetaDao()
    private val backend = FakeQueueBackend()
    private var time = 1000L
    private val queue = UpNextQueue(dao, backend, now = { time })

    private fun uuids() = queue.queue.value.map { it.episodeUuid }

    @Test
    fun `playNow puts the episode at the head`() = runTest {
        queue.playLast(item("a"))
        queue.playNow(item("b"))
        assertEquals(listOf("b", "a"), uuids())
    }

    @Test
    fun `playNext slots behind the current episode`() = runTest {
        queue.playNow(item("a"))
        queue.playLast(item("b"))
        queue.playNext(item("c"))
        assertEquals(listOf("a", "c", "b"), uuids())
    }

    @Test
    fun `playNext on an empty queue becomes the head`() = runTest {
        queue.playNext(item("a"))
        assertEquals(listOf("a"), uuids())
    }

    @Test
    fun `remove drops the episode and records the action`() = runTest {
        queue.playNow(item("a"))
        queue.playLast(item("b"))
        queue.remove("b")
        assertEquals(listOf("a"), uuids())

        queue.sync()
        assertEquals(
            listOf(QueueAction.PLAY_NOW, QueueAction.PLAY_LAST, QueueAction.REMOVE),
            backend.lastChanges.map { it.action },
        )
    }

    @Test
    fun `clearUpcoming keeps the current episode and removes the rest, one change each`() = runTest {
        queue.playNow(item("a"))
        queue.playLast(item("b"))
        queue.playLast(item("c"))
        queue.clearUpcoming()
        assertEquals(listOf("a"), uuids())

        queue.sync()
        val removals = backend.lastChanges.filter { it.action == QueueAction.REMOVE }
        assertEquals(listOf("b", "c"), removals.map { it.episodeUuid })
    }

    @Test
    fun `clearUpcoming with nothing after the current episode changes nothing`() = runTest {
        queue.playNow(item("a"))
        queue.sync()
        queue.clearUpcoming()
        assertEquals(listOf("a"), uuids())

        backend.lastChanges = emptyList()
        queue.sync()
        assertEquals(emptyList(), backend.lastChanges)
    }

    @Test
    fun `moveToTop reorders an upcoming episode behind the head`() = runTest {
        queue.playNow(item("a"))
        queue.playLast(item("b"))
        queue.playLast(item("c"))
        queue.moveToTop("c")
        assertEquals(listOf("a", "c", "b"), uuids())
    }

    @Test
    fun `sync sends watermark and drains only pushed changes`() = runTest {
        queue.playNow(item("a"))
        backend.response = RemoteQueueResult(555, listOf(remoteEp("a")))

        assertTrue(queue.sync())

        assertEquals(0L, backend.lastWatermark)
        assertEquals(1, backend.lastChanges.size)
        assertEquals("555", dao.store.value["up_next_server_modified"])
        // change log is now empty
        queue.sync()
        assertEquals(0, backend.lastChanges.size)
    }

    @Test
    fun `authoritative response replaces local order`() = runTest {
        queue.playNow(item("a"))
        backend.response = RemoteQueueResult(700, listOf(remoteEp("x"), remoteEp("y")))
        queue.sync()
        assertEquals(listOf("x", "y"), uuids())
    }

    @Test
    fun `null episodes response keeps the local queue`() = runTest {
        queue.playNow(item("a"))
        backend.response = RemoteQueueResult(700, null)
        queue.sync()
        assertEquals(listOf("a"), uuids())
    }

    @Test
    fun `failed sync keeps the change log for retry`() = runTest {
        queue.playNow(item("a"))
        backend.throwOnSync = true
        assertEquals(false, queue.sync())

        backend.throwOnSync = false
        backend.response = RemoteQueueResult(1, listOf(remoteEp("a")))
        queue.sync()
        assertEquals(1, backend.lastChanges.size)
    }

    @Test
    fun `queue state survives reload from storage`() = runTest {
        queue.playNow(item("a"))
        queue.playLast(item("b"))

        val reloaded = UpNextQueue(dao, backend, now = { time })
        assertEquals(listOf("a", "b"), reloaded.head()?.let { listOf(it.episodeUuid) + reloaded.queue.value.drop(1).map { q -> q.episodeUuid } })
    }

    @Test
    fun `reset empties storage and ignores a sync that was already in flight`() = runTest {
        queue.playNow(item("a"))
        backend.answer = CompletableDeferred()
        backend.response = RemoteQueueResult(5, listOf(remoteEp("z")))
        val syncing = launch { queue.sync() }
        runCurrent()

        queue.reset()
        backend.answer!!.complete(Unit)
        syncing.join()

        assertEquals(emptyList(), uuids())
        assertEquals(emptyMap(), dao.store.value)
    }

    @Test
    fun `two syncs at once run one after the other, so an edit made between them still goes out`() = runTest {
        queue.playLast(item("a"))
        queue.playLast(item("b"))
        backend.answer = CompletableDeferred()
        backend.response = RemoteQueueResult(5, listOf(remoteEp("a"), remoteEp("b")))

        val first = launch { queue.sync() }
        runCurrent()
        val second = launch { queue.sync() }
        runCurrent()
        queue.playLast(item("c"))
        backend.answer!!.complete(Unit)
        first.join()
        second.join()

        assertEquals(2, backend.syncCalls)
        assertEquals(listOf("c"), backend.lastChanges.map { it.episodeUuid })
        assertEquals(emptyList(), dao.store.value["up_next_changes"]?.let { decodeChanges(it) }.orEmpty())
    }

    @Test
    fun `an edit made while a sync is out stays in the queue when the answer lands`() = runTest {
        queue.playLast(item("a"))
        backend.answer = CompletableDeferred()
        backend.response = RemoteQueueResult(5, listOf(remoteEp("a")))

        val syncing = launch { queue.sync() }
        runCurrent()
        queue.playLast(item("b"))
        queue.playNext(item("c"))
        backend.answer!!.complete(Unit)
        syncing.join()

        assertEquals(listOf("a", "c", "b"), uuids())
    }

    @Test
    fun `moving to the top an episode that's no longer queued changes nothing`() = runTest {
        listOf("a", "b").forEach { queue.playLast(item(it)) }
        queue.sync()

        queue.moveToTop("gone")

        assertEquals(listOf("a", "b"), uuids())
        queue.sync()
        assertEquals(emptyList(), backend.lastChanges)
    }

    @Test
    fun `moving up and down reorders upcoming episodes and records the full order`() = runTest {
        listOf("a", "b", "c", "d").forEach { queue.playLast(item(it)) }

        queue.moveUp("c")
        assertEquals(listOf("a", "c", "b", "d"), uuids())
        queue.moveDown("c")
        assertEquals(listOf("a", "b", "c", "d"), uuids())

        queue.sync()
        val replace = backend.lastChanges.single()
        assertEquals(QueueAction.REPLACE, replace.action)
        assertEquals(listOf("a", "b", "c", "d"), replace.episodes?.map { it.uuid })
    }

    @Test
    fun `the episode playing can't be moved, or passed`() = runTest {
        listOf("a", "b", "c").forEach { queue.playLast(item(it)) }
        queue.sync()

        queue.moveUp("b")
        queue.moveDown("a")
        queue.moveDown("c")

        assertEquals(listOf("a", "b", "c"), uuids())
        queue.sync()
        assertEquals(emptyList(), backend.lastChanges)
    }

    @Test
    fun `only the latest full order is sent, with whatever came after it`() = runTest {
        listOf("a", "b", "c").forEach { queue.playLast(item(it)) }
        backend.throwOnSync = true
        queue.sync()

        queue.moveDown("b")
        queue.moveUp("b")
        queue.moveDown("b")
        queue.playLast(item("d"))
        backend.throwOnSync = false
        queue.sync()

        val sent = backend.lastChanges
        assertEquals(listOf(QueueAction.REPLACE, QueueAction.PLAY_LAST), sent.map { it.action })
        assertEquals(listOf("a", "c", "b"), sent[0].episodes?.map { it.uuid })
    }

    @Test
    fun `moving to the top still goes as a remove and a play next`() = runTest {
        listOf("a", "b", "c").forEach { queue.playLast(item(it)) }
        queue.sync()

        queue.moveToTop("c")
        queue.sync()

        assertEquals(listOf("a", "c", "b"), uuids())
        assertEquals(listOf(QueueAction.REMOVE, QueueAction.PLAY_NEXT), backend.lastChanges.map { it.action })
    }
}

private fun decodeChanges(json: String): List<Any> =
    kotlinx.serialization.json.Json.parseToJsonElement(json).let { it as kotlinx.serialization.json.JsonArray }.toList()
