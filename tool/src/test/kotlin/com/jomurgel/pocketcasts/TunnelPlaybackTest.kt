package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.Connection
import com.jomurgel.pocketcasts.data.NetworkPolicy
import com.jomurgel.pocketcasts.data.ProgressRepository
import com.jomurgel.pocketcasts.data.StreamOnMetered
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.isDownloaded
import com.jomurgel.pocketcasts.data.sync.RemoteEpisode
import com.jomurgel.pocketcasts.data.sync.RemoteEpisodeState
import com.jomurgel.pocketcasts.data.sync.RemotePodcast
import com.jomurgel.pocketcasts.data.sync.RemoteQueueChange
import com.jomurgel.pocketcasts.data.sync.RemoteQueueResult
import com.jomurgel.pocketcasts.data.sync.SyncBackend
import com.jomurgel.pocketcasts.playback.NOT_DOWNLOADED_SOURCE
import com.jomurgel.pocketcasts.playback.PlayNowResult
import com.jomurgel.pocketcasts.playback.PlaybackController
import com.jomurgel.pocketcasts.playback.PlayerHandle
import com.jomurgel.pocketcasts.playback.TUNNEL_PLAY_AFTER_DOWNLOAD
import com.jomurgel.pocketcasts.playback.tunnelWontStream
import com.jomurgel.pocketcasts.ui.StreamGate
import com.thelightphone.sdk.audio.LightAudioError
import com.thelightphone.sdk.audio.LightAudioItem
import com.thelightphone.sdk.audio.LightAudioSource
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** Tunnelcasts: episodes of a show set to download through the tunnel never stream directly. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TunnelPlaybackTest {

    private class Player : PlayerHandle {
        override val positionMs = MutableStateFlow(0L)
        override val durationMs = MutableStateFlow(0L)
        override val isPlaying = MutableStateFlow(false)
        override val currentMediaItemIndex = MutableStateFlow(-1)
        override val error = MutableStateFlow<LightAudioError?>(null)
        override var speed: Float = 1.0f
        var queue: List<LightAudioItem> = emptyList()
        var created = false

        override suspend fun awaitReady() = true
        override fun setMediaQueue(items: List<LightAudioItem>, startIndex: Int) {
            queue = items
            currentMediaItemIndex.value = startIndex
        }
        override fun play() = Unit
        override fun pause() = Unit
        override fun stop() = Unit
        override fun seekTo(ms: Long) = Unit
        override fun skipBack() = Unit
        override fun skipForward() = Unit
        override fun release() = Unit
    }

    private class Backend : SyncBackend {
        override suspend fun fetchSubscriptions(): List<RemotePodcast> = emptyList()
        override suspend fun fetchEpisodes(podcastUuid: String): List<RemoteEpisode> = emptyList()
        override suspend fun fetchInProgress(): List<RemoteEpisodeState> = emptyList()
        override suspend fun syncUpNext(serverModified: Long, changes: List<RemoteQueueChange>) =
            RemoteQueueResult(serverModified + 1, null)
        override suspend fun fetchEpisodeUserStates(podcastUuid: String) =
            emptyList<com.jomurgel.pocketcasts.data.sync.RemoteEpisodeUserState>()
        override suspend fun pushEpisodeFlags(changes: List<com.jomurgel.pocketcasts.data.sync.RemoteEpisodeFlagChange>) = Unit
        override suspend fun fetchNewEpisodes(newestKnown: Map<String, String>) =
            emptyMap<String, com.jomurgel.pocketcasts.data.sync.RemoteNewEpisodes>()
        override suspend fun unsubscribe(podcastUuid: String) = Unit
        override suspend fun fetchEpisodeChanges(sinceMs: Long) =
            com.jomurgel.pocketcasts.data.sync.RemoteEpisodeChanges(sinceMs, emptyList())
    }

    private val episodeDao = FakeEpisodeDao()
    private val queue = UpNextQueue(FakeSyncMetaDao(), Backend(), now = { 42L })
    private val progress = ProgressRepository(
        episodeDao = episodeDao,
        pendingProgressDao = FakePendingProgressDao(),
        syncApi = null,
        schedulePush = {},
        now = { 99L },
    )

    private fun episode(uuid: String, podcastUuid: String, filePath: String? = null) = EpisodeEntity(
        uuid = uuid, podcastUuid = podcastUuid, title = "Episode $uuid",
        publishedAt = 1, durationSec = 1800, audioUrl = "https://cdn.test/$uuid.mp3", filePath = filePath,
    )

    private fun kotlinx.coroutines.test.TestScope.controller(tunnelShows: Set<String>) = PlaybackController(
        this, progress, queue,
        episodeLookup = { episodeDao.get(it) },
        noDirectStream = { it in tunnelShows },
    )

    private fun LightAudioItem.isStream() = source is LightAudioSource.UrlSource

    @Test
    fun `play now refuses a tunnel show's episode that isn't downloaded`() = runTest {
        val player = Player()
        val controller = controller(setOf("tunnel-show"))
        val result = controller.playNow(episode("e1", "tunnel-show"), "Show") { player.also { it.created = true } }
        runCurrent()
        assertEquals(PlayNowResult.Failed(TUNNEL_PLAY_AFTER_DOWNLOAD), result)
        assertFalse(player.created, "no player is started for it")
        assertTrue(player.queue.isEmpty())
        assertTrue(queue.queue.value.isEmpty(), "Up Next is left alone")
        controller.shutdownForTest()
    }

    @Test
    fun `a downloaded tunnel episode plays from its file`() = runTest {
        val player = Player()
        val controller = controller(setOf("tunnel-show"))
        val downloaded = episode("e1", "tunnel-show", filePath = "/data/episodes/e1.mp3")
        episodeDao.insertIgnore(listOf(downloaded))
        assertEquals(PlayNowResult.Started, controller.playNow(downloaded, "Show") { player })
        runCurrent()
        assertEquals(LightAudioSource.FileSource(File("/data/episodes/e1.mp3")), player.queue.single().source)
        controller.shutdownForTest()
    }

    @Test
    fun `other shows still stream as before`() = runTest {
        val player = Player()
        val controller = controller(setOf("tunnel-show"))
        val other = episode("e1", "other-show")
        episodeDao.insertIgnore(listOf(other))
        assertEquals(PlayNowResult.Started, controller.playNow(other, "Show") { player })
        runCurrent()
        assertEquals(LightAudioSource.UrlSource("https://cdn.test/e1.mp3"), player.queue.single().source)
        controller.shutdownForTest()
    }

    @Test
    fun `a queued tunnel episode that isn't downloaded is never given its web address`() = runTest {
        val player = Player()
        val controller = controller(setOf("tunnel-show"))
        val first = episode("e1", "other-show")
        val queuedTunnel = episode("e2", "tunnel-show")
        episodeDao.insertIgnore(listOf(first, queuedTunnel))
        queue.playLast(queuedTunnel.let { com.jomurgel.pocketcasts.data.QueueItem(it.uuid, it.podcastUuid, it.title, it.audioUrl) })
        controller.playNow(first, "Show") { player }
        runCurrent()

        assertEquals(2, player.queue.size)
        assertTrue(player.queue[0].isStream(), "the other show's episode streams")
        assertEquals(NOT_DOWNLOADED_SOURCE, player.queue[1].source)
        assertFalse(player.queue.any { it.source == LightAudioSource.UrlSource("https://cdn.test/e2.mp3") })
        controller.shutdownForTest()
    }

    @Test
    fun `the queued tunnel episode switches to its file once downloaded`() = runTest {
        val player = Player()
        val controller = controller(setOf("tunnel-show"))
        val tunnelEpisode = episode("e1", "tunnel-show")
        episodeDao.insertIgnore(listOf(tunnelEpisode))
        queue.playLast(com.jomurgel.pocketcasts.data.QueueItem("e1", "tunnel-show", "Episode e1", "https://cdn.test/e1.mp3"))
        assertTrue(controller.attach { player })
        controller.playFromQueue()
        runCurrent()
        assertEquals(NOT_DOWNLOADED_SOURCE, player.queue.single().source)
        assertFalse(controller.nowPlaying.value!!.fromDownload)

        episodeDao.updateDownloadState("e1", 3, 100, "/data/episodes/e1.mp3")
        controller.refreshQueueInPlayer()
        runCurrent()
        assertEquals(LightAudioSource.FileSource(File("/data/episodes/e1.mp3")), player.queue.single().source)
        assertTrue(controller.nowPlaying.value!!.fromDownload)
        controller.shutdownForTest()
    }

    @Test
    fun `if the setting can't be read, it doesn't stream`() = runTest {
        val player = Player()
        val controller = PlaybackController(
            this, progress, queue,
            episodeLookup = { episodeDao.get(it) },
            noDirectStream = { error("setting unreadable") },
        )
        val result = controller.playNow(episode("e1", "any-show"), "Show") { player }
        assertIs<PlayNowResult.Failed>(result)
        controller.shutdownForTest()
    }

    @Test
    fun `the stand-in file can't exist`() {
        val file = NOT_DOWNLOADED_SOURCE.file
        assertFalse(file.exists())
        assertFalse(file.parentFile!!.isDirectory, "its folder is a device, so nothing can create it")
    }
    @Test
    fun `only a tunnel show's episode that isn't downloaded counts as won't stream`() = runTest {
        val controller = controller(setOf("tunnel-show"))
        assertTrue(controller.tunnelWontStream(episode("e1", "tunnel-show")))
        val downloaded = episode("e2", "tunnel-show", filePath = "/data/episodes/e2.mp3").copy(downloadState = DownloadState.DONE)
        assertFalse(controller.tunnelWontStream(downloaded))
        assertFalse(controller.tunnelWontStream(episode("e3", "other-show")))
        assertFalse(controller.tunnelWontStream(null))
        controller.shutdownForTest()
    }

    @Test
    fun `if the setting can't be read, the episode counts as won't stream`() = runTest {
        val controller = PlaybackController(
            this, progress, queue,
            episodeLookup = { episodeDao.get(it) },
            noDirectStream = { error("setting unreadable") },
        )
        assertTrue(controller.tunnelWontStream(episode("e1", "any-show")))
        controller.shutdownForTest()
    }

    @Test
    fun `on mobile data with ask, a tunnel episode skips the stream prompt and other shows still get it`() = runTest {
        val controller = controller(setOf("tunnel-show"))
        val gate = StreamGate(
            network = NetworkPolicy { Connection.METERED },
            setting = { StreamOnMetered.ASK },
            streamAlways = {},
            scope = backgroundScope,
        )
        val started = mutableListOf<String>()
        for (e in listOf(episode("e1", "tunnel-show"), episode("e2", "other-show"))) {
            // The same check the play buttons make.
            gate.guard(e.isDownloaded || controller.tunnelWontStream(e)) { started += e.uuid }
            if (e.uuid == "e1") {
                assertEquals(listOf("e1"), started, "no prompt: it goes straight to saying it plays only after it's downloaded")
                assertFalse(gate.asking.value)
            }
        }
        assertEquals(listOf("e1"), started)
        assertTrue(gate.asking.value, "a show that streams still asks first")
        gate.cancel()
        controller.shutdownForTest()
    }
}
