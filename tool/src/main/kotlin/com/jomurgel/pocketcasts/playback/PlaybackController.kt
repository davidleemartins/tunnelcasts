package com.jomurgel.pocketcasts.playback

import com.jomurgel.pocketcasts.data.ProgressRepository
import com.jomurgel.pocketcasts.data.QueueItem
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.data.toQueueItem
import com.thelightphone.sdk.audio.LightAudioError
import com.thelightphone.sdk.audio.LightAudioItem
import com.thelightphone.sdk.audio.LightAudioSource
import com.thelightphone.sdk.audio.LightMediaMetadata
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What is (or was last) loaded in the detached session, for UI surfaces. */
data class NowPlaying(
    val episodeUuid: String,
    val podcastUuid: String,
    val episodeTitle: String,
    val podcastTitle: String,
    /** True when the loaded source is a local download rather than a stream. */
    val fromDownload: Boolean = false,
)

const val PROGRESS_SAMPLE_INTERVAL_MS = 15_000L

/**
 * While an episode plays, its position goes to Pocket Casts at most this often.
 * Each sample is saved on the phone; pausing, stopping or moving to another
 * episode pushes straight away. Pushing every sample kept the radio awake.
 */
const val PROGRESS_PUSH_INTERVAL_MS = 5 * 60_000L

/** Skip seeking when resuming within the first few seconds. */
const val RESUME_MIN_POSITION_SEC = 5L

/** Positions this close to the end count as "finished". */
const val FINISH_THRESHOLD_MS = 2_000L

/** Let a burst of queue edits (a move is a remove plus an insert) land as one reload. */
const val QUEUE_SETTLE_MS = 250L

/** How long a freshly loaded item gets to report its length before we stop waiting to seek into it. */
const val SEEK_READY_TIMEOUT_MS = 15_000L

/** How often a running sleep timer checks the clock. */
private const val SLEEP_CHECK_INTERVAL_MS = 1_000L

val SPEED_PRESETS = listOf(0.8f, 1.0f, 1.2f, 1.5f, 1.8f, 2.0f)

/**
 * Process-wide owner of the single detached player handle. The player's media
 * queue mirrors Up Next: current episode at index 0, upcoming behind it.
 * Auto-advancing to the next item (or finishing the last) removes the done
 * episode from Up Next, matching Pocket Casts semantics.
 *
 * The controller watches Up Next itself, so an edit from any screen or a queue
 * adopted from the server reaches the player. The episode being listened to is
 * never swapped out by such a change: it stays put and the rest lines up behind it.
 */
class PlaybackController(
    private val scope: CoroutineScope,
    private val progressRepository: ProgressRepository,
    private val upNextQueue: UpNextQueue,
    private val episodeLookup: suspend (String) -> EpisodeEntity? = { null },
    private val podcastTitleLookup: suspend (String) -> String = { "" },
    /** Monotonic, so the sleep timer ignores changes to the phone's clock. */
    private val elapsedNow: () -> Long = { System.nanoTime() / 1_000_000 },
    /** The speed an episode starts at when the listener starts it. */
    private val defaultSpeed: suspend () -> Float = { 1.0f },
    // Tunnelcasts: true for shows set to download through the tunnel, which never stream.
    internal val noDirectStream: suspend (String) -> Boolean = { false },
) {
    private var handle: PlayerHandle? = null
    private var samplerJob: Job? = null
    private var mirrorJobs = mutableListOf<Job>()
    private var lastRecordedSec = -1L

    /** When progress last went out, on [elapsedNow]'s clock; null until the first push. */
    private var lastPushAtMs: Long? = null

    /** The QueueItems currently loaded into the player, by player index. */
    private var loadedQueue: List<QueueItem> = emptyList()
    private var lastKnownIndex = 0

    /** Serializes everything that loads the player or moves its queue bookkeeping. */
    private val playerMutex = Mutex()

    /**
     * True from loading a queue until its start position has landed. The player
     * reports zero in between, which is nobody's progress.
     */
    private var settling = false

    private val _nowPlaying = MutableStateFlow<NowPlaying?>(null)
    val nowPlaying: StateFlow<NowPlaying?> = _nowPlaying.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    /**
     * [positionMs] cut to whole seconds, for what's drawn: the player reports
     * four times a second, and the clocks only change once.
     */
    val shownPositionMs: Flow<Long> = _positionMs.map { it / 1000 * 1000 }.distinctUntilChanged()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    /** True between requesting playback and audio actually rolling. */
    private val _isPreparing = MutableStateFlow(false)
    val isPreparing: StateFlow<Boolean> = _isPreparing.asStateFlow()

    private val _speed = MutableStateFlow(1.0f)
    val speed: StateFlow<Float> = _speed.asStateFlow()

    private val _error = MutableStateFlow<LightAudioError?>(null)
    val error: StateFlow<LightAudioError?> = _error.asStateFlow()

    private val _sleepTimer = MutableStateFlow<SleepTimer>(SleepTimer.Off)
    val sleepTimer: StateFlow<SleepTimer> = _sleepTimer.asStateFlow()
    private var sleepJob: Job? = null

    /** Held while a player connects, so a second screen asking waits for it instead of making another. */
    private val attaching = Mutex()

    /**
     * Connects the player if no screen has yet. Only a ready player is kept:
     * if connecting fails, or the screen asking goes away part way, the half
     * made one is released and the next caller starts clean.
     */
    suspend fun attach(factory: () -> PlayerHandle): Boolean = attaching.withLock {
        if (handle != null) return true
        val fresh = factory()
        val ready = try {
            fresh.awaitReady()
        } catch (stopped: Throwable) {
            withContext(NonCancellable) { fresh.release() }
            throw stopped
        }
        if (!ready) {
            fresh.release()
            return false
        }
        handle = fresh
        fresh.speed = _speed.value
        mirror(fresh)
        true
    }

    /**
     * PLAY NOW from anywhere: connect the player if no screen has yet, then
     * start [episode] unless it is already the live session. Nothing touches
     * the queue until the player is ready.
     */
    suspend fun playNow(
        episode: EpisodeEntity,
        podcastTitle: String,
        newHandle: () -> PlayerHandle,
    ): PlayNowResult {
        if (episode.filePath == null && tunnelBlocksStreaming(episode.podcastUuid, noDirectStream)) return PlayNowResult.Failed(TUNNEL_PLAY_AFTER_DOWNLOAD) // Tunnelcasts
        val attached = try {
            attach(newHandle)
        } catch (error: Exception) {
            return PlayNowResult.Failed(error.message ?: AUDIO_UNAVAILABLE)
        }
        if (!attached) return PlayNowResult.Failed(AUDIO_UNAVAILABLE)
        if (nowPlaying.value?.episodeUuid == episode.uuid) return PlayNowResult.AlreadyPlaying
        play(episode, podcastTitle)
        return PlayNowResult.Started
    }

    /** Play [episode] now: it becomes the queue head; upcoming items follow. */
    suspend fun play(episode: EpisodeEntity, podcastTitle: String) {
        playerMutex.withLock {
            recordCurrent()
            upNextQueue.playNow(episode.toQueueItem())
            startQueuePlayback(resumePositionSec = episode.resumeFromSec(), durationSec = episode.durationSec)
        }
        scope.launch { upNextQueue.sync() }
    }

    /**
     * Finished, whether or not it was listened to. It leaves Up Next, as in
     * Pocket Casts, and if it's the one playing, the next episode takes its
     * place (or playback stops when nothing is queued).
     */
    suspend fun markPlayed(episode: EpisodeEntity) {
        playerMutex.withLock {
            val player = handle
            if (_nowPlaying.value?.episodeUuid == episode.uuid && player != null) {
                val wasPlaying = player.isPlaying.value || _isPreparing.value
                upNextQueue.remove(episode.uuid)
                val next = upNextQueue.queue.value
                // "Now playing" moves off this episode before it's recorded as
                // finished, or the sampler could write its position back over it.
                // Marking it played ends it, as far as "sleep at the end of the episode" goes.
                val sleepNow = _sleepTimer.value == SleepTimer.EndOfEpisode
                if (sleepNow) setSleepTimer(SleepTimer.Off)
                if (next.isEmpty()) {
                    _nowPlaying.value = null
                    loadedQueue = emptyList()
                    lastKnownIndex = 0
                    _isPreparing.value = false
                    player.stop()
                } else {
                    val resumeSec = episodeLookup(next.first().episodeUuid)?.positionSec
                        ?.takeIf { it > RESUME_MIN_POSITION_SEC } ?: 0
                    val keepPlaying = wasPlaying && !sleepNow
                    if (keepPlaying) _isPreparing.value = true
                    loadIntoPlayer(player, next, resumeSec * 1000)
                    lastRecordedSec = resumeSec
                    if (keepPlaying) player.play()
                }
            } else {
                upNextQueue.remove(episode.uuid)
            }
            progressRepository.recordCompleted(episode.uuid, episode.podcastUuid, episode.durationSec)
        }
        scope.launch { upNextQueue.sync() }
    }

    /**
     * Every one of [episodes] played, as Show settings' "mark all played" does.
     * The one playing, if it's among them, moves on as [markPlayed] would; the
     * rest leave Up Next and are recorded together, with one queue sync after.
     */
    suspend fun markAllPlayed(episodes: List<EpisodeEntity>) {
        val playingUuid = _nowPlaying.value?.episodeUuid
        val rest = episodes.filter { it.uuid != playingUuid }
        // The others leave the queue first, so the player can't move on to one of them.
        rest.forEach { upNextQueue.remove(it.uuid) }
        progressRepository.recordAllCompleted(rest)
        // markPlayed syncs the queue itself.
        val playing = episodes.firstOrNull { it.uuid == playingUuid }
        if (playing != null) markPlayed(playing) else scope.launch { upNextQueue.sync() }
    }

    /** Back to the start and not started. If it's the one playing, it pauses there. */
    suspend fun markUnplayed(episode: EpisodeEntity) {
        playerMutex.withLock {
            val player = handle
            if (_nowPlaying.value?.episodeUuid == episode.uuid && player != null) {
                _isPreparing.value = false
                player.pause()
                player.seekTo(0)
                _positionMs.value = 0
                // The pause records the position; at 0 with this already set, it skips.
                lastRecordedSec = 0
            }
            progressRepository.recordUnplayed(episode.uuid, episode.podcastUuid, episode.durationSec)
        }
    }

    /** Start whatever is at the head of the synced queue (e.g. from the web). */
    suspend fun playFromQueue() {
        playerMutex.withLock {
            val head = upNextQueue.head() ?: return
            val known = episodeLookup(head.episodeUuid)
            recordCurrent()
            startQueuePlayback(
                resumePositionSec = known?.resumeFromSec() ?: 0,
                durationSec = known?.durationSec ?: 0,
            )
        }
    }

    /** Reload the player's queue in place, e.g. to pick up a finished download. */
    suspend fun refreshQueueInPlayer() {
        playerMutex.withLock {
            val player = handle ?: return
            val desired = queueBehindCurrent() ?: return
            reloadKeepingPosition(player, desired)
        }
    }

    /** Bring the player in line with Up Next after it changed underneath us. */
    private suspend fun reconcileQueue() {
        playerMutex.withLock {
            val player = handle ?: return
            val desired = queueBehindCurrent() ?: return
            val loaded = loadedQueue.drop(lastKnownIndex)
            if (desired.map { it.episodeUuid } == loaded.map { it.episodeUuid }) return
            reloadKeepingPosition(player, desired)
        }
    }

    /**
     * What the player should hold: the episode being listened to, then the rest
     * of Up Next. Up Next's own head can differ (another device started
     * something else); that must not yank the current episode away.
     */
    private fun queueBehindCurrent(): List<QueueItem>? {
        val playing = _nowPlaying.value ?: return null
        val queue = upNextQueue.queue.value
        val current = loadedQueue.getOrNull(lastKnownIndex)?.takeIf { it.episodeUuid == playing.episodeUuid }
            ?: queue.firstOrNull { it.episodeUuid == playing.episodeUuid }
            ?: return null
        return listOf(current) + queue.filterNot { it.episodeUuid == playing.episodeUuid }
    }

    private suspend fun reloadKeepingPosition(player: PlayerHandle, items: List<QueueItem>) {
        // Still buffering from an earlier reload counts as playing, or a second
        // edit close behind the first would leave the audio stopped.
        val wasPlaying = player.isPlaying.value || _isPreparing.value
        val position = player.positionMs.value
        if (wasPlaying) _isPreparing.value = true
        loadIntoPlayer(player, items, position)
        if (wasPlaying) player.play()
    }

    /** Stop and forget the session, e.g. when its account's data is wiped. */
    fun reset() {
        samplerJob?.cancel()
        samplerJob = null
        setSleepTimer(SleepTimer.Off)
        // Cleared first so the pause that follows records nothing.
        _nowPlaying.value = null
        loadedQueue = emptyList()
        lastKnownIndex = 0
        _isPreparing.value = false
        // The last account's error and place mustn't show for the next one.
        _error.value = null
        _positionMs.value = 0
        _durationMs.value = 0
        lastPushAtMs = null
        handle?.stop()
    }

    /** Pauses while audio plays or is still loading; otherwise plays. */
    fun togglePlayPause() {
        val player = handle ?: return
        if (player.isPlaying.value || _isPreparing.value) {
            _isPreparing.value = false
            player.pause()
        } else {
            _isPreparing.value = true
            player.play()
        }
    }

    fun skipBack() {
        handle?.skipBack()
    }

    fun skipForward() {
        handle?.skipForward()
    }

    /** Jump to [positionMs] in the episode playing, as dragging the seek bar does. */
    fun seekTo(positionMs: Long) {
        val player = handle ?: return
        val target = positionMs.coerceAtLeast(0)
        player.seekTo(target)
        _positionMs.value = target
    }

    /** Steps through off, 15, 30 and 60 minutes, and the end of the episode. */
    fun cycleSleepTimer() {
        setSleepTimer(_sleepTimer.value.next(elapsedNow()))
    }

    /** A choice from the sleep timer list. */
    fun chooseSleepTimer(choice: SleepChoice) {
        setSleepTimer(choice.timer(elapsedNow()))
    }

    fun sleepLabel(): String = _sleepTimer.value.label(elapsedNow())

    /**
     * Lives here rather than on the player screen, so it keeps counting with
     * the tool closed: the audio service holds this process while playing.
     * Pausing by hand doesn't stop it, the same as Pocket Casts.
     */
    private fun setSleepTimer(timer: SleepTimer) {
        sleepJob?.cancel()
        sleepJob = null
        _sleepTimer.value = timer
        if (timer !is SleepTimer.Timed) return
        sleepJob = scope.launch {
            // Checked every second against the clock instead of one long wait,
            // which a dozing phone could stretch past the deadline.
            while (true) {
                val left = timer.endsAtMs - elapsedNow()
                if (left <= 0) break
                delay(minOf(left, SLEEP_CHECK_INTERVAL_MS))
            }
            _sleepTimer.value = SleepTimer.Off
            sleepJob = null
            pauseForSleep()
        }
    }

    /** Ran out while already paused: nothing to stop. */
    private fun pauseForSleep() {
        val player = handle ?: return
        if (!player.isPlaying.value && !_isPreparing.value) return
        _isPreparing.value = false
        player.pause()
    }

    /** This episode only; the default for the next one lives in Settings. */
    fun cycleSpeed() {
        setSpeed(SPEED_PRESETS[(SPEED_PRESETS.indexOf(_speed.value) + 1).mod(SPEED_PRESETS.size)])
    }

    private fun setSpeed(speed: Float) {
        _speed.value = speed
        handle?.speed = speed
    }

    private suspend fun startQueuePlayback(resumePositionSec: Long, durationSec: Long) {
        val player = handle ?: return
        val queue = upNextQueue.queue.value
        if (queue.isEmpty()) return
        val startSec = resumePositionSec.takeIf { it > RESUME_MIN_POSITION_SEC } ?: 0
        // Only here, where someone chose to start an episode: one that follows
        // on by itself keeps whatever speed they've been listening at.
        setSpeed(defaultSpeed())
        _isPreparing.value = true
        loadIntoPlayer(player, queue, startSec * 1000)
        player.play()
        lastRecordedSec = resumePositionSec
        lastPushAtMs = elapsedNow()
        if (resumePositionSec > 0) {
            val current = queue.first()
            progressRepository.record(current.episodeUuid, current.podcastUuid, resumePositionSec, durationSec)
        }
    }

    /**
     * Replaces the player's queue and leaves its first item at [startPositionMs].
     * Everything that has to be looked up is fetched before the player is
     * touched, so the switch itself happens in one step: the position and "now
     * playing" always describe the same episode.
     */
    private suspend fun loadIntoPlayer(player: PlayerHandle, items: List<QueueItem>, startPositionMs: Long) {
        val audioItems = items.map { it.toAudioItem(episodeLookup(it.episodeUuid)) }
        val first = nowPlayingFor(items.first())
        settling = true
        try {
            _nowPlaying.value = first
            loadedQueue = items
            lastKnownIndex = 0
            _positionMs.value = startPositionMs
            player.setMediaQueue(audioItems, 0)
            if (startPositionMs > 0) {
                // The player clamps a seek to the item's length, and it only
                // learns the length once the item is prepared. Seek any sooner
                // and it lands on zero.
                withTimeoutOrNull(SEEK_READY_TIMEOUT_MS) { player.durationMs.first { it > 0 } }
                player.seekTo(startPositionMs)
            }
        } finally {
            settling = false
        }
    }

    private suspend fun QueueItem.toAudioItem(known: EpisodeEntity?): LightAudioItem {
        val source = known?.filePath?.let { LightAudioSource.FileSource(File(it)) }
            ?: tunnelSourceInsteadOfStream(podcastUuid, noDirectStream) // Tunnelcasts
            ?: LightAudioSource.UrlSource(known?.audioUrl?.takeIf { it.isNotBlank() } ?: audioUrl)
        return LightAudioItem(
            source = source,
            metadata = LightMediaMetadata(
                title = title,
                artist = podcastTitleLookup(podcastUuid),
                durationMs = known?.durationSec?.times(1000),
            ),
        )
    }

    private suspend fun nowPlayingFor(item: QueueItem) = NowPlaying(
        episodeUuid = item.episodeUuid,
        podcastUuid = item.podcastUuid,
        episodeTitle = item.title,
        podcastTitle = podcastTitleLookup(item.podcastUuid),
        fromDownload = episodeLookup(item.episodeUuid)?.filePath != null,
    )

    private fun mirror(player: PlayerHandle) {
        mirrorJobs += scope.launch { player.positionMs.collect { if (!settling) _positionMs.value = it } }
        mirrorJobs += scope.launch { player.durationMs.collect { _durationMs.value = it } }
        mirrorJobs += scope.launch {
            player.error.collect { error ->
                _error.value = error
                if (error != null) _isPreparing.value = false
            }
        }
        mirrorJobs += scope.launch {
            player.currentMediaItemIndex.collect { index -> onIndexChanged(index) }
        }
        mirrorJobs += scope.launch {
            upNextQueue.queue.collectLatest {
                delay(QUEUE_SETTLE_MS)
                // Once a reload starts it has to finish, even if the queue moves again.
                withContext(NonCancellable) { reconcileQueue() }
            }
        }
        mirrorJobs += scope.launch {
            player.isPlaying.collect { playing ->
                _isPlaying.value = playing
                if (playing) {
                    _isPreparing.value = false
                    startSampler()
                } else {
                    onPaused()
                }
            }
        }
    }

    /** Cancels the mirror/sampler coroutines. Tests only — the real
     * controller lives for the whole process. */
    fun shutdownForTest() {
        sleepJob?.cancel()
        samplerJob?.cancel()
        mirrorJobs.forEach { it.cancel() }
        mirrorJobs.clear()
    }

    /** Auto-advance: items before [index] are finished — clear them out. */
    private fun onIndexChanged(index: Int) {
        scope.launch {
            playerMutex.withLock {
                if (index <= lastKnownIndex || index >= loadedQueue.size) return@launch
                val finished = loadedQueue.subList(lastKnownIndex, index).toList()
                val next = nowPlayingFor(loadedQueue[index])
                lastKnownIndex = index
                _nowPlaying.value = next
                if (_sleepTimer.value == SleepTimer.EndOfEpisode) {
                    // The next episode has only just started; stop it at its beginning.
                    setSleepTimer(SleepTimer.Off)
                    _isPreparing.value = false
                    handle?.pause()
                }
                finished.forEach { done ->
                    val durationSec = episodeLookup(done.episodeUuid)?.durationSec ?: 0
                    progressRepository.recordCompleted(done.episodeUuid, done.podcastUuid, durationSec)
                    upNextQueue.remove(done.episodeUuid)
                }
                lastRecordedSec = -1
            }
            upNextQueue.sync()
        }
    }

    private fun startSampler() {
        if (samplerJob?.isActive == true) return
        samplerJob = scope.launch {
            while (true) {
                delay(PROGRESS_SAMPLE_INTERVAL_MS)
                recordCurrent(pushNow = false)
            }
        }
    }

    private fun onPaused() {
        samplerJob?.cancel()
        samplerJob = null
        scope.launch {
            recordCurrent()
            finishIfEnded()
        }
    }

    /** End of the last queue item: no index transition fires, so catch it here. */
    private suspend fun finishIfEnded() {
        playerMutex.withLock {
            val playing = _nowPlaying.value ?: return
            // The file's real length decides this. The catalog's figure can be
            // minutes off either way once ads are stitched in.
            val duration = _durationMs.value.takeIf { it > 0 } ?: currentDurationMs(playing)
            if (duration <= 0 || _positionMs.value < duration - FINISH_THRESHOLD_MS) return
            if (lastKnownIndex != loadedQueue.lastIndex) return
            progressRepository.recordCompleted(playing.episodeUuid, playing.podcastUuid, currentDurationMs(playing) / 1000)
            upNextQueue.remove(playing.episodeUuid)
            _nowPlaying.value = null
            loadedQueue = emptyList()
            lastKnownIndex = 0
            if (_sleepTimer.value == SleepTimer.EndOfEpisode) setSleepTimer(SleepTimer.Off)
        }
        upNextQueue.sync()
    }

    /**
     * Saves where the episode is. [pushNow] false is the sampler: it pushes only
     * once [PROGRESS_PUSH_INTERVAL_MS] has passed since the last push.
     */
    private suspend fun recordCurrent(pushNow: Boolean = true) {
        if (settling) return
        val playing = _nowPlaying.value ?: return
        val positionSec = _positionMs.value / 1000
        if (positionSec == lastRecordedSec) return
        lastRecordedSec = positionSec
        val now = elapsedNow()
        val push = pushNow || lastPushAtMs.let { it == null || now - it >= PROGRESS_PUSH_INTERVAL_MS }
        if (push) lastPushAtMs = now
        progressRepository.record(
            playing.episodeUuid,
            playing.podcastUuid,
            positionSec,
            recordedDurationMs(playing) / 1000,
            push = push,
        )
    }

    /**
     * The length a saved position is measured against: the longer of the
     * catalog's and the file's. A file with ads stitched in runs minutes past
     * the listing, and measuring by the listing marked it played early. The
     * file's figure can lag a switch of episode, but erring long only delays
     * "played", which the end of the episode settles anyway.
     */
    private suspend fun recordedDurationMs(playing: NowPlaying): Long =
        maxOf(currentDurationMs(playing), _durationMs.value)

    /**
     * The catalog's duration when we have one. The player's own figure lags a
     * switch of episode and would briefly be the previous episode's length.
     */
    private suspend fun currentDurationMs(playing: NowPlaying): Long =
        episodeLookup(playing.episodeUuid)?.durationSec?.takeIf { it > 0 }?.times(1000) ?: _durationMs.value
}

/**
 * Where playing this episode starts. A played one starts over: its saved
 * position is its end, and resuming there would finish it again at once.
 */
private fun EpisodeEntity.resumeFromSec(): Long = if (playStatus == PlayStatus.COMPLETE) 0 else positionSec

sealed interface PlayNowResult {
    data object Started : PlayNowResult
    data object AlreadyPlaying : PlayNowResult
    data class Failed(val message: String) : PlayNowResult
}

internal const val AUDIO_UNAVAILABLE = "Audio is unavailable."
