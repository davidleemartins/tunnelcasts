package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.lifecycle.viewModelScope
import com.jomurgel.pocketcasts.AppGraph
import com.jomurgel.pocketcasts.data.DownloadManager
import com.jomurgel.pocketcasts.data.EpisodeStateRepository
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.NoteBlock
import com.jomurgel.pocketcasts.data.ShowNotes
import com.jomurgel.pocketcasts.data.ShowNotesRepository
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.jomurgel.pocketcasts.data.artwork.ArtworkRepository
import com.jomurgel.pocketcasts.data.artwork.CoverSize
import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.data.toQueueItem
import com.jomurgel.pocketcasts.playback.PlaybackController
import com.jomurgel.pocketcasts.ui.components.ActionButton
import com.jomurgel.pocketcasts.ui.components.BarAction
import com.jomurgel.pocketcasts.ui.components.CoverImage
import com.jomurgel.pocketcasts.ui.components.FullScreenPanel
import com.jomurgel.pocketcasts.ui.components.MenuRow
import com.jomurgel.pocketcasts.ui.components.OverlayState
import com.jomurgel.pocketcasts.ui.components.ProgressLine
import com.jomurgel.pocketcasts.ui.components.SlowIcons
import com.jomurgel.pocketcasts.ui.components.TopBar
import com.jomurgel.pocketcasts.ui.theme.SlowStyle
import com.jomurgel.pocketcasts.ui.theme.SlowText
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightScrollBarPosition
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightThemeTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Where an episode sits in Up Next. */
enum class QueuePlace { NONE, PLAYING, QUEUED }

/** "Nov 28 · 37m · Downloaded" over the episode's title. */
internal fun episodeHeaderMeta(episode: EpisodeEntity): String = listOfNotNull(
    shortDate(episode.publishedAt),
    episode.durationSec.takeIf { it > 0 }?.let(::formatDuration),
    when (episode.downloadState) {
        DownloadState.QUEUED -> "Download queued"
        DownloadState.DOWNLOADING -> "Downloading ${episode.downloadProgress}%"
        DownloadState.DONE -> "Downloaded"
        DownloadState.FAILED -> "Download failed"
        else -> null
    },
).joinToString(" · ")

enum class EpisodeMenu { MORE }

class EpisodeViewModel(
    private val library: LibraryRepository,
    private val upNextQueue: UpNextQueue,
    private val downloadManager: DownloadManager,
    private val stateRepository: EpisodeStateRepository,
    private val controller: PlaybackController,
    showNotes: ShowNotesRepository,
    playControl: (CoroutineScope) -> PlayControl,
    libraryPrefs: LibraryPrefs,
    val artwork: ArtworkRepository,
    private val episodeUuid: String,
) : LightViewModel<Unit>() {

    val showArtwork: StateFlow<Boolean> = libraryPrefs.showArtwork
        .stateIn(viewModelScope, WhileShown, false)

    val play = playControl(viewModelScope)

    val menu = OverlayState<EpisodeMenu>()

    override fun onBackPressed(): Boolean = menu.close()

    val episode: StateFlow<EpisodeEntity?> = library.observeEpisode(episodeUuid)
        .stateIn(viewModelScope, WhileShown, null)

    val show: StateFlow<String> = flow { emit(library.episode(episodeUuid)?.podcastUuid) }
        .map { uuid -> uuid?.let { library.podcastTitle(it) }.orEmpty() }
        .stateIn(viewModelScope, WhileShown, "")

    val queuePlace: StateFlow<QueuePlace> = upNextQueue.queue
        .map { queue ->
            when (queue.indexOfFirst { it.episodeUuid == episodeUuid }) {
                -1 -> QueuePlace.NONE
                0 -> QueuePlace.PLAYING
                else -> QueuePlace.QUEUED
            }
        }
        .stateIn(viewModelScope, WhileShown, QueuePlace.NONE)

    val notes: StateFlow<ShowNotes> = showNotes.notes(episodeUuid)
        .stateIn(viewModelScope, WhileShown, ShowNotes.Loading)

    private val _status = MutableStateFlow<String?>(null)

    /** What the last tap did, when it isn't visible otherwise. It goes after a few seconds. */
    val status = _status.asStateFlow()
    private var statusJob: Job? = null

    private fun say(message: String) {
        statusJob?.cancel()
        _status.value = message
        statusJob = viewModelScope.launch {
            delay(STATUS_SHOWN_MS)
            _status.value = null
        }
    }

    /** UP NEXT adds the episode to the end of the queue, or takes it out. The one playing stays put. */
    fun toggleQueued() {
        val current = episode.value ?: return
        viewModelScope.launch {
            when (queuePlace.value) {
                QueuePlace.PLAYING -> return@launch
                QueuePlace.QUEUED -> upNextQueue.remove(current.uuid)
                QueuePlace.NONE -> upNextQueue.playLast(current.toQueueItem())
            }
            upNextQueue.sync()
        }
    }

    fun playNext() {
        menu.close()
        val current = episode.value ?: return
        viewModelScope.launch {
            upNextQueue.playNext(current.toQueueItem())
            say("Playing next")
            upNextQueue.sync()
        }
    }

    fun togglePlayed() {
        val current = episode.value ?: return
        viewModelScope.launch {
            if (current.playStatus == PlayStatus.COMPLETE) controller.markUnplayed(current) else controller.markPlayed(current)
        }
    }

    fun toggleStarred() {
        val current = episode.value ?: return
        viewModelScope.launch { stateRepository.setStarred(current.uuid, current.podcastUuid, !current.starred) }
    }

    fun toggleArchived() {
        menu.close()
        val current = episode.value ?: return
        viewModelScope.launch { stateRepository.setArchived(current.uuid, current.podcastUuid, !current.isArchived) }
    }

    fun download() {
        menu.close()
        downloadManager.enqueue(episodeUuid)
    }

    fun deleteDownload() {
        menu.close()
        viewModelScope.launch { downloadManager.delete(episodeUuid) }
    }
}

class EpisodeScreen(
    sealedActivity: SealedLightActivity,
    private val episodeUuid: String,
) : SlowcastScreen<EpisodeViewModel>(sealedActivity) {

    override val viewModelClass: Class<EpisodeViewModel>
        get() = EpisodeViewModel::class.java

    override fun createViewModel() = EpisodeViewModel(
        library = AppGraph.libraryRepository(lightContext),
        upNextQueue = AppGraph.upNextQueue(lightContext),
        downloadManager = AppGraph.downloadManager(lightContext),
        stateRepository = AppGraph.episodeStateRepository(lightContext),
        controller = AppGraph.playbackController(lightContext),
        showNotes = AppGraph.showNotes(lightContext),
        playControl = { AppGraph.playControl(lightContext, it) },
        libraryPrefs = AppGraph.libraryPrefs(lightContext),
        artwork = AppGraph.artwork(lightContext),
        episodeUuid = episodeUuid,
    )

    @Composable
    override fun Content() {
        val episode by viewModel.episode.collectAsState()
        val show by viewModel.show.collectAsState()
        val queuePlace by viewModel.queuePlace.collectAsState()
        val notes by viewModel.notes.collectAsState()
        val status by viewModel.status.collectAsState()
        val failure by viewModel.play.failure.collectAsState()
        val playingUuid by viewModel.play.playingUuid.collectAsState()
        val menu by viewModel.menu.open.collectAsState()
        val showArtwork by viewModel.showArtwork.collectAsState()

        LaunchedEffect(Unit) { viewModel.play.openPlayer.collect { openPlayer() } }

        val current = episode
        Frame(
            // The episode's own buttons play and pause it; the comps leave the bar off here.
            showMiniPlayer = false,
            topBar = {
                TopBar(
                    title = "Episode",
                    left = BarAction.Icon(SlowIcons.BACK, "Back") { goBack(null) },
                    right = if (current == null) null else BarAction.Icon(SlowIcons.MORE, "More: download, archive") {
                        viewModel.menu.show(EpisodeMenu.MORE)
                    },
                )
            },
            overlay = {
                if (menu == EpisodeMenu.MORE && current != null) MorePanel(current, queuePlace)
            },
        ) {
            if (current == null) {
                SlowText(
                    text = "This episode isn't in your library.",
                    style = SlowStyle.TITLE,
                    secondary = true,
                    modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp()),
                )
                return@Frame
            }
            LightScrollView(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                scrollBarPosition = LightScrollBarPosition.Inside,
            ) {
                Header(current, show, showArtwork)
                Buttons(current, show, queuePlace, playing = playingUuid == current.uuid)
                (failure ?: status)?.let {
                    SlowText(
                        text = it,
                        style = SlowStyle.META,
                        secondary = true,
                        modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp(), top = 20.lp3Dp()),
                    )
                }
                TunnelEpisodeNote(com.jomurgel.pocketcasts.TunnelcastsGraph.tunnelShows(lightContext), current, AppGraph.downloadManager(lightContext)) // Tunnelcasts
                Notes(notes)
            }
        }
    }

    @Composable
    private fun Header(episode: EpisodeEntity, show: String, showArtwork: Boolean) {
        // The space on top keeps the cover's ring, drawn outside it, clear of the scroll view's edge.
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 80.lp3Dp()).padding(top = 24.lp3Dp()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (showArtwork) {
                CoverImage(
                    viewModel.artwork,
                    episode.podcastUuid,
                    show,
                    CoverSize.SMALL,
                    Modifier.padding(bottom = 32.lp3Dp()).size(240.lp3Dp()),
                )
            }
            SlowText(episodeHeaderMeta(episode), SlowStyle.META, secondary = true, maxLines = 1, align = TextAlign.Center)
            SlowText(episode.title, SlowStyle.MENU, maxLines = 3, align = TextAlign.Center)
            if (show.isNotBlank()) SlowText(show, SlowStyle.META, secondary = true, maxLines = 1, align = TextAlign.Center)
            if (episode.playStatus == PlayStatus.IN_PROGRESS && episode.durationSec > 0) {
                Row(
                    modifier = Modifier.padding(top = 20.lp3Dp()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(20.lp3Dp()),
                ) {
                    ProgressLine(episode.positionSec.toFloat() / episode.durationSec, Modifier.width(280.lp3Dp()))
                    SlowText("${formatDuration(timeLeftSec(episode))} left", SlowStyle.CAPTION, secondary = true, maxLines = 1)
                }
            }
        }
    }

    @Composable
    private fun Buttons(episode: EpisodeEntity, show: String, queuePlace: QueuePlace, playing: Boolean) {
        val played = episode.playStatus == PlayStatus.COMPLETE
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 40.lp3Dp(), end = 80.lp3Dp(), top = 40.lp3Dp()),
            horizontalArrangement = Arrangement.spacedBy(20.lp3Dp()),
        ) {
            val button = Modifier.weight(1f)
            ActionButton(
                label = when {
                    playing -> "PAUSE"
                    episode.playStatus == PlayStatus.IN_PROGRESS -> "RESUME"
                    else -> "PLAY"
                },
                icon = if (playing) SlowIcons.PAUSE else SlowIcons.PLAY_WIDE,
                onClick = { viewModel.play.play(episode, show, ::newPlayerHandle) },
                modifier = button,
                filled = true,
            )
            ActionButton(
                label = when (queuePlace) {
                    QueuePlace.NONE -> "UP NEXT"
                    QueuePlace.QUEUED -> "QUEUED"
                    QueuePlace.PLAYING -> "PLAYING"
                },
                icon = if (queuePlace == QueuePlace.NONE) SlowIcons.QUEUE_ADD else SlowIcons.QUEUE,
                onClick = viewModel::toggleQueued,
                modifier = button,
                filled = queuePlace != QueuePlace.NONE,
            )
            ActionButton(
                label = "PLAYED",
                icon = SlowIcons.PLAYED,
                onClick = viewModel::togglePlayed,
                modifier = button,
                filled = played,
            )
            ActionButton(
                label = if (episode.starred) "STARRED" else "STAR",
                icon = SlowIcons.STAR,
                onClick = viewModel::toggleStarred,
                modifier = button,
                filled = episode.starred,
            )
        }
    }

    @Composable
    private fun Notes(notes: ShowNotes) {
        val rule = LightThemeTokens.colors.contentSecondary
        Column(Modifier.fillMaxWidth().padding(start = 40.lp3Dp(), end = 80.lp3Dp(), top = 48.lp3Dp(), bottom = 40.lp3Dp())) {
            SlowText("SHOW NOTES", SlowStyle.LABEL, secondary = true, modifier = Modifier.padding(bottom = 12.lp3Dp()))
            Box(Modifier.fillMaxWidth().height(3.lp3Dp()).background(rule))
            when (notes) {
                ShowNotes.Loading -> NotesLine("Loading…", secondary = true)
                ShowNotes.None -> NotesLine("No show notes for this episode.", secondary = true)
                ShowNotes.Unavailable -> NotesLine("Show notes aren't available offline.", secondary = true)
                is ShowNotes.Text -> notes.blocks.forEachIndexed { index, block ->
                    val follows = notes.blocks.getOrNull(index - 1)
                    // List items sit close together; everything else gets a paragraph's gap.
                    val top = when {
                        index == 0 -> 24
                        block.marker != null && follows?.marker != null -> 12
                        else -> 32
                    }
                    NoteBlockView(block, top)
                }
            }
        }
    }

    @Composable
    private fun NoteBlockView(block: NoteBlock, top: Int) {
        val text = block.annotated()
        val marker = block.marker
        if (marker == null) {
            SlowText(text, SlowStyle.TITLE, modifier = Modifier.padding(top = top.lp3Dp()))
        } else {
            Row(Modifier.padding(top = top.lp3Dp())) {
                SlowText(marker, SlowStyle.TITLE, maxLines = 1, modifier = Modifier.width(64.lp3Dp()))
                SlowText(text, SlowStyle.TITLE, modifier = Modifier.weight(1f))
            }
        }
    }

    @Composable
    private fun NotesLine(text: String, secondary: Boolean = false, top: Int = 24) {
        SlowText(text, SlowStyle.TITLE, secondary = secondary, modifier = Modifier.padding(top = top.lp3Dp()))
    }

    @Composable
    private fun MorePanel(episode: EpisodeEntity, queuePlace: QueuePlace) {
        FullScreenPanel(title = "Episode", onClose = { viewModel.menu.close() }) {
            when (episode.downloadState) {
                DownloadState.QUEUED, DownloadState.DOWNLOADING ->
                    MenuRow("Downloading ${episode.downloadProgress}%", onClick = {}, enabled = false)
                DownloadState.DONE -> MenuRow("Remove download", viewModel::deleteDownload)
                DownloadState.FAILED -> MenuRow("Retry download", viewModel::download)
                else -> MenuRow("Download", viewModel::download)
            }
            if (queuePlace != QueuePlace.PLAYING) MenuRow("Play next", viewModel::playNext)
            MenuRow(if (episode.isArchived) "Unarchive" else "Archive", viewModel::toggleArchived)
        }
    }
}

private fun NoteBlock.annotated(): AnnotatedString = buildAnnotatedString {
    spans.forEach { span ->
        val style = SpanStyle(
            fontWeight = if (span.bold) FontWeight.Bold else null,
            fontStyle = if (span.italic) FontStyle.Italic else null,
        )
        withStyle(style) { append(span.text) }
    }
}

private const val STATUS_SHOWN_MS = 3_000L
