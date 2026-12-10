package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.ProgressRepository
import com.jomurgel.pocketcasts.data.QueueItem
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.data.sync.RemoteEpisode
import com.jomurgel.pocketcasts.data.sync.RemoteEpisodeState
import com.jomurgel.pocketcasts.data.sync.RemotePodcast
import com.jomurgel.pocketcasts.data.sync.RemoteQueueChange
import com.jomurgel.pocketcasts.data.sync.RemoteQueueEpisode
import com.jomurgel.pocketcasts.data.sync.RemoteQueueResult
import com.jomurgel.pocketcasts.data.sync.SyncBackend
import com.jomurgel.pocketcasts.playback.PROGRESS_PUSH_INTERVAL_MS
import com.jomurgel.pocketcasts.playback.PROGRESS_SAMPLE_INTERVAL_MS
import com.jomurgel.pocketcasts.playback.PlayNowResult
import com.jomurgel.pocketcasts.playback.PlaybackController
import com.jomurgel.pocketcasts.playback.PlayerHandle
import com.jomurgel.pocketcasts.playback.QUEUE_SETTLE_MS
import com.jomurgel.pocketcasts.playback.SEEK_READY_TIMEOUT_MS
import com.jomurgel.pocketcasts.playback.SleepTimer
import com.thelightphone.sdk.audio.LightAudioError
import com.thelightphone.sdk.audio.LightAudioErrorKind
import com.thelightphone.sdk.audio.LightAudioItem
import com.thelightphone.sdk.audio.LightAudioSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Behaves like the SDK player where it matters: loading a queue stops audio and
 * zeroes position and length, the length arrives a beat later, and a seek is
 * clamped to whatever length is known at that moment.
 */
private class FakePlayerHandle(private val scope: CoroutineScope) : PlayerHandle {
    override val positionMs = MutableStateFlow(0L)
    override val durationMs = MutableStateFlow(0L)
    override val isPlaying = MutableStateFlow(false)
    override val currentMediaItemIndex = MutableStateFlow(-1)
    override val error = MutableStateFlow<LightAudioError?>(null)
    override var speed: Float = 1.0f

    var queue: List<LightAudioItem> = emptyList()
    var loads = 0
    var seekedToMs: Long? = null
    var ready = true
    var autoPlayOnPlay = true

    /** Length the loaded item turns out to have, or null if it never reports one. */
    var itemDurationMs: Long? = 1_800_000L

    /** When set, the player takes until this completes to connect. */
    var readyGate: CompletableDeferred<Boolean>? = null
    var released = false

    override suspend fun awaitReady(): Boolean = readyGate?.await() ?: ready
    override fun setMediaQueue(items: List<LightAudioItem>, startIndex: Int) {
        loads++
        queue = items
        isPlaying.value = false
        positionMs.value = 0
        durationMs.value = 0
        currentMediaItemIndex.value = startIndex
        itemDurationMs?.let { resolved -> scope.launch { durationMs.value = resolved } }
    }

    override fun play() {
        if (autoPlayOnPlay) isPlaying.value = true
    }

    override fun pause() {
        isPlaying.value = false
    }

    override fun stop() {
        isPlaying.value = false
    }

    override fun seekTo(ms: Long) {
        val landed = ms.coerceIn(0L, durationMs.value)
        seekedToMs = landed
        positionMs.value = landed
    }

    override fun skipBack() = Unit
    override fun skipForward() = Unit
    override fun release() {
        released = true
    }
}

private fun episode(
    positionSec: Long = 0,
    filePath: String? = null,
    uuid: String = "e1",
    title: String = "Episode",
    durationSec: Long = 1800,
) = EpisodeEntity(
    uuid = uuid, podcastUuid = "p1", title = title,
    publishedAt = 1, durationSec = durationSec, audioUrl = "https://cdn.test/$uuid.mp3",
    positionSec = positionSec, filePath = filePath,
)

private fun queueItem(uuid: String) = QueueItem(uuid, "p1", "Episode $uuid", "https://cdn.test/$uuid.mp3")

private fun FakePlayerHandle.titles() = queue.map { it.metadata?.title }

private class NoopQueueBackend : SyncBackend {
    override suspend fun unsubscribe(podcastUuid: String) = Unit

    override suspend fun fetchSubscriptions(): List<RemotePodcast> = emptyList()
    override suspend fun fetchEpisodes(podcastUuid: String): List<RemoteEpisode> = emptyList()
    override suspend fun fetchInProgress(): List<RemoteEpisodeState> = emptyList()
    /** When set, the server answers every sync with this queue. */
    var serverQueue: List<RemoteQueueEpisode>? = null

    override suspend fun syncUpNext(serverModified: Long, changes: List<RemoteQueueChange>): RemoteQueueResult =
        RemoteQueueResult(serverModified + 1, serverQueue)

    override suspend fun fetchEpisodeUserStates(podcastUuid: String): List<com.jomurgel.pocketcasts.data.sync.RemoteEpisodeUserState> = emptyList()

    override suspend fun pushEpisodeFlags(changes: List<com.jomurgel.pocketcasts.data.sync.RemoteEpisodeFlagChange>) = Unit

    override suspend fun fetchNewEpisodes(newestKnown: Map<String, String>) =
        emptyMap<String, com.jomurgel.pocketcasts.data.sync.RemoteNewEpisodes>()

    override suspend fun fetchEpisodeChanges(sinceMs: Long) =
        com.jomurgel.pocketcasts.data.sync.RemoteEpisodeChanges(sinceMs, emptyList())
}

class PlaybackControllerTest {

    private val episodeDao = FakeEpisodeDao()
    private val pendingDao = FakePendingProgressDao()
    private val backend = NoopQueueBackend()
    private val queue = UpNextQueue(FakeSyncMetaDao(), backend, now = { 42L })

    private fun progressRepo() = ProgressRepository(
        episodeDao = episodeDao,
        pendingProgressDao = pendingDao,
        syncApi = null,
        schedulePush = {},
        now = { 99L },
    )

    @Test
    fun `play resumes from saved position and records progress`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(
            this, progressRepo(), queue,
            episodeLookup = { episodeDao.get(it) },
        )
        episodeDao.insertIgnore(listOf(episode(positionSec = 0)))

        assertTrue(controller.attach { handle })
        controller.play(episode(positionSec = 642), "Show One")
        runCurrent()

        assertEquals(642_000L, handle.seekedToMs)
        assertTrue(handle.isPlaying.value)
        assertEquals("Episode", controller.nowPlaying.value?.episodeTitle)
        assertEquals(642, pendingDao.rows["e1"]?.positionSec)
        controller.shutdownForTest()
    }

    @Test
    fun `playing an episode that's already played starts it from the beginning`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(
            this, progressRepo(), queue,
            episodeLookup = { episodeDao.get(it) },
        )
        val played = episode(positionSec = 1_800).copy(playStatus = PlayStatus.COMPLETE)
        episodeDao.insertIgnore(listOf(played))
        assertTrue(controller.attach { handle })

        controller.play(played, "Show One")
        runCurrent()

        assertEquals(null, handle.seekedToMs)
        assertTrue(handle.isPlaying.value)
        controller.shutdownForTest()
    }

    @Test
    fun `pause works while the audio is still loading`() = runTest {
        val handle = FakePlayerHandle(this)
        handle.autoPlayOnPlay = false
        val controller = PlaybackController(
            this, progressRepo(), queue,
            episodeLookup = { episodeDao.get(it) },
        )
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()
        assertTrue(controller.isPreparing.value)

        controller.togglePlayPause()
        handle.autoPlayOnPlay = true
        runCurrent()

        assertEquals(false, controller.isPreparing.value)
        assertEquals(false, handle.isPlaying.value)
        controller.shutdownForTest()
    }

    @Test
    fun `near-start positions do not seek`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(
            this, progressRepo(), queue,
            episodeLookup = { episodeDao.get(it) },
        )
        assertTrue(controller.attach { handle })
        controller.play(episode(positionSec = 3), "Show One")
        runCurrent()
        assertEquals(null, handle.seekedToMs)
        controller.shutdownForTest()
    }

    @Test
    fun `downloaded episodes play from file`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(
            this, progressRepo(), queue,
            episodeLookup = { episodeDao.get(it) },
        )
        episodeDao.insertIgnore(listOf(episode(filePath = "/data/episodes/e1.mp3")))
        assertTrue(controller.attach { handle })
        controller.play(episode(filePath = "/data/episodes/e1.mp3"), "Show One")
        runCurrent()
        assertTrue(handle.queue.single().source is LightAudioSource.FileSource)
        assertTrue(controller.nowPlaying.value?.fromDownload == true)
        controller.shutdownForTest()
    }

    @Test
    fun `sampler records while playing and on pause`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(
            this, progressRepo(), queue,
            episodeLookup = { episodeDao.get(it) },
        )
        episodeDao.insertIgnore(listOf(episode()))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()

        handle.positionMs.value = 15_000L
        advanceTimeBy(PROGRESS_SAMPLE_INTERVAL_MS + 1)
        runCurrent()
        assertEquals(15, pendingDao.rows["e1"]?.positionSec)

        handle.positionMs.value = 21_000L
        handle.pause()
        runCurrent()
        assertEquals(21, pendingDao.rows["e1"]?.positionSec)
        controller.shutdownForTest()
    }

    @Test
    fun `while playing, progress is saved every sample but pushed only on pause and every few minutes`() = runTest {
        var pushes = 0
        val repo = ProgressRepository(episodeDao, pendingDao, syncApi = null, schedulePush = { pushes++ }, now = { 99L })
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(
            this, repo, queue,
            episodeLookup = { episodeDao.get(it) },
            elapsedNow = { testScheduler.currentTime },
        )
        episodeDao.insertIgnore(listOf(episode(durationSec = 3_600)))
        assertTrue(controller.attach { handle })
        controller.play(episode(durationSec = 3_600), "Show One")
        runCurrent()
        val afterStart = pushes

        fun listen(samples: Int) = repeat(samples) {
            handle.positionMs.value += PROGRESS_SAMPLE_INTERVAL_MS
            advanceTimeBy(PROGRESS_SAMPLE_INTERVAL_MS)
            runCurrent()
        }
        val perPush = (PROGRESS_PUSH_INTERVAL_MS / PROGRESS_SAMPLE_INTERVAL_MS).toInt()

        // Short of the push interval: every sample saved, none pushed.
        listen(perPush - 1)
        assertEquals((perPush - 1) * 15L, pendingDao.rows["e1"]?.positionSec)
        assertEquals(afterStart, pushes)

        // The sample that reaches it goes out, and the count starts again.
        listen(1)
        assertEquals(afterStart + 1, pushes)
        listen(perPush - 1)
        assertEquals(afterStart + 1, pushes)

        // Pausing always pushes.
        handle.positionMs.value += 5_000
        handle.pause()
        runCurrent()
        assertEquals(afterStart + 2, pushes)
        controller.shutdownForTest()
    }

    @Test
    fun `preparing state shows until audio actually rolls`() = runTest {
        val handle = FakePlayerHandle(this)
        // Audio does not start rolling on play() until we say so.
        handle.autoPlayOnPlay = false
        val controller = PlaybackController(
            this, progressRepo(), queue,
            episodeLookup = { episodeDao.get(it) },
        )
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()

        assertTrue(controller.isPreparing.value)
        assertEquals(false, controller.isPlaying.value)

        handle.isPlaying.value = true // buffering done, audio rolling
        runCurrent()
        assertEquals(false, controller.isPreparing.value)
        controller.shutdownForTest()
    }

    @Test
    fun `refresh queue swaps to downloaded file preserving position`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(
            this, progressRepo(), queue,
            episodeLookup = { episodeDao.get(it) },
        )
        episodeDao.insertIgnore(listOf(episode()))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()
        assertTrue(handle.queue.single().source is LightAudioSource.UrlSource)

        // Download lands mid-stream.
        episodeDao.updateDownloadState("e1", 3, 100, "/data/episodes/e1.mp3")
        handle.positionMs.value = 30_000L
        controller.refreshQueueInPlayer()
        runCurrent()

        assertTrue(handle.queue.single().source is LightAudioSource.FileSource)
        assertEquals(30_000L, handle.seekedToMs)
        assertTrue(handle.isPlaying.value)
        assertTrue(controller.nowPlaying.value?.fromDownload == true)
        controller.shutdownForTest()
    }

    @Test
    fun `play now connects the player and starts the episode without the player screen`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })

        val result = controller.playNow(episode(), "Show One") { handle }
        runCurrent()

        assertEquals(PlayNowResult.Started, result)
        assertTrue(handle.isPlaying.value)
        assertEquals("e1", controller.nowPlaying.value?.episodeUuid)
        assertEquals("e1", queue.head()?.episodeUuid)
        controller.shutdownForTest()
    }

    @Test
    fun `starting an episode uses the default speed, and the speed button doesn't change the default`() = runTest {
        val handle = FakePlayerHandle(this)
        var defaultSpeed = 1.2f
        val controller = PlaybackController(
            this,
            progressRepo(),
            queue,
            episodeLookup = { episodeDao.get(it) },
            defaultSpeed = { defaultSpeed },
        )

        controller.playNow(episode(), "Show One") { handle }
        runCurrent()
        assertEquals(1.2f, controller.speed.value)
        assertEquals(1.2f, handle.speed)

        controller.cycleSpeed()
        assertEquals(1.5f, handle.speed)
        assertEquals(1.2f, defaultSpeed)

        // The next episode started goes back to the default, whatever it is now.
        defaultSpeed = 1.8f
        controller.play(episode(uuid = "e2"), "Show One")
        runCurrent()
        assertEquals(1.8f, controller.speed.value)
        assertEquals(1.8f, handle.speed)
        controller.shutdownForTest()
    }

    @Test
    fun `play now leaves the episode that's already playing alone`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        controller.playNow(episode(), "Show One") { handle }
        runCurrent()
        val loadsBefore = handle.loads

        val again = controller.playNow(episode(), "Show One") { error("the live player is reused") }
        runCurrent()

        assertEquals(PlayNowResult.AlreadyPlaying, again)
        assertEquals(loadsBefore, handle.loads)
        assertTrue(handle.isPlaying.value)
        controller.shutdownForTest()
    }

    @Test
    fun `play now fails without touching the queue when the player never readies`() = runTest {
        val handle = FakePlayerHandle(this).apply { ready = false }
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })

        val result = controller.playNow(episode(), "Show One") { handle }

        assertIs<PlayNowResult.Failed>(result)
        assertEquals(null, controller.nowPlaying.value)
        assertEquals(null, queue.head())
    }

    @Test
    fun `play now reports a player that can't be created`() = runTest {
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })

        val result = controller.playNow(episode(), "Show One") { throw IllegalStateException("Audio is busy.") }

        assertEquals(PlayNowResult.Failed("Audio is busy."), result)
        assertEquals(null, queue.head())
    }

    @Test
    fun `attach fails cleanly when the player never readies`() = runTest {
        val handle = FakePlayerHandle(this).apply { ready = false }
        val controller = PlaybackController(
            this, progressRepo(), queue,
            episodeLookup = { episodeDao.get(it) },
        )
        assertEquals(false, controller.attach { handle })
    }

    @Test
    fun `switching episodes records each one's own position`() = runTest {
        val handle = FakePlayerHandle(this)
        // Lookups take real time in the tool, long enough for the player's reset to be seen mid-switch.
        val controller = PlaybackController(
            this, progressRepo(), queue,
            episodeLookup = { delay(1); episodeDao.get(it) },
        )
        val first = episode(uuid = "e1", durationSec = 2520)
        val second = episode(uuid = "e2", title = "Second", durationSec = 3600)
        episodeDao.insertIgnore(listOf(first, second))
        assertTrue(controller.attach { handle })
        controller.play(first, "Show One")
        runCurrent()
        // Deep into the first episode; the player keeps reporting this until the next one loads.
        handle.positionMs.value = 2_400_000L
        handle.durationMs.value = 2_520_000L
        runCurrent()

        controller.play(second, "Show One")
        runCurrent()

        assertEquals(2400, pendingDao.rows["e1"]?.positionSec)
        assertEquals(2400, episodeDao.get("e1")!!.positionSec)
        assertEquals(null, pendingDao.rows["e2"])
        assertEquals(PlayStatus.UNPLAYED, episodeDao.get("e2")!!.playStatus)
        controller.shutdownForTest()
    }

    @Test
    fun `auto-advance marks an episode of unknown length as played`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        // "x" was queued on another device and isn't in the local catalog.
        queue.playLast(queueItem("x"))
        queue.playLast(queueItem("y"))
        assertTrue(controller.attach { handle })
        controller.playFromQueue()
        runCurrent()

        handle.currentMediaItemIndex.value = 1
        runCurrent()

        assertEquals(PlayStatus.COMPLETE, pendingDao.rows["x"]?.status)
        assertEquals("y", controller.nowPlaying.value?.episodeUuid)
        assertEquals(listOf("y"), queue.queue.value.map { it.episodeUuid })
        controller.shutdownForTest()
    }

    @Test
    fun `an episode queued from another screen reaches the player`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        episodeDao.insertIgnore(listOf(episode()))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()
        handle.positionMs.value = 30_000L
        assertEquals(1, handle.queue.size)

        queue.playNext(queueItem("e2"))
        advanceTimeBy(QUEUE_SETTLE_MS + 1)
        runCurrent()

        assertEquals(listOf("Episode", "Episode e2"), handle.titles())
        assertEquals(30_000L, handle.seekedToMs)
        assertEquals("e1", controller.nowPlaying.value?.episodeUuid)

        handle.currentMediaItemIndex.value = 1
        runCurrent()
        assertEquals("e2", controller.nowPlaying.value?.episodeUuid)
        controller.shutdownForTest()
    }

    @Test
    fun `a queue changed on another device does not replace the playing episode`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        episodeDao.insertIgnore(listOf(episode()))
        assertTrue(controller.attach { handle })
        // The server now leads with a different episode than the one we start.
        backend.serverQueue = listOf(
            RemoteQueueEpisode(uuid = "c", title = "Episode c", audioUrl = "https://cdn.test/c.mp3", podcastUuid = "p1"),
            RemoteQueueEpisode(uuid = "e1", title = "Episode", audioUrl = "https://cdn.test/e1.mp3", podcastUuid = "p1"),
        )
        controller.play(episode(), "Show One")
        runCurrent()
        advanceTimeBy(QUEUE_SETTLE_MS + 1)
        runCurrent()
        assertEquals("c", queue.queue.value.first().episodeUuid)

        controller.refreshQueueInPlayer()
        runCurrent()

        assertEquals("e1", controller.nowPlaying.value?.episodeUuid)
        assertEquals(listOf("Episode", "Episode c"), handle.titles())
        controller.shutdownForTest()
    }

    @Test
    fun `a queue edit while listening keeps the place and keeps playing`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        episodeDao.insertIgnore(listOf(episode()))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()
        handle.positionMs.value = 95_000L
        runCurrent()

        queue.playLast(queueItem("e2"))
        advanceTimeBy(QUEUE_SETTLE_MS + 1)
        runCurrent()

        assertEquals(95_000L, handle.positionMs.value)
        assertEquals(95_000L, controller.positionMs.value)
        assertTrue(handle.isPlaying.value)
        // The reload's moment at zero never counts as progress.
        assertEquals(null, pendingDao.rows["e1"])
        controller.shutdownForTest()
    }

    @Test
    fun `two queue edits in a row do not leave playback paused`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        episodeDao.insertIgnore(listOf(episode()))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()
        handle.positionMs.value = 95_000L
        runCurrent()
        // Audio takes a while to roll again after each reload.
        handle.autoPlayOnPlay = false

        queue.playLast(queueItem("e2"))
        advanceTimeBy(QUEUE_SETTLE_MS + 1)
        runCurrent()
        queue.playLast(queueItem("e3"))
        advanceTimeBy(QUEUE_SETTLE_MS + 1)
        runCurrent()

        assertEquals(listOf("Episode", "Episode e2", "Episode e3"), handle.titles())
        assertEquals(95_000L, handle.positionMs.value)
        // Still on its way back, not stopped: the second reload saw the first's buffering as playing.
        assertTrue(controller.isPreparing.value || handle.isPlaying.value)
        controller.shutdownForTest()
    }

    @Test
    fun `a stream that never reports its length still starts`() = runTest {
        val handle = FakePlayerHandle(this).apply { itemDurationMs = null }
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        assertTrue(controller.attach { handle })

        val starting = launch { controller.play(episode(positionSec = 642), "Show One") }
        runCurrent()
        assertEquals(false, handle.isPlaying.value)
        advanceTimeBy(SEEK_READY_TIMEOUT_MS + 1)
        runCurrent()

        assertTrue(handle.isPlaying.value)
        starting.join()
        controller.shutdownForTest()
    }

    @Test
    fun `pausing past the listed length of a longer file does not finish the episode`() = runTest {
        val handle = FakePlayerHandle(this).apply { itemDurationMs = 2_000_000L }
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        // Listed as 28 minutes; the file with its ads runs over 33.
        episodeDao.insertIgnore(listOf(episode(durationSec = 1698)))
        assertTrue(controller.attach { handle })
        controller.play(episode(durationSec = 1698), "Show One")
        runCurrent()

        handle.positionMs.value = 1_750_000L
        handle.pause()
        runCurrent()

        assertEquals("e1", controller.nowPlaying.value?.episodeUuid)
        assertEquals(listOf("e1"), queue.queue.value.map { it.episodeUuid })
        // Saved as still in progress, by the file's length, not finished by the listed one.
        assertEquals(PlayStatus.IN_PROGRESS, pendingDao.rows["e1"]?.status)
        assertEquals(PlayStatus.IN_PROGRESS, episodeDao.get("e1")?.playStatus)
        controller.shutdownForTest()
    }

    @Test
    fun `a player that's still connecting when its caller goes away is let go, and the next one works`() = runTest {
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        val slow = FakePlayerHandle(this).apply { readyGate = CompletableDeferred() }
        val leaving = launch { controller.attach { slow } }
        runCurrent()
        leaving.cancel()
        runCurrent()
        assertTrue(slow.released)

        val good = FakePlayerHandle(this)
        assertTrue(controller.attach { good })
        controller.play(episode(), "Show One")
        runCurrent()
        assertTrue(good.isPlaying.value)
        controller.shutdownForTest()
    }

    @Test
    fun `resetting for a new account forgets the last one's error and place`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()
        handle.positionMs.value = 600_000L
        handle.error.value = LightAudioError(LightAudioErrorKind.Source, "IO_NETWORK", 0)
        runCurrent()

        controller.reset()
        runCurrent()

        assertEquals(null, controller.error.value)
        assertEquals(0L, controller.positionMs.value)
        assertEquals(0L, controller.durationMs.value)
        controller.shutdownForTest()
    }

    @Test
    fun `two screens connecting at once share one player`() = runTest {
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        var made = 0
        val handle = FakePlayerHandle(this).apply { readyGate = CompletableDeferred() }
        val first = async { controller.attach { made++; handle } }
        val second = async { controller.attach { made++; handle } }
        runCurrent()
        handle.readyGate!!.complete(true)

        assertTrue(first.await())
        assertTrue(second.await())
        assertEquals(1, made)
        controller.shutdownForTest()
    }

    @Test
    fun `the last episode ending marks it played even when listed as longer`() = runTest {
        val handle = FakePlayerHandle(this).apply { itemDurationMs = 2_000_000L }
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        episodeDao.insertIgnore(listOf(episode(durationSec = 2400)))
        assertTrue(controller.attach { handle })
        controller.play(episode(durationSec = 2400), "Show One")
        runCurrent()

        handle.positionMs.value = 2_000_000L
        handle.pause()
        runCurrent()

        assertEquals(null, controller.nowPlaying.value)
        assertEquals(emptyList(), queue.queue.value)
        assertEquals(PlayStatus.COMPLETE, episodeDao.get("e1")!!.playStatus)
        controller.shutdownForTest()
    }

    @Test
    fun `reset stops playback and forgets the session`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        episodeDao.insertIgnore(listOf(episode()))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()

        controller.reset()
        runCurrent()

        assertEquals(null, controller.nowPlaying.value)
        assertEquals(false, handle.isPlaying.value)
        controller.shutdownForTest()
    }

    @Test
    fun `marking a queued episode played records it finished and takes it out of Up Next`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        episodeDao.insertIgnore(listOf(episode(), episode(uuid = "e2")))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        queue.playLast(queueItem("e2"))
        advanceTimeBy(QUEUE_SETTLE_MS + 1)
        runCurrent()

        controller.markPlayed(episode(uuid = "e2"))
        advanceTimeBy(QUEUE_SETTLE_MS + 1)
        runCurrent()

        assertEquals(PlayStatus.COMPLETE, pendingDao.rows["e2"]?.status)
        assertEquals(listOf("e1"), queue.queue.value.map { it.episodeUuid })
        assertEquals("e1", controller.nowPlaying.value?.episodeUuid)
        assertTrue(handle.isPlaying.value)
        controller.shutdownForTest()
    }

    @Test
    fun `marking the playing episode played moves on to the next one`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        episodeDao.insertIgnore(listOf(episode(), episode(uuid = "e2")))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        queue.playLast(queueItem("e2"))
        advanceTimeBy(QUEUE_SETTLE_MS + 1)
        runCurrent()
        handle.positionMs.value = 600_000L

        controller.markPlayed(episode())
        advanceTimeBy(PROGRESS_SAMPLE_INTERVAL_MS * 3)
        runCurrent()

        assertEquals("e2", controller.nowPlaying.value?.episodeUuid)
        assertEquals(listOf("Episode e2"), handle.titles())
        assertTrue(handle.isPlaying.value)
        assertEquals(listOf("e2"), queue.queue.value.map { it.episodeUuid })
        // The sampler kept running and must not have put e1 back in progress.
        assertEquals(PlayStatus.COMPLETE, pendingDao.rows["e1"]?.status)
        assertEquals(PlayStatus.COMPLETE, episodeDao.get("e1")?.playStatus)
        controller.shutdownForTest()
    }

    @Test
    fun `marking the playing episode played with nothing after it stops`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        episodeDao.insertIgnore(listOf(episode()))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()

        controller.markPlayed(episode())
        advanceTimeBy(PROGRESS_SAMPLE_INTERVAL_MS * 2)
        runCurrent()

        assertEquals(null, controller.nowPlaying.value)
        assertFalse(handle.isPlaying.value)
        assertEquals(emptyList(), queue.queue.value)
        assertEquals(PlayStatus.COMPLETE, pendingDao.rows["e1"]?.status)
        controller.shutdownForTest()
    }

    @Test
    fun `seeking moves the player and the shown position together`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        episodeDao.insertIgnore(listOf(episode()))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()

        controller.seekTo(600_000)
        assertEquals(600_000L, handle.seekedToMs)
        assertEquals(600_000L, controller.positionMs.value)

        controller.seekTo(-10)
        assertEquals(0L, handle.seekedToMs)
        controller.shutdownForTest()
    }

    @Test
    fun `mark all played finishes every one, moves the player on, and empties them from Up Next`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        episodeDao.insertIgnore(listOf(episode(), episode(uuid = "e2"), episode(uuid = "e3"), episode(uuid = "other")))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        queue.playLast(queueItem("e2"))
        queue.playLast(queueItem("other"))
        advanceTimeBy(QUEUE_SETTLE_MS + 1)
        runCurrent()

        controller.markAllPlayed(listOf(episode(), episode(uuid = "e2"), episode(uuid = "e3")))
        advanceTimeBy(PROGRESS_SAMPLE_INTERVAL_MS * 2)
        runCurrent()

        assertEquals("other", controller.nowPlaying.value?.episodeUuid)
        assertEquals(listOf("other"), queue.queue.value.map { it.episodeUuid })
        listOf("e1", "e2", "e3").forEach { assertEquals(PlayStatus.COMPLETE, pendingDao.rows[it]?.status, it) }
        assertEquals(null, pendingDao.rows["other"]?.status?.takeIf { it == PlayStatus.COMPLETE })
        controller.shutdownForTest()
    }

    @Test
    fun `marking an episode unplayed resets it to the start`() = runTest {
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        episodeDao.insertIgnore(listOf(episode(positionSec = 900)))

        controller.markUnplayed(episode(positionSec = 900))
        runCurrent()

        assertEquals(PlayStatus.UNPLAYED, pendingDao.rows["e1"]?.status)
        assertEquals(0, pendingDao.rows["e1"]?.positionSec)
        assertEquals(0, episodeDao.get("e1")?.positionSec)
        controller.shutdownForTest()
    }

    @Test
    fun `marking the playing episode unplayed pauses it at the start`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = PlaybackController(this, progressRepo(), queue, episodeLookup = { episodeDao.get(it) })
        episodeDao.insertIgnore(listOf(episode()))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()
        handle.positionMs.value = 600_000L
        advanceTimeBy(PROGRESS_SAMPLE_INTERVAL_MS + 1)
        runCurrent()

        controller.markUnplayed(episode())
        advanceTimeBy(PROGRESS_SAMPLE_INTERVAL_MS * 2)
        runCurrent()

        assertFalse(handle.isPlaying.value)
        assertEquals(0L, handle.positionMs.value)
        assertEquals("e1", controller.nowPlaying.value?.episodeUuid)
        assertEquals(PlayStatus.UNPLAYED, pendingDao.rows["e1"]?.status)
        assertEquals(0, pendingDao.rows["e1"]?.positionSec)
        controller.shutdownForTest()
    }

    // --- sleep timer ---

    private val minute = 60_000L

    private fun TestScope.sleepController(handle: FakePlayerHandle) =
        PlaybackController(
            this, progressRepo(), queue,
            episodeLookup = { episodeDao.get(it) },
            elapsedNow = { testScheduler.currentTime },
        )

    @Test
    fun `a timed sleep timer pauses at its deadline and saves the place`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = sleepController(handle)
        episodeDao.insertIgnore(listOf(episode()))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()
        handle.positionMs.value = 600_000L

        controller.cycleSleepTimer()
        assertEquals("15:00", controller.sleepLabel())
        advanceTimeBy(15 * minute - 2_000)
        runCurrent()
        assertTrue(handle.isPlaying.value)

        advanceTimeBy(3_000)
        runCurrent()
        assertFalse(handle.isPlaying.value)
        assertEquals(SleepTimer.Off, controller.sleepTimer.value)
        assertEquals(600, pendingDao.rows["e1"]?.positionSec)
        controller.shutdownForTest()
    }

    @Test
    fun `pausing and resuming by hand keeps the original deadline`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = sleepController(handle)
        episodeDao.insertIgnore(listOf(episode()))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()

        controller.cycleSleepTimer()
        advanceTimeBy(5 * minute)
        controller.togglePlayPause()
        advanceTimeBy(5 * minute)
        controller.togglePlayPause()
        runCurrent()
        assertEquals("5:00", controller.sleepLabel())

        advanceTimeBy(5 * minute + 2_000)
        runCurrent()
        assertFalse(handle.isPlaying.value)
        controller.shutdownForTest()
    }

    @Test
    fun `a timer that runs out while paused just turns off`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = sleepController(handle)
        episodeDao.insertIgnore(listOf(episode()))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()

        controller.cycleSleepTimer()
        controller.togglePlayPause()
        advanceTimeBy(16 * minute)
        runCurrent()
        assertEquals(SleepTimer.Off, controller.sleepTimer.value)

        controller.togglePlayPause()
        advanceTimeBy(30 * minute)
        runCurrent()
        assertTrue(handle.isPlaying.value)
        controller.shutdownForTest()
    }

    @Test
    fun `end of episode pauses at the start of the next one instead of playing it`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = sleepController(handle)
        queue.playLast(queueItem("x"))
        queue.playLast(queueItem("y"))
        assertTrue(controller.attach { handle })
        controller.playFromQueue()
        runCurrent()

        repeat(4) { controller.cycleSleepTimer() }
        assertEquals(SleepTimer.EndOfEpisode, controller.sleepTimer.value)

        handle.currentMediaItemIndex.value = 1
        runCurrent()

        assertEquals("y", controller.nowPlaying.value?.episodeUuid)
        assertFalse(handle.isPlaying.value)
        assertEquals(SleepTimer.Off, controller.sleepTimer.value)
        assertEquals(PlayStatus.COMPLETE, pendingDao.rows["x"]?.status)
        controller.shutdownForTest()
    }

    @Test
    fun `stopping the session cancels the timer`() = runTest {
        val handle = FakePlayerHandle(this)
        val controller = sleepController(handle)
        episodeDao.insertIgnore(listOf(episode()))
        assertTrue(controller.attach { handle })
        controller.play(episode(), "Show One")
        runCurrent()

        controller.cycleSleepTimer()
        controller.reset()
        assertEquals(SleepTimer.Off, controller.sleepTimer.value)
        advanceTimeBy(20 * minute)
        runCurrent()
        controller.shutdownForTest()
    }
}

class ShownDurationTest {
    @Test
    fun `the player's length wins once it knows it`() {
        assertEquals(2_000_000L, com.jomurgel.pocketcasts.ui.shownDurationMs(2_000_000L, episode(durationSec = 1800)))
    }

    @Test
    fun `before the audio loads, the listed length shows instead of zero`() {
        assertEquals(1_800_000L, com.jomurgel.pocketcasts.ui.shownDurationMs(0L, episode(durationSec = 1800)))
        assertEquals(0L, com.jomurgel.pocketcasts.ui.shownDurationMs(0L, null))
    }
}
