package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.viewModelScope
import com.jomurgel.pocketcasts.AppGraph
import com.jomurgel.pocketcasts.data.DownloadManager
import com.jomurgel.pocketcasts.data.EpisodeStateRepository
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.jomurgel.pocketcasts.data.artwork.ArtworkRepository
import com.jomurgel.pocketcasts.data.artwork.CoverSize
import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.isDownloaded
import com.jomurgel.pocketcasts.playback.AUDIO_UNAVAILABLE
import com.jomurgel.pocketcasts.playback.NowPlaying
import com.jomurgel.pocketcasts.playback.PlaybackController
import com.jomurgel.pocketcasts.playback.PlayerHandle
import com.jomurgel.pocketcasts.playback.SleepChoice
import com.jomurgel.pocketcasts.playback.SleepTimer
import com.jomurgel.pocketcasts.playback.tunnelWontStream
import com.jomurgel.pocketcasts.ui.components.BarAction
import com.jomurgel.pocketcasts.ui.components.BottomSheet
import com.jomurgel.pocketcasts.ui.components.CoverImage
import com.jomurgel.pocketcasts.ui.components.FullScreenPanel
import com.jomurgel.pocketcasts.ui.components.MenuRow
import com.jomurgel.pocketcasts.ui.components.OverlayState
import com.jomurgel.pocketcasts.ui.components.SeekBar
import com.jomurgel.pocketcasts.ui.components.SlowIcon
import com.jomurgel.pocketcasts.ui.components.SlowIcons
import com.jomurgel.pocketcasts.ui.components.TopBar
import com.jomurgel.pocketcasts.ui.theme.SlowStyle
import com.jomurgel.pocketcasts.ui.theme.SlowText
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class PlayerPanel { SLEEP, MORE }

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModel(
    private val controller: PlaybackController,
    private val library: LibraryRepository,
    private val upNextQueue: UpNextQueue,
    private val downloadManager: DownloadManager,
    private val stateRepository: EpisodeStateRepository,
    private val gate: StreamGate,
    libraryPrefs: LibraryPrefs,
    val artwork: ArtworkRepository,
    newHandle: () -> PlayerHandle,
) : LightViewModel<Unit>() {

    val showArtwork: StateFlow<Boolean> = libraryPrefs.showArtwork
        .stateIn(viewModelScope, WhileShown, false)

    val nowPlaying = controller.nowPlaying
    val isPreparing = controller.isPreparing
    val queue = upNextQueue.queue
    val positionMs: StateFlow<Long> = controller.shownPositionMs
        .stateIn(viewModelScope, WhileShown, controller.positionMs.value)
    val durationMs = controller.durationMs
    val isPlaying = controller.isPlaying
    val speed = controller.speed
    val playbackError = controller.error
    val sleepTimer = controller.sleepTimer

    val panel = OverlayState<PlayerPanel>()

    override fun onBackPressed(): Boolean = panel.close()

    /** The current episode's live row: drives the download state and the menu. */
    val currentEpisode: StateFlow<EpisodeEntity?> = controller.nowPlaying
        .flatMapLatest { playing ->
            if (playing == null) flowOf(null) else library.observeEpisode(playing.episodeUuid)
        }
        .stateIn(viewModelScope, WhileShown, null)

    /** Up Next's first episode, for the screen before anything is loaded here. */
    val queueHeadEpisode: StateFlow<EpisodeEntity?> = upNextQueue.queue
        .map { it.firstOrNull()?.episodeUuid }
        .distinctUntilChanged()
        .flatMapLatest { uuid -> if (uuid == null) flowOf(null) else library.observeEpisode(uuid) }
        .stateIn(viewModelScope, WhileShown, null)

    /** The head's show, which the queue item alone doesn't name. */
    val queueHeadShow: StateFlow<String> = upNextQueue.queue
        .map { it.firstOrNull()?.podcastUuid }
        .distinctUntilChanged()
        .map { uuid -> uuid?.let { library.podcastTitle(it) }.orEmpty() }
        .stateIn(viewModelScope, WhileShown, "")

    private val _attachError = MutableStateFlow<String?>(null)
    val attachError = _attachError.asStateFlow()

    init {
        // Connect to the live session (or a fresh player for the queue head).
        // Starting an episode is PLAY's job, not this screen's.
        viewModelScope.launch {
            try {
                if (!controller.attach(newHandle)) _attachError.value = AUDIO_UNAVAILABLE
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
                if (episode?.uuid == playing.episodeUuid && episode.filePath != null && !playing.fromDownload) {
                    controller.refreshQueueInPlayer()
                }
            }
        }
    }

    /**
     * Pause, resume what's loaded, or start the synced head when another
     * device has moved on from what's loaded here. Starting goes through the
     * mobile data prompt; pausing never does.
     */
    fun playPause(localIsCurrent: Boolean) {
        if (controller.isPlaying.value || controller.isPreparing.value) {
            controller.togglePlayPause()
            return
        }
        val head = upNextQueue.queue.value.firstOrNull()
        val episode = if (localIsCurrent) currentEpisode.value else queueHeadEpisode.value
        viewModelScope.launch {
            gate.guard(episode?.isDownloaded == true || controller.tunnelWontStream(episode)) { // Tunnelcasts: the player's tunnel note says why it can't play
                if (localIsCurrent || head == null) controller.togglePlayPause() else controller.playFromQueue()
            }
        }
    }

    fun seekTo(fraction: Float, durationMs: Long) {
        if (durationMs > 0) controller.seekTo((fraction * durationMs).toLong())
    }

    fun skipBack() = controller.skipBack()
    fun skipForward() = controller.skipForward()
    fun cycleSpeed() = controller.cycleSpeed()

    fun sleepLabel() = controller.sleepLabel()

    fun chooseSleep(choice: SleepChoice) {
        panel.close()
        controller.chooseSleepTimer(choice)
    }

    fun toggleStarred() {
        panel.close()
        val episode = currentEpisode.value ?: return
        viewModelScope.launch { stateRepository.setStarred(episode.uuid, episode.podcastUuid, !episode.starred) }
    }

    fun toggleArchived() {
        panel.close()
        val episode = currentEpisode.value ?: return
        viewModelScope.launch { stateRepository.setArchived(episode.uuid, episode.podcastUuid, !episode.isArchived) }
    }

    fun download() {
        panel.close()
        controller.nowPlaying.value?.let { downloadManager.enqueue(it.episodeUuid) }
    }

    fun deleteDownload() {
        panel.close()
        val uuid = controller.nowPlaying.value?.episodeUuid ?: return
        viewModelScope.launch { downloadManager.delete(uuid) }
    }
}

class PlayerScreen(sealedActivity: SealedLightActivity) : SlowcastScreen<PlayerViewModel>(sealedActivity) {

    override val viewModelClass: Class<PlayerViewModel>
        get() = PlayerViewModel::class.java

    override fun createViewModel() = PlayerViewModel(
        controller = AppGraph.playbackController(lightContext),
        library = AppGraph.libraryRepository(lightContext),
        upNextQueue = AppGraph.upNextQueue(lightContext),
        downloadManager = AppGraph.downloadManager(lightContext),
        stateRepository = AppGraph.episodeStateRepository(lightContext),
        gate = AppGraph.streamGate(lightContext),
        libraryPrefs = AppGraph.libraryPrefs(lightContext),
        artwork = AppGraph.artwork(lightContext),
        newHandle = ::newPlayerHandle,
    )

    @Composable
    override fun Content() {
        val nowPlaying by viewModel.nowPlaying.collectAsState()
        val positionMs by viewModel.positionMs.collectAsState()
        val durationMs by viewModel.durationMs.collectAsState()
        val playing by viewModel.isPlaying.collectAsState()
        val preparing by viewModel.isPreparing.collectAsState()
        val speed by viewModel.speed.collectAsState()
        val playbackError by viewModel.playbackError.collectAsState()
        val attachError by viewModel.attachError.collectAsState()
        val queue by viewModel.queue.collectAsState()
        val queueHeadEpisode by viewModel.queueHeadEpisode.collectAsState()
        val queueHeadShow by viewModel.queueHeadShow.collectAsState()
        val currentEpisode by viewModel.currentEpisode.collectAsState()
        val sleepTimer by viewModel.sleepTimer.collectAsState()
        val panel by viewModel.panel.open.collectAsState()
        val showArtwork by viewModel.showArtwork.collectAsState()
        var scrubbing by remember { mutableStateOf<Float?>(null) }

        // The countdown only needs redrawing while it runs.
        var sleepLabel by remember { mutableStateOf(viewModel.sleepLabel()) }
        LaunchedEffect(sleepTimer) {
            while (true) {
                sleepLabel = viewModel.sleepLabel()
                if (sleepTimer !is SleepTimer.Timed) break
                delay(1_000)
            }
        }

        val head = queue.firstOrNull()
        // An actively playing local session is the truth; otherwise the synced
        // queue head is (it may have moved on another device while we were
        // paused or away).
        val localIsCurrent = nowPlaying != null &&
            (playing || nowPlaying?.episodeUuid == head?.episodeUuid || head == null)
        val shown: Shown? = when {
            localIsCurrent -> nowPlaying?.let { Shown(it.episodeTitle, it.podcastUuid, it.podcastTitle, currentEpisode) }
            head != null -> Shown(head.title, head.podcastUuid, queueHeadShow, queueHeadEpisode, synced = true)
            else -> null
        }
        // The player's length is the loaded episode's; a synced head from another device has only its listing.
        val playerDurationMs = if (localIsCurrent) durationMs else 0L
        val clockDurationMs = shownDurationMs(playerDurationMs, shown?.episode)
        val clockPositionMs = when {
            scrubbing != null -> (scrubbing!! * clockDurationMs).toLong()
            localIsCurrent -> positionMs
            else -> (shown?.episode?.positionSec ?: 0) * 1000
        }
        val upcoming = (queue.size - 1).coerceAtLeast(0)

        Frame(
            showMiniPlayer = false,
            topBar = {
                TopBar(
                    title = "Now Playing",
                    left = BarAction.Icon(SlowIcons.CLOSE_DOWN, "Close player") { goBack(null) },
                    right = BarAction.Icon(
                        icon = SlowIcons.QUEUE,
                        label = "Up Next, $upcoming episodes",
                        badge = upcoming.takeIf { it > 0 }?.toString(),
                    ) { navigateTo(screenFactory = { UpNextScreen(it) }) },
                )
            },
            overlay = {
                when (panel) {
                    PlayerPanel.SLEEP -> SleepSheet(sleepTimer, sleepLabel, shown?.episode, clockPositionMs, playerDurationMs)
                    PlayerPanel.MORE -> MorePanel(currentEpisode.takeIf { localIsCurrent })
                    null -> Unit
                }
            },
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(start = 96.lp3Dp(), end = 96.lp3Dp(), top = 64.lp3Dp(), bottom = 16.lp3Dp()),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Info(shown = shown, showArtwork = showArtwork)
                val status = attachError
                    ?: playbackError?.let { "Playback problem (${it.kind}). Try again." }
                    ?: "Synced. Press play to resume.".takeIf { shown?.synced == true }
                    ?: playbackStatusLine(nowPlaying.takeIf { localIsCurrent }, playing, preparing)
                Column {
                    SeekBar(
                        fraction = if (clockDurationMs > 0) clockPositionMs.toFloat() / clockDurationMs else 0f,
                        onSeek = { viewModel.seekTo(it, clockDurationMs) },
                        onScrub = { scrubbing = it },
                        enabled = localIsCurrent && clockDurationMs > 0,
                    )
                    // What playback is doing sits between the times, out of the way of the stack above.
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.lp3Dp())) {
                        SlowText(formatClock(clockPositionMs), SlowStyle.META, secondary = true, modifier = Modifier.alignByBaseline())
                        SlowText(
                            text = status.orEmpty(),
                            style = SlowStyle.META,
                            secondary = true,
                            maxLines = 2,
                            align = TextAlign.Center,
                            modifier = Modifier.weight(1f).alignByBaseline(),
                        )
                        SlowText(
                            text = "−${formatClock((clockDurationMs - clockPositionMs).coerceAtLeast(0))}",
                            style = SlowStyle.META,
                            secondary = true,
                            modifier = Modifier.alignByBaseline(),
                        )
                    }
                    TunnelPlayerNote(com.jomurgel.pocketcasts.TunnelcastsGraph.tunnelShows(lightContext), nowPlaying) // Tunnelcasts
                }
                Controls(playing = playing || (preparing && localIsCurrent), enabled = shown != null) {
                    viewModel.playPause(localIsCurrent)
                }
            }
            BottomControls(speed, sleepTimer, sleepLabel)
        }
    }

    /** What the screen describes: the loaded episode, or the synced head before it loads. */
    private data class Shown(
        val title: String,
        val podcastUuid: String,
        val show: String,
        val episode: EpisodeEntity?,
        val synced: Boolean = false,
    )

    /** The cover, then the episode and its show, stacked down the middle. */
    @Composable
    private fun Info(shown: Shown?, showArtwork: Boolean) {
        if (shown == null) {
            SlowText(
                text = "Nothing playing. Pick an episode from a podcast.",
                style = SlowStyle.TITLE,
                secondary = true,
                align = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            return
        }
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (showArtwork) {
                CoverImage(
                    viewModel.artwork,
                    shown.podcastUuid,
                    shown.show,
                    CoverSize.LARGE,
                    Modifier.padding(bottom = 32.lp3Dp()).size(280.lp3Dp()),
                )
            }
            SlowText(shown.title, SlowStyle.MENU, maxLines = 2, align = TextAlign.Center)
            if (shown.show.isNotBlank()) {
                SlowText(shown.show, SlowStyle.META, secondary = true, maxLines = 1, align = TextAlign.Center)
            }
        }
    }

    @Composable
    private fun Controls(playing: Boolean, enabled: Boolean, onPlayPause: () -> Unit) {
        val colors = LightThemeTokens.colors
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(40.lp3Dp(), Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SkipButton(SlowIcons.SKIP_BACK_RING, "Skip back 15 seconds", viewModel::skipBack)
            Box(
                modifier = Modifier
                    .size(220.lp3Dp())
                    .background(if (enabled) colors.content else colors.contentSecondary, CircleShape)
                    .lightClickable(enabled = enabled, onClickLabel = if (playing) "Pause" else "Play", role = Role.Button, onClick = onPlayPause),
                contentAlignment = Alignment.Center,
            ) {
                SlowIcon(if (playing) SlowIcons.PAUSE else SlowIcons.PLAY, 100, tint = colors.background)
            }
            SkipButton(SlowIcons.SKIP_FORWARD_RING, "Skip forward 15 seconds", viewModel::skipForward)
        }
    }

    @Composable
    private fun SkipButton(icon: SlowIcons, label: String, onClick: () -> Unit) {
        Box(
            modifier = Modifier
                .size(160.lp3Dp())
                .lightClickable(onClickLabel = label, role = Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            SlowIcon(icon, 112, contentDescription = label)
            // Centred on the ring's middle: the line box trimmed to the glyphs, so it
            // doesn't sit low on the font's descent.
            SlowText("15", SlowStyle.SKIP, maxLines = 1, trimmed = true)
        }
    }

    @Composable
    private fun BottomControls(speed: Float, sleepTimer: SleepTimer, sleepLabel: String) {
        Row(
            modifier = Modifier.fillMaxWidth().height(160.lp3Dp()).padding(horizontal = 120.lp3Dp()),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .height(144.lp3Dp())
                    .widthIn(min = 144.lp3Dp())
                    .lightClickable(onClickLabel = "Playback speed ${formatSpeed(speed)}", role = Role.Button, onClick = viewModel::cycleSpeed),
                contentAlignment = Alignment.Center,
            ) {
                SlowText(formatSpeed(speed), SlowStyle.CONTROL, maxLines = 1)
            }
            Column(
                modifier = Modifier
                    .size(144.lp3Dp())
                    .lightClickable(onClickLabel = "Sleep timer", role = Role.Button) { viewModel.panel.show(PlayerPanel.SLEEP) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                SlowIcon(SlowIcons.SLEEP, if (sleepTimer == SleepTimer.Off) 80 else 64, contentDescription = "Sleep timer")
                if (sleepTimer != SleepTimer.Off) SlowText(sleepLabel, SlowStyle.BADGE, maxLines = 1)
            }
            Box(
                modifier = Modifier
                    .size(144.lp3Dp())
                    .lightClickable(onClickLabel = "More: star, download, archive", role = Role.Button) { viewModel.panel.show(PlayerPanel.MORE) },
                contentAlignment = Alignment.Center,
            ) {
                SlowIcon(SlowIcons.MORE, 80, contentDescription = "More")
            }
        }
    }

    @Composable
    private fun BoxScope.SleepSheet(timer: SleepTimer, label: String, episode: EpisodeEntity?, positionMs: Long, durationMs: Long) {
        BottomSheet(title = "Sleep timer", trailing = label, onDismiss = { viewModel.panel.close() }) {
            SleepChoice.entries.forEach { choice ->
                val note = if (choice == SleepChoice.END_OF_EPISODE) {
                    val left = shownDurationMs(durationMs, episode) - positionMs
                    left.takeIf { it > 0 }?.let { formatDuration(it / 1000).uppercase() }
                } else {
                    null
                }
                SheetRow(choice.label, note, selected = choice.matches(timer)) { viewModel.chooseSleep(choice) }
            }
        }
    }

    @Composable
    private fun SheetRow(label: String, note: String?, selected: Boolean, onClick: () -> Unit) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(144.lp3Dp())
                .lightClickable(role = Role.RadioButton, onClick = onClick)
                .padding(start = 40.lp3Dp(), end = 80.lp3Dp()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(24.lp3Dp()),
        ) {
            SlowText(label, SlowStyle.TITLE, maxLines = 1, modifier = Modifier.weight(1f))
            note?.let { SlowText(it, SlowStyle.META, secondary = true, maxLines = 1) }
            if (selected) SlowIcon(SlowIcons.CHECK, 56, contentDescription = "Selected")
        }
    }

    @Composable
    private fun MorePanel(episode: EpisodeEntity?) {
        FullScreenPanel(title = "Episode", onClose = { viewModel.panel.close() }) {
            if (episode == null) {
                SlowText(
                    text = "This episode isn't in your library, so there's nothing to change here.",
                    style = SlowStyle.TITLE,
                    secondary = true,
                    modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp()),
                )
                return@FullScreenPanel
            }
            MenuRow(if (episode.starred) "Unstar" else "Star", viewModel::toggleStarred)
            when (episode.downloadState) {
                DownloadState.QUEUED, DownloadState.DOWNLOADING ->
                    MenuRow("Downloading ${episode.downloadProgress}%", onClick = {}, enabled = false)
                DownloadState.DONE -> MenuRow("Remove download", viewModel::deleteDownload)
                DownloadState.FAILED -> MenuRow("Retry download", viewModel::download)
                else -> MenuRow("Download", viewModel::download)
            }
            MenuRow(if (episode.isArchived) "Unarchive" else "Archive", viewModel::toggleArchived)
        }
    }
}

/** One-line answer to "is anything happening?" and "where is this from?". */
internal fun playbackStatusLine(nowPlaying: NowPlaying?, playing: Boolean, preparing: Boolean): String? = when {
    nowPlaying == null -> null
    preparing && !playing -> "Loading…"
    playing && nowPlaying.fromDownload -> "Playing from download"
    playing -> "Streaming"
    else -> null
}

internal fun formatClock(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val hours = totalSec / 3600
    val minutes = (totalSec % 3600) / 60
    val seconds = totalSec % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%d:%02d".format(minutes, seconds)
}

/** The player only knows the length once the audio loads; until then, the listed one. */
internal fun shownDurationMs(playerDurationMs: Long, episode: EpisodeEntity?): Long =
    playerDurationMs.takeIf { it > 0 } ?: ((episode?.durationSec ?: 0) * 1000)
