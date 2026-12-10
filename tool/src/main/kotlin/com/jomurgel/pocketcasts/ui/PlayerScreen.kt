package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.jomurgel.pocketcasts.AppGraph
import com.jomurgel.pocketcasts.data.DownloadManager
import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.QueueItem
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.playback.AUDIO_UNAVAILABLE
import com.jomurgel.pocketcasts.playback.NowPlaying
import com.jomurgel.pocketcasts.playback.PlaybackController
import com.jomurgel.pocketcasts.playback.SleepTimer
import com.jomurgel.pocketcasts.playback.detachedSpeechHandle
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.audio.DefaultLightAudio
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModel(
    private val controller: PlaybackController,
    private val library: LibraryRepository,
    private val upNextQueue: UpNextQueue,
    private val downloadManager: DownloadManager,
    private val audio: LightAudio,
) : LightViewModel<Unit>() {

    val nowPlaying = controller.nowPlaying
    val isPreparing = controller.isPreparing

    /** The current episode's live row — drives the download action state. */
    val currentEpisode: StateFlow<EpisodeEntity?> = controller.nowPlaying
        .flatMapLatest { playing ->
            if (playing == null) flowOf(null) else library.observeEpisode(playing.episodeUuid)
        }
        .stateIn(viewModelScope, SharingStarted.Lazily, null)
    val queue = upNextQueue.queue

    /** Up Next's first episode, for the clock before anything is loaded here. */
    val queueHeadEpisode: StateFlow<EpisodeEntity?> = upNextQueue.queue
        .map { it.firstOrNull()?.episodeUuid }
        .distinctUntilChanged()
        .flatMapLatest { uuid -> if (uuid == null) flowOf(null) else library.observeEpisode(uuid) }
        .stateIn(viewModelScope, SharingStarted.Lazily, null)
    val positionMs = controller.positionMs
    val durationMs = controller.durationMs
    val isPlaying = controller.isPlaying
    val speed = controller.speed
    val playbackError = controller.error

    private val _attachError = MutableStateFlow<String?>(null)
    val attachError = _attachError.asStateFlow()

    init {
        // Connect to the live session (or a fresh player for the queue head).
        // Starting an episode is PLAY NOW's job, not this screen's.
        viewModelScope.launch {
            try {
                if (!controller.attach { detachedSpeechHandle(audio) }) _attachError.value = AUDIO_UNAVAILABLE
            } catch (error: Exception) {
                _attachError.value = error.message ?: AUDIO_UNAVAILABLE
            }
        }
        viewModelScope.launch { upNextQueue.sync() }
        // Download-while-streaming: when the file lands for the episode we're
        // streaming, hot-swap the player to it at the same position.
        viewModelScope.launch {
            currentEpisode.collect { episode ->
                val playing = controller.nowPlaying.value ?: return@collect
                if (episode?.uuid == playing.episodeUuid &&
                    episode.filePath != null &&
                    !playing.fromDownload
                ) {
                    controller.refreshQueueInPlayer()
                }
            }
        }
    }

    fun downloadCurrent() {
        controller.nowPlaying.value?.let { downloadManager.enqueue(it.episodeUuid) }
    }

    fun downloadQueued(episodeUuid: String) = downloadManager.enqueue(episodeUuid)

    /** Start the synced queue head (e.g. an episode begun on the web). */
    fun resumeQueueHead() {
        viewModelScope.launch { controller.playFromQueue() }
    }

    fun removeFromQueue(episodeUuid: String) {
        viewModelScope.launch {
            upNextQueue.remove(episodeUuid)
            upNextQueue.sync()
        }
    }

    private val _clearArmed = MutableStateFlow(false)

    /** True for a few seconds after the first tap on CLEAR; a second tap clears. */
    val clearArmed = _clearArmed.asStateFlow()
    private var disarmClear: Job? = null

    fun tapClear() {
        disarmClear?.cancel()
        if (_clearArmed.value) {
            _clearArmed.value = false
            viewModelScope.launch {
                upNextQueue.clearUpcoming()
                upNextQueue.sync()
            }
        } else {
            _clearArmed.value = true
            disarmClear = viewModelScope.launch {
                delay(CLEAR_CONFIRM_MS)
                _clearArmed.value = false
            }
        }
    }

    fun moveToTop(episodeUuid: String) {
        viewModelScope.launch {
            upNextQueue.moveToTop(episodeUuid)
            upNextQueue.sync()
        }
    }

    fun togglePlayPause() = controller.togglePlayPause()
    fun skipBack() = controller.skipBack()
    fun skipForward() = controller.skipForward()
    fun cycleSpeed() = controller.cycleSpeed()

    val sleepTimer = controller.sleepTimer

    fun sleepLabel() = controller.sleepLabel()

    fun cycleSleepTimer() = controller.cycleSleepTimer()
}

class PlayerScreen(
    sealedActivity: SealedLightActivity,
) : LightScreen<Unit, PlayerViewModel>(sealedActivity) {

    private val sealed = sealedActivity

    override val viewModelClass: Class<PlayerViewModel>
        get() = PlayerViewModel::class.java

    override fun createViewModel() = PlayerViewModel(
        controller = AppGraph.playbackController(lightContext),
        library = AppGraph.libraryRepository(lightContext),
        upNextQueue = AppGraph.upNextQueue(lightContext),
        downloadManager = AppGraph.downloadManager(lightContext),
        audio = DefaultLightAudio(sealed),
    )

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val nowPlaying by viewModel.nowPlaying.collectAsState()
        val positionMs by viewModel.positionMs.collectAsState()
        val durationMs by viewModel.durationMs.collectAsState()
        val playing by viewModel.isPlaying.collectAsState()
        val preparing by viewModel.isPreparing.collectAsState()
        val speed by viewModel.speed.collectAsState()
        val playbackError by viewModel.playbackError.collectAsState()
        val attachError by viewModel.attachError.collectAsState()
        val queue by viewModel.queue.collectAsState()
        val clearArmed by viewModel.clearArmed.collectAsState()
        val queueHeadEpisode by viewModel.queueHeadEpisode.collectAsState()
        val sleepTimer by viewModel.sleepTimer.collectAsState()
        var sleepLabel by remember { mutableStateOf(viewModel.sleepLabel()) }
        // The countdown only needs redrawing while it's on screen.
        LaunchedEffect(sleepTimer) {
            while (true) {
                sleepLabel = viewModel.sleepLabel()
                if (sleepTimer !is SleepTimer.Timed) break
                delay(1_000)
            }
        }
        val currentEpisode by viewModel.currentEpisode.collectAsState()

        LightTheme(colors = themeColors) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .swipeBack { goBack(null) }
                    .background(LightThemeTokens.colors.background),
            ) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(
                        icon = LightIcons.BACK,
                        onClick = { goBack(null) },
                    ),
                    center = LightTopBarCenter.Text("Now Playing"),
                    rightButton = null,
                    modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                )

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 1f.gridUnitsAsDp()),
                ) {
                    val head = queue.firstOrNull()
                    // An actively playing local session is the truth; otherwise
                    // the synced queue head is (it may have moved on another
                    // device while we were paused or away).
                    val localIsCurrent = nowPlaying != null &&
                        (playing || nowPlaying?.episodeUuid == head?.episodeUuid || head == null)
                    when {
                        localIsCurrent -> {
                            LightText(
                                text = nowPlaying?.episodeTitle.orEmpty(),
                                variant = LightTextVariant.Heading,
                                maxLines = 3,
                            )
                            LightText(
                                text = nowPlaying?.podcastTitle.orEmpty(),
                                variant = LightTextVariant.Copy,
                                lighten = true,
                                modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp()),
                            )
                        }
                        head != null -> {
                            // Synced current episode from another device, not
                            // yet started here. Play resumes it.
                            LightText(
                                text = head.title,
                                variant = LightTextVariant.Heading,
                                maxLines = 3,
                            )
                            LightText(
                                text = "Synced from your other devices. Press play to resume.",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp()),
                            )
                        }
                        else -> LightText(
                            text = "Nothing playing. Pick an episode from a podcast.",
                            variant = LightTextVariant.Copy,
                            lighten = true,
                        )
                    }

                    UpNextSection(
                        upcoming = queue.drop(1),
                        clearArmed = clearArmed,
                        onClear = viewModel::tapClear,
                        onRemove = viewModel::removeFromQueue,
                        onMoveToTop = viewModel::moveToTop,
                        onDownload = viewModel::downloadQueued,
                    )

                    Spacer(modifier = Modifier.weight(1f))

                    attachError?.let {
                        LightText(text = it, variant = LightTextVariant.Detail)
                    }
                    playbackError?.let {
                        LightText(
                            text = "Playback problem (${it.kind}). Try again.",
                            variant = LightTextVariant.Detail,
                        )
                    }
                    TunnelPlayerNote(com.jomurgel.pocketcasts.TunnelcastsGraph.tunnelShows(lightContext), nowPlaying) // Tunnelcasts

                    if (nowPlaying != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 0.25f.gridUnitsAsDp()),
                        ) {
                            LightText(
                                text = playbackStatusLine(nowPlaying, playing, preparing).orEmpty(),
                                variant = LightTextVariant.Fine,
                                lighten = true,
                                modifier = Modifier.weight(1f),
                            )
                            when {
                                currentEpisode?.downloadState == DownloadState.QUEUED ||
                                    currentEpisode?.downloadState == DownloadState.DOWNLOADING ->
                                    LightText(
                                        text = "SAVING ${currentEpisode?.downloadProgress ?: 0}%",
                                        variant = LightTextVariant.Fine,
                                        lighten = true,
                                    )
                                currentEpisode != null && currentEpisode?.filePath == null ->
                                    LightText(
                                        text = "DOWNLOAD",
                                        variant = LightTextVariant.Fine,
                                        modifier = Modifier.lightClickable { viewModel.downloadCurrent() },
                                    )
                            }
                        }
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        LightText(
                            text = sleepLabel,
                            variant = LightTextVariant.Fine,
                            lighten = sleepTimer == SleepTimer.Off,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .wrapContentHeight()
                                .lightClickable { viewModel.cycleSleepTimer() },
                        )
                    }

                    // Nothing loaded yet: show where the synced episode was left off.
                    val idleHead = queueHeadEpisode.takeIf { nowPlaying == null }
                    val clockPositionMs = idleHead?.let { it.positionSec * 1000 } ?: positionMs
                    val clockDurationMs = shownDurationMs(durationMs, currentEpisode ?: idleHead)
                    Row(modifier = Modifier.fillMaxWidth()) {
                        LightText(
                            text = "${formatClock(clockPositionMs)} / ${formatClock(clockDurationMs)}",
                            variant = LightTextVariant.Fine,
                            monospace = true,
                            modifier = Modifier.weight(1f),
                        )
                        LightText(
                            text = "SPEED ${formatSpeed(speed)}",
                            variant = LightTextVariant.Fine,
                            align = TextAlign.End,
                            modifier = Modifier
                                .weight(1f)
                                .lightClickable { viewModel.cycleSpeed() },
                        )
                    }
                }

                LightBottomBar(
                    items = listOf(
                        LightBarButton.LightIcon(
                            LightIcons.SKIP_BACKWARD_FIFTEEN,
                            viewModel::skipBack,
                            contentDescription = "Back 15 seconds",
                        ),
                        LightBarButton.LightIcon(
                            if (playing) LightIcons.PAUSE else LightIcons.PLAY,
                            onClick = {
                                val head = queue.firstOrNull()
                                val localIsCurrent = nowPlaying != null &&
                                    (playing || nowPlaying?.episodeUuid == head?.episodeUuid || head == null)
                                if (localIsCurrent) {
                                    viewModel.togglePlayPause()
                                } else if (head != null) {
                                    // Head changed elsewhere: start it fresh.
                                    viewModel.resumeQueueHead()
                                } else {
                                    viewModel.togglePlayPause()
                                }
                            },
                            contentDescription = if (playing) "Pause" else "Play",
                        ),
                        LightBarButton.LightIcon(
                            LightIcons.SKIP_FORWARD_FIFTEEN,
                            viewModel::skipForward,
                            contentDescription = "Forward 15 seconds",
                        ),
                    ),
                )
            }
        }
    }
}

@Composable
private fun UpNextSection(
    upcoming: List<QueueItem>,
    clearArmed: Boolean,
    onClear: () -> Unit,
    onRemove: (String) -> Unit,
    onMoveToTop: (String) -> Unit,
    onDownload: (String) -> Unit,
) {
    if (upcoming.isEmpty()) return
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 0.5f.gridUnitsAsDp()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LightText(
            text = "UP NEXT (${upcoming.size})",
            variant = LightTextVariant.Detail,
            lighten = true,
            modifier = Modifier.weight(1f),
        )
        // Two taps, so a stray one can't empty the queue. Tall enough for a
        // thumb without its touch area being stretched into the row below.
        LightText(
            text = if (clearArmed) "TAP AGAIN TO CLEAR" else "CLEAR",
            variant = LightTextVariant.Detail,
            lighten = !clearArmed,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .wrapContentHeight()
                .lightClickable(onClick = onClear),
        )
    }
    upcoming.take(5).forEach { item ->
        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 0.25f.gridUnitsAsDp())) {
            LightText(
                text = item.title,
                variant = LightTextVariant.Copy,
                maxLines = 1,
            )
            Row {
                LightText(
                    text = "TOP",
                    variant = LightTextVariant.Superfine,
                    lighten = true,
                    modifier = Modifier
                        .lightClickable { onMoveToTop(item.episodeUuid) }
                        .padding(end = 1f.gridUnitsAsDp()),
                )
                LightText(
                    text = "REMOVE",
                    variant = LightTextVariant.Superfine,
                    lighten = true,
                    modifier = Modifier
                        .lightClickable { onRemove(item.episodeUuid) }
                        .padding(end = 1f.gridUnitsAsDp()),
                )
                LightText(
                    text = "DOWNLOAD",
                    variant = LightTextVariant.Superfine,
                    lighten = true,
                    modifier = Modifier.lightClickable { onDownload(item.episodeUuid) },
                )
            }
        }
    }
    if (upcoming.size > 5) {
        LightText(
            text = "+${upcoming.size - 5} more",
            variant = LightTextVariant.Fine,
            lighten = true,
        )
    }
}

/** One-line answer to "is anything happening?" and "where is this from?". */
internal fun playbackStatusLine(
    nowPlaying: NowPlaying?,
    playing: Boolean,
    preparing: Boolean,
): String? = when {
    nowPlaying == null -> null
    preparing && !playing -> "LOADING…"
    playing && nowPlaying.fromDownload -> "PLAYING FROM DOWNLOAD"
    playing -> "STREAMING"
    else -> null
}

internal fun formatClock(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val hours = totalSec / 3600
    val minutes = (totalSec % 3600) / 60
    val seconds = totalSec % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%d:%02d".format(minutes, seconds)
    }
}

internal fun formatSpeed(speed: Float): String =
    if (speed == speed.toLong().toFloat()) "${speed.toLong()}x" else "${speed}x"

private const val CLEAR_CONFIRM_MS = 3_000L

/** The player only knows the length once the audio loads; until then, the listed one. */
internal fun shownDurationMs(playerDurationMs: Long, episode: EpisodeEntity?): Long =
    playerDurationMs.takeIf { it > 0 } ?: ((episode?.durationSec ?: 0) * 1000)
