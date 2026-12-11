package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.RefreshState
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.data.db.PodcastEntity
import com.jomurgel.pocketcasts.data.db.SyncMetaEntity
import com.jomurgel.pocketcasts.data.sync.RemoteEpisode
import com.jomurgel.pocketcasts.data.sync.RemoteEpisodeChange
import com.jomurgel.pocketcasts.data.sync.RemoteEpisodeChanges
import com.jomurgel.pocketcasts.data.sync.RemoteEpisodeState
import com.jomurgel.pocketcasts.data.sync.RemoteEpisodeUserState
import com.jomurgel.pocketcasts.data.sync.RemoteNewEpisodes
import com.jomurgel.pocketcasts.data.sync.RemotePodcast
import com.jomurgel.pocketcasts.data.sync.RemoteQueueChange
import com.jomurgel.pocketcasts.data.sync.RemoteQueueResult
import com.jomurgel.pocketcasts.data.sync.SyncBackend
import com.jomurgel.pocketcasts.data.sync.SyncException
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class FakeBackend(
    var subscriptions: List<RemotePodcast> = emptyList(),
    var episodes: Map<String, List<RemoteEpisode>> = emptyMap(),
    var inProgress: List<RemoteEpisodeState> = emptyList(),
    var subscriptionsError: SyncException? = null,
    var episodesErrors: Set<String> = emptySet(),
    var userStates: Map<String, List<RemoteEpisodeUserState>> = emptyMap(),
    var userStateErrors: Map<String, SyncException> = emptyMap(),
    var newEpisodes: Map<String, RemoteNewEpisodes> = emptyMap(),
    var newEpisodesError: SyncException? = null,
    var changes: List<RemoteEpisodeChange> = emptyList(),
    var changesWatermark: Long = 9_000_000,
    var changesError: SyncException? = null,
) : SyncBackend {

    val unsubscribed = mutableListOf<String>()
    var unsubscribeError: SyncException? = null

    override suspend fun unsubscribe(podcastUuid: String) {
        unsubscribeError?.let { throw it }
        unsubscribed += podcastUuid
    }

    val episodeRequests = mutableListOf<String>()
    val newEpisodeRequests = mutableListOf<Map<String, String>>()
    val changeRequests = mutableListOf<Long>()

    override suspend fun fetchNewEpisodes(newestKnown: Map<String, String>): Map<String, RemoteNewEpisodes> {
        newEpisodeRequests += newestKnown
        newEpisodesError?.let { throw it }
        return newEpisodes.filterKeys { it in newestKnown }
    }

    override suspend fun fetchEpisodeChanges(sinceMs: Long): RemoteEpisodeChanges {
        changeRequests += sinceMs
        changesError?.let { throw it }
        return RemoteEpisodeChanges(changesWatermark, changes)
    }

    override suspend fun fetchSubscriptions(): List<RemotePodcast> {
        subscriptionsError?.let { throw it }
        return subscriptions
    }

    override suspend fun fetchEpisodes(podcastUuid: String): List<RemoteEpisode> {
        episodeRequests += podcastUuid
        if (podcastUuid in episodesErrors) throw SyncException.Server(500)
        return episodes[podcastUuid].orEmpty()
    }

    override suspend fun fetchInProgress(): List<RemoteEpisodeState> = inProgress

    override suspend fun syncUpNext(serverModified: Long, changes: List<RemoteQueueChange>): RemoteQueueResult =
        RemoteQueueResult(serverModified, null)

    val userStateRequests = mutableListOf<String>()

    override suspend fun fetchEpisodeUserStates(podcastUuid: String): List<RemoteEpisodeUserState> {
        userStateRequests += podcastUuid
        userStateErrors[podcastUuid]?.let { throw it }
        return userStates[podcastUuid].orEmpty()
    }

    override suspend fun pushEpisodeFlags(changes: List<com.jomurgel.pocketcasts.data.sync.RemoteEpisodeFlagChange>) = Unit
}

private fun remoteEpisode(uuid: String, podcast: String, published: Long = 1000) =
    RemoteEpisode(uuid, podcast, "Episode $uuid", published, 1800, "https://cdn.test/$uuid.mp3")

class LibraryRepositoryTest {

    private val podcastDao = FakePodcastDao()
    private val episodeDao = FakeEpisodeDao().also { it.podcasts = podcastDao }
    private val syncMeta = FakeSyncMetaDao()

    init {
        podcastDao.episodes = episodeDao
    }

    private fun repo(backend: SyncBackend, now: Long = 5000L) =
        LibraryRepository(backend, podcastDao, episodeDao, syncMeta, now = { now })

    @Test
    fun `refresh populates podcasts and episodes`() = runTest {
        val backend = FakeBackend(
            subscriptions = listOf(RemotePodcast("p1", "Show One", "Author A")),
            episodes = mapOf("p1" to listOf(remoteEpisode("e1", "p1"), remoteEpisode("e2", "p1"))),
        )
        repo(backend).refresh()

        assertEquals(1, podcastDao.count())
        assertEquals("Show One", podcastDao.get("p1")?.title)
        assertEquals(2, podcastDao.get("p1")?.episodeCount)
        assertEquals(2, episodeDao.store.value.size)
    }

    @Test
    fun `a clean refresh records when it ran, and a failed one doesn't`() = runTest {
        val backend = FakeBackend(
            subscriptions = listOf(RemotePodcast("p1", "Show One", "")),
            episodes = mapOf("p1" to listOf(remoteEpisode("e1", "p1"))),
        )
        val repository = repo(backend, now = 7000L)
        repository.refresh()
        assertEquals(7000L, repository.refreshedAt.first())

        backend.subscriptionsError = SyncException.Network(java.io.IOException("offline"))
        repo(backend, now = 9000L).refresh()
        assertEquals(7000L, repository.refreshedAt.first())
    }

    @Test
    fun `refresh stores the subscription date`() = runTest {
        val backend = FakeBackend(
            subscriptions = listOf(
                RemotePodcast("p1", "Dated", "", dateAddedMs = 1_558_427_301_000),
                RemotePodcast("p2", "Undated", ""),
            ),
            episodes = mapOf("p1" to listOf(remoteEpisode("e1", "p1")), "p2" to listOf(remoteEpisode("e2", "p2"))),
        )
        repo(backend).refresh()

        assertEquals(1_558_427_301_000, podcastDao.get("p1")?.dateAdded)
        assertEquals(null, podcastDao.get("p2")?.dateAdded)
    }

    @Test
    fun `unsubscribed podcast is removed and its downloads deleted`() = runTest {
        val file = File.createTempFile("episode", ".mp3")
        podcastDao.upsertAll(listOf(PodcastEntity("gone", "Old Show", updatedAt = 0)))
        episodeDao.insertIgnore(
            listOf(
                EpisodeEntity(
                    uuid = "old-e1", podcastUuid = "gone", title = "Old", publishedAt = 1,
                    audioUrl = "https://x", filePath = file.absolutePath,
                ),
            ),
        )
        val backend = FakeBackend(
            subscriptions = listOf(RemotePodcast("p1", "Show One", "")),
            episodes = mapOf("p1" to listOf(remoteEpisode("e1", "p1"))),
        )

        repo(backend).refresh()

        assertEquals(listOf("p1"), podcastDao.allUuids())
        assertFalse(file.exists())
    }

    @Test
    fun `catalog refresh preserves local playback state`() = runTest {
        episodeDao.insertIgnore(
            listOf(
                EpisodeEntity(
                    uuid = "e1", podcastUuid = "p1", title = "Old title", publishedAt = 1,
                    audioUrl = "https://old", positionSec = 900,
                    playStatus = PlayStatus.IN_PROGRESS, positionUpdatedAt = 42,
                ),
            ),
        )
        val backend = FakeBackend(
            subscriptions = listOf(RemotePodcast("p1", "Show One", "")),
            episodes = mapOf("p1" to listOf(remoteEpisode("e1", "p1", published = 777))),
        )

        repo(backend).refresh()

        val episode = episodeDao.get("e1")!!
        assertEquals("Episode e1", episode.title)   // catalog updated
        assertEquals(777, episode.publishedAt)
        assertEquals(900, episode.positionSec)      // local state preserved
        assertEquals(PlayStatus.IN_PROGRESS, episode.playStatus)
    }

    @Test
    fun `server progress overlays except for pending local pushes`() = runTest {
        val backend = FakeBackend(
            subscriptions = listOf(RemotePodcast("p1", "Show One", "")),
            episodes = mapOf("p1" to listOf(remoteEpisode("e1", "p1"), remoteEpisode("e2", "p1"))),
            inProgress = listOf(
                RemoteEpisodeState("e1", "p1", 600, PlayStatus.IN_PROGRESS),
                RemoteEpisodeState("e2", "p1", 300, PlayStatus.IN_PROGRESS),
            ),
        )
        episodeDao.pendingUuids.add("e2")

        repo(backend).refresh()

        assertEquals(600, episodeDao.get("e1")?.positionSec)
        assertEquals(0, episodeDao.get("e2")?.positionSec) // pending local push wins
    }

    @Test
    fun `one failing podcast does not sink the refresh`() = runTest {
        val backend = FakeBackend(
            subscriptions = listOf(
                RemotePodcast("p1", "Show One", ""),
                RemotePodcast("p2", "Show Two", ""),
            ),
            episodes = mapOf("p1" to listOf(remoteEpisode("e1", "p1"))),
            episodesErrors = setOf("p2"),
        )
        val repository = repo(backend)

        repository.refresh()

        assertEquals("Show One", podcastDao.get("p1")?.title)
        val state = repository.refreshState.value
        assertIs<RefreshState.Failed>(state)
        assertTrue("1 show" in state.message)
    }

    @Test
    fun `refresh pulls every show's played and archived state`() = runTest {
        val backend = FakeBackend(
            subscriptions = listOf(RemotePodcast("p1", "Show One", ""), RemotePodcast("p2", "Show Two", "")),
            episodes = mapOf(
                "p1" to listOf(remoteEpisode("e1", "p1"), remoteEpisode("e2", "p1")),
                "p2" to listOf(remoteEpisode("e3", "p2")),
            ),
            userStates = mapOf(
                "p1" to listOf(
                    RemoteEpisodeUserState("e1", 1800, PlayStatus.COMPLETE, archived = false, starred = true),
                    RemoteEpisodeUserState("e2", 0, PlayStatus.UNPLAYED, archived = true, starred = false),
                ),
                "p2" to listOf(RemoteEpisodeUserState("e3", 300, PlayStatus.IN_PROGRESS, archived = false, starred = false)),
            ),
        )
        val repository = repo(backend)
        repository.refresh()

        assertEquals(listOf("p1", "p2"), backend.userStateRequests)
        assertEquals(PlayStatus.COMPLETE, episodeDao.get("e1")?.playStatus)
        assertTrue(episodeDao.get("e1")!!.starred)
        assertTrue(episodeDao.get("e2")!!.isArchived)
        assertEquals(300, episodeDao.get("e3")?.positionSec)
        assertEquals(RefreshState.Idle, repository.refreshState.value)
    }

    @Test
    fun `refresh state pull leaves unsent local changes alone`() = runTest {
        episodeDao.pendingUuids += "e1"
        episodeDao.pendingFlagUuids += "e2"
        val backend = FakeBackend(
            subscriptions = listOf(RemotePodcast("p1", "Show One", "")),
            episodes = mapOf("p1" to listOf(remoteEpisode("e1", "p1"), remoteEpisode("e2", "p1"))),
            userStates = mapOf(
                "p1" to listOf(
                    RemoteEpisodeUserState("e1", 1800, PlayStatus.COMPLETE, archived = false, starred = false),
                    RemoteEpisodeUserState("e2", 0, PlayStatus.UNPLAYED, archived = true, starred = false),
                ),
            ),
        )
        repo(backend).refresh()

        assertEquals(PlayStatus.UNPLAYED, episodeDao.get("e1")?.playStatus)
        assertFalse(episodeDao.get("e2")!!.isArchived)
    }

    @Test
    fun `a failed state pull counts as a failed show and the refresh carries on`() = runTest {
        val backend = FakeBackend(
            subscriptions = listOf(RemotePodcast("p1", "Show One", ""), RemotePodcast("p2", "Show Two", "")),
            episodes = mapOf("p1" to listOf(remoteEpisode("e1", "p1")), "p2" to listOf(remoteEpisode("e2", "p2"))),
            userStates = mapOf("p2" to listOf(RemoteEpisodeUserState("e2", 0, PlayStatus.COMPLETE, archived = false, starred = false))),
            userStateErrors = mapOf("p1" to SyncException.Server(500)),
        )
        val repository = repo(backend)
        repository.refresh()

        assertEquals(PlayStatus.COMPLETE, episodeDao.get("e2")?.playStatus)
        val state = repository.refreshState.value
        assertIs<RefreshState.Failed>(state)
        assertTrue("1 show" in state.message)
    }

    @Test
    fun `signing out during the state pull stops the refresh`() = runTest {
        val backend = FakeBackend(
            subscriptions = listOf(RemotePodcast("p1", "Show One", ""), RemotePodcast("p2", "Show Two", "")),
            episodes = mapOf("p1" to listOf(remoteEpisode("e1", "p1")), "p2" to listOf(remoteEpisode("e2", "p2"))),
            userStateErrors = mapOf("p1" to SyncException.SignedOut),
        )
        val repository = repo(backend)
        repository.refresh()

        assertEquals(listOf("p1"), backend.userStateRequests)
        assertEquals(null, podcastDao.get("p2"))
        assertIs<RefreshState.Failed>(repository.refreshState.value)
    }

    @Test
    fun `refresh prunes per-show settings for shows that are gone`() = runTest {
        val pruned = mutableListOf<Set<String>>()
        val backend = FakeBackend(
            subscriptions = listOf(RemotePodcast("p1", "Show One", "")),
            episodes = mapOf("p1" to listOf(remoteEpisode("e1", "p1"))),
        )
        LibraryRepository(backend, podcastDao, episodeDao, syncMeta, now = { 5000L }, pruneShowPrefs = { pruned += it }).refresh()

        assertEquals(listOf(setOf("p1")), pruned)
    }

    @Test
    fun `a failed subscription fetch prunes nothing`() = runTest {
        val pruned = mutableListOf<Set<String>>()
        val backend = FakeBackend(subscriptionsError = SyncException.Network(RuntimeException("offline")))
        LibraryRepository(backend, podcastDao, episodeDao, syncMeta, now = { 5000L }, pruneShowPrefs = { pruned += it }).refresh()

        assertEquals(emptyList(), pruned)
    }

    @Test
    fun `network failure keeps cached data and reports failure`() = runTest {
        podcastDao.upsertAll(listOf(PodcastEntity("p1", "Cached Show", updatedAt = 0)))
        val backend = FakeBackend(subscriptionsError = SyncException.Network(RuntimeException("offline")))
        val repository = repo(backend)

        repository.refresh()

        assertEquals("Cached Show", podcastDao.get("p1")?.title)
        assertIs<RefreshState.Failed>(repository.refreshState.value)
    }

    @Test
    fun `an empty subscription list removes podcasts and their downloads together`() = runTest {
        val file = File.createTempFile("episode", ".mp3")
        podcastDao.upsertAll(listOf(PodcastEntity("p1", "Show", "", 1, null, 1)))
        episodeDao.insertIgnore(
            listOf(EpisodeEntity("e1", "p1", "Episode", 1, 1800, "https://cdn.test/e1.mp3", filePath = file.absolutePath)),
        )

        repo(FakeBackend(subscriptions = emptyList())).refresh()

        assertFalse(file.exists())
        assertEquals(emptyList(), podcastDao.allUuids())
    }

    @Test
    fun `a cancelled refresh does not leave the state stuck on refreshing`() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val backend = object : SyncBackend by FakeBackend() {
            override suspend fun fetchSubscriptions(): List<RemotePodcast> {
                gate.await()
                return emptyList()
            }
        }
        val repository = repo(backend)

        val job = launch { repository.refresh() }
        testScheduler.runCurrent()
        assertEquals(RefreshState.Refreshing, repository.refreshState.value)
        job.cancel()
        job.join()

        assertEquals(RefreshState.Idle, repository.refreshState.value)
    }

    @Test
    fun `stopping a refresh in flight ends its writes`() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val subscribed = FakeBackend(
            subscriptions = listOf(
                RemotePodcast("p1", "Show One", "Author A"),
                RemotePodcast("p2", "Show Two", "Author B"),
            ),
        )
        val backend = object : SyncBackend by subscribed {
            override suspend fun fetchEpisodes(podcastUuid: String): List<RemoteEpisode> {
                if (podcastUuid == "p2") gate.await()
                return listOf(remoteEpisode("e-$podcastUuid", podcastUuid))
            }
        }
        val repository = repo(backend)
        val job = launch { repository.refresh() }
        testScheduler.runCurrent()
        assertEquals(listOf("p1"), podcastDao.allUuids())

        repository.stopRefresh()
        gate.complete(Unit)
        job.join()

        assertEquals(listOf("p1"), podcastDao.allUuids())
        assertEquals(RefreshState.Idle, repository.refreshState.value)
    }

    // --- incremental refresh ---

    private val now = 10_000_000_000L
    private val watermarkKey = "episode_changes_watermark"

    private fun twoShows(episodes: Map<String, List<RemoteEpisode>> = emptyMap()) = FakeBackend(
        subscriptions = listOf(RemotePodcast("p1", "One", ""), RemotePodcast("p2", "Two", "")),
        episodes = episodes,
    )

    private suspend fun seed(vararg episodes: EpisodeEntity) {
        podcastDao.upsertAll(episodes.map { it.podcastUuid }.distinct().map { PodcastEntity(it, it, updatedAt = 0) })
        episodeDao.insertIgnore(episodes.toList())
    }

    private fun stored(uuid: String, podcast: String, published: Long = 1000) =
        EpisodeEntity(uuid = uuid, podcastUuid = podcast, title = uuid, publishedAt = published, audioUrl = "https://x/$uuid")

    @Test
    fun `first refresh pulls every show and starts the watermark just before it began`() = runTest {
        val backend = twoShows(mapOf("p1" to listOf(remoteEpisode("e1", "p1")), "p2" to listOf(remoteEpisode("e2", "p2"))))
        repo(backend, now).refresh()

        assertEquals(listOf("p1", "p2"), backend.episodeRequests)
        assertEquals(listOf("p1", "p2"), backend.userStateRequests)
        assertTrue(backend.newEpisodeRequests.isEmpty())
        assertTrue(backend.changeRequests.isEmpty())
        assertEquals((now - 10 * 60 * 1000).toString(), syncMeta.get(watermarkKey))
    }

    @Test
    fun `a first refresh with a failed show leaves the watermark unset so the next one pulls everything again`() = runTest {
        val backend = twoShows().apply { userStateErrors = mapOf("p2" to SyncException.Server(500)) }
        repo(backend, now).refresh()
        assertEquals(null, syncMeta.get(watermarkKey))
    }

    @Test
    fun `later refreshes ask only for what's new and what changed`() = runTest {
        seed(stored("old1", "p1", published = 100), stored("old2", "p2", published = 100))
        syncMeta.put(SyncMetaEntity(watermarkKey, "7000000"))
        val backend = twoShows().apply {
            newEpisodes = mapOf("p1" to RemoteNewEpisodes(listOf(remoteEpisode("n1", "p1", published = 200)), complete = true))
            changes = listOf(RemoteEpisodeChange("old2", "p2", archived = true))
        }
        val repository = repo(backend, now)
        repository.refresh()

        assertEquals(listOf(mapOf("p1" to "old1", "p2" to "old2")), backend.newEpisodeRequests)
        assertTrue(backend.episodeRequests.isEmpty())
        assertTrue(backend.userStateRequests.isEmpty())
        assertEquals(listOf(7_000_000L), backend.changeRequests)

        assertEquals("p1", episodeDao.get("n1")?.podcastUuid)
        assertEquals(2, podcastDao.get("p1")?.episodeCount)
        assertEquals(200, podcastDao.get("p1")?.latestEpisodeAt)
        assertTrue(episodeDao.get("old2")!!.isArchived)
        assertEquals("9000000", syncMeta.get(watermarkKey))
        assertIs<RefreshState.Idle>(repository.refreshState.value)
    }

    @Test
    fun `a change only touches the fields it carries`() = runTest {
        seed(stored("e1", "p1").copy(starred = true, positionSec = 300, playStatus = PlayStatus.IN_PROGRESS))
        syncMeta.put(SyncMetaEntity(watermarkKey, "1"))
        val backend = FakeBackend(
            subscriptions = listOf(RemotePodcast("p1", "One", "")),
            changes = listOf(RemoteEpisodeChange("e1", "p1", archived = true)),
        )
        repo(backend, now).refresh()

        val e1 = episodeDao.get("e1")!!
        assertTrue(e1.isArchived)
        assertTrue(e1.starred)
        assertEquals(300, e1.positionSec)
        assertEquals(PlayStatus.IN_PROGRESS, e1.playStatus)
    }

    @Test
    fun `a pending local change wins over a server change`() = runTest {
        seed(stored("e1", "p1").copy(positionSec = 900, playStatus = PlayStatus.IN_PROGRESS))
        episodeDao.pendingUuids += "e1"
        episodeDao.pendingFlagUuids += "e1"
        syncMeta.put(SyncMetaEntity(watermarkKey, "1"))
        val backend = FakeBackend(
            subscriptions = listOf(RemotePodcast("p1", "One", "")),
            changes = listOf(RemoteEpisodeChange("e1", "p1", positionSec = 0, playStatus = PlayStatus.UNPLAYED, archived = true)),
        )
        repo(backend, now).refresh()

        val e1 = episodeDao.get("e1")!!
        assertEquals(900, e1.positionSec)
        assertFalse(e1.isArchived)
    }

    @Test
    fun `a newly subscribed show gets its whole catalog and state`() = runTest {
        seed(stored("old1", "p1"))
        syncMeta.put(SyncMetaEntity(watermarkKey, "1"))
        val backend = twoShows(mapOf("p2" to listOf(remoteEpisode("e2", "p2"))))
        repo(backend, now).refresh()

        assertEquals(listOf(mapOf("p1" to "old1")), backend.newEpisodeRequests)
        assertEquals(listOf("p2"), backend.episodeRequests)
        assertEquals(listOf("p2"), backend.userStateRequests)
        assertEquals(1, podcastDao.get("p2")?.episodeCount)
    }

    @Test
    fun `a show that may have more new episodes than the server sent gets its whole catalog`() = runTest {
        seed(stored("old1", "p1"), stored("old2", "p2"))
        syncMeta.put(SyncMetaEntity(watermarkKey, "1"))
        val backend = twoShows(mapOf("p1" to (1..12).map { remoteEpisode("n$it", "p1", published = 2000L + it) })).apply {
            newEpisodes = mapOf("p1" to RemoteNewEpisodes((1..10).map { remoteEpisode("n$it", "p1") }, complete = false))
        }
        repo(backend, now).refresh()

        assertEquals(listOf("p1"), backend.episodeRequests)
        assertEquals(12, episodeDao.store.value.values.count { it.uuid.startsWith("n") })
    }

    @Test
    fun `if the new-episode call fails, every show falls back to its catalog without reporting a failure`() = runTest {
        seed(stored("old1", "p1"), stored("old2", "p2"))
        syncMeta.put(SyncMetaEntity(watermarkKey, "1"))
        val backend = twoShows(mapOf("p1" to listOf(remoteEpisode("n1", "p1")))).apply {
            newEpisodesError = SyncException.Network(java.io.IOException("down"))
        }
        val repository = repo(backend, now)
        repository.refresh()

        assertEquals(listOf("p1", "p2"), backend.episodeRequests)
        assertTrue(backend.userStateRequests.isEmpty())
        assertEquals("n1", episodeDao.get("n1")?.uuid)
        assertIs<RefreshState.Idle>(repository.refreshState.value)
    }

    @Test
    fun `on mobile data, a failed new-episode call keeps the saved catalogs instead of fetching them all`() = runTest {
        seed(stored("old1", "p1"), stored("old2", "p2"))
        syncMeta.put(SyncMetaEntity(watermarkKey, "1"))
        val backend = twoShows(mapOf("p1" to listOf(remoteEpisode("n1", "p1")))).apply {
            newEpisodesError = SyncException.Network(java.io.IOException("down"))
        }
        val repository = LibraryRepository(
            backend, podcastDao, episodeDao, syncMeta, now = { now }, unmetered = { false },
        )
        repository.refresh()

        assertEquals(emptyList(), backend.episodeRequests)
        assertEquals("old1", episodeDao.get("old1")?.uuid)
        assertIs<RefreshState.Failed>(repository.refreshState.value)
    }

    @Test
    fun `a failed change pull keeps the old watermark and says so`() = runTest {
        seed(stored("old1", "p1"))
        syncMeta.put(SyncMetaEntity(watermarkKey, "4242"))
        val backend = FakeBackend(subscriptions = listOf(RemotePodcast("p1", "One", ""))).apply {
            changesError = SyncException.Server(503)
        }
        val repository = repo(backend, now)
        repository.refresh()

        assertEquals("4242", syncMeta.get(watermarkKey))
        assertIs<RefreshState.Failed>(repository.refreshState.value)
    }

    @Test
    fun `signed out during the change pull ends the refresh`() = runTest {
        seed(stored("old1", "p1"))
        syncMeta.put(SyncMetaEntity(watermarkKey, "4242"))
        val backend = FakeBackend(subscriptions = listOf(RemotePodcast("p1", "One", ""))).apply {
            changesError = SyncException.SignedOut
        }
        val repository = repo(backend, now)
        repository.refresh()

        val state = repository.refreshState.value
        assertIs<RefreshState.Failed>(state)
        assertEquals("Session expired. Sign in again.", state.message)
    }

    @Test
    fun `subscription details still update for a show with nothing new`() = runTest {
        seed(stored("old1", "p1"))
        syncMeta.put(SyncMetaEntity(watermarkKey, "1"))
        val backend = FakeBackend(subscriptions = listOf(RemotePodcast("p1", "Renamed", "New Author", dateAddedMs = 77)))
        repo(backend, now).refresh()

        val p1 = podcastDao.get("p1")!!
        assertEquals("Renamed", p1.title)
        assertEquals("New Author", p1.author)
        assertEquals(77, p1.dateAdded)
    }

    @Test
    fun `unsubscribing removes the show and its downloads once the server agrees`() = runTest {
        val download = java.io.File.createTempFile("episode", ".mp3")
        podcastDao.upsertAll(listOf(PodcastEntity("p1", "Show One", updatedAt = 1), PodcastEntity("p2", "Show Two", updatedAt = 1)))
        episodeDao.insertIgnore(
            listOf(
                EpisodeEntity("e1", "p1", "One", 1, audioUrl = "u", filePath = download.path),
                EpisodeEntity("e2", "p2", "Two", 1, audioUrl = "u"),
            ),
        )
        val pruned = mutableListOf<Set<String>>()
        val removed = mutableListOf<String>()
        val backend = FakeBackend()
        val repository = LibraryRepository(
            backend, podcastDao, episodeDao, syncMeta,
            pruneShowPrefs = { pruned += it },
            onShowRemoved = { removed += it },
        )

        assertTrue(repository.unsubscribe("p1"))

        assertEquals(listOf("p1"), backend.unsubscribed)
        assertEquals(listOf("p2"), podcastDao.allUuids())
        assertEquals(listOf("e2"), episodeDao.store.value.keys.toList())
        assertFalse(download.exists())
        assertEquals(listOf(setOf("p2")), pruned)
        assertEquals(listOf("p1"), removed)
    }

    @Test
    fun `a failed unsubscribe leaves everything on the phone`() = runTest {
        val download = java.io.File.createTempFile("episode", ".mp3")
        podcastDao.upsertAll(listOf(PodcastEntity("p1", "Show One", updatedAt = 1)))
        episodeDao.insertIgnore(listOf(EpisodeEntity("e1", "p1", "One", 1, audioUrl = "u", filePath = download.path)))
        val backend = FakeBackend().apply { unsubscribeError = SyncException.Network(java.io.IOException("offline")) }
        var pruned = false
        val repository = LibraryRepository(backend, podcastDao, episodeDao, syncMeta, pruneShowPrefs = { pruned = true })

        assertFalse(repository.unsubscribe("p1"))

        assertEquals(listOf("p1"), podcastDao.allUuids())
        assertEquals(listOf("e1"), episodeDao.store.value.keys.toList())
        assertTrue(download.exists())
        assertFalse(pruned)
        download.delete()
    }
}
