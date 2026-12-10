package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewModelScope
import com.jomurgel.pocketcasts.AppGraph
import com.jomurgel.pocketcasts.data.DownloadManager
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.playback.PlayNowResult
import com.jomurgel.pocketcasts.playback.PlaybackController
import com.jomurgel.pocketcasts.playback.PlayerHandle
import com.jomurgel.pocketcasts.ui.components.BarAction
import com.jomurgel.pocketcasts.ui.components.EpisodeRow
import com.jomurgel.pocketcasts.ui.components.SlowIcons
import com.jomurgel.pocketcasts.ui.components.SlowList
import com.jomurgel.pocketcasts.ui.components.TopBar
import com.jomurgel.pocketcasts.ui.theme.SlowStyle
import com.jomurgel.pocketcasts.ui.theme.SlowText
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The episode lists Home links to, each across every show. */
enum class EpisodeCollection(val title: String) {
    IN_PROGRESS("In progress"),
    STARRED("Starred"),
    DOWNLOADS("Downloads"),
}

data class CollectionRow(
    val episode: EpisodeEntity,
    val show: String,
    val progress: Float? = null,
    val progressLabel: String? = null,
    val bottomLine: String? = null,
)

data class CollectionUi(val summary: String = "", val rows: List<CollectionRow> = emptyList())

class EpisodeCollectionViewModel(
    private val collection: EpisodeCollection,
    private val library: LibraryRepository,
    private val libraryPrefs: LibraryPrefs,
    private val downloadManager: DownloadManager,
    private val controller: PlaybackController,
) : LightViewModel<Unit>() {

    /** Held here so coming back from an episode returns to the same spot. */
    val listState = LazyListState()

    private val shows: Flow<Map<String, String>> = library.podcasts.map { list -> list.associate { it.uuid to it.title } }

    val ui: StateFlow<CollectionUi> = when (collection) {
        EpisodeCollection.IN_PROGRESS -> combine(library.inProgress, shows) { episodes, titles ->
            CollectionUi(
                summary = inProgressSummary(episodes),
                rows = episodes.map { episode ->
                    CollectionRow(
                        episode = episode,
                        show = titles[episode.podcastUuid].orEmpty(),
                        progress = if (episode.durationSec > 0) episode.positionSec.toFloat() / episode.durationSec else 0f,
                        progressLabel = "${formatDuration(timeLeftSec(episode))} left",
                    )
                },
            )
        }
        EpisodeCollection.STARRED -> combine(library.starred, shows) { episodes, titles ->
            CollectionUi(
                summary = starredSummary(episodes.size),
                rows = episodes.map { episode ->
                    CollectionRow(
                        episode = episode,
                        show = titles[episode.podcastUuid].orEmpty(),
                        bottomLine = "${shortDate(episode.publishedAt)} · ${formatDuration(episode.durationSec)}",
                    )
                },
            )
        }
        EpisodeCollection.DOWNLOADS -> combine(downloadManager.downloads, shows) { downloads, titles ->
            CollectionUi(
                summary = downloadsSummary(downloads.size, downloads.sumOf { it.bytes }),
                rows = downloads.map { download ->
                    CollectionRow(
                        episode = download.episode,
                        show = titles[download.episode.podcastUuid].orEmpty(),
                        bottomLine = "${formatDuration(download.episode.durationSec)} · ${formatBytes(download.bytes)}",
                    )
                },
            )
        }
    }.stateIn(viewModelScope, SharingStarted.Lazily, CollectionUi())

    /** The episode whose row shows a pause button. */
    val playingUuid: StateFlow<String?> = combine(controller.nowPlaying, controller.isPlaying) { playing, isPlaying ->
        playing?.episodeUuid?.takeIf { isPlaying }
    }.stateIn(viewModelScope, SharingStarted.Lazily, null)

    private val _openPlayer = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Fires when a row's play button started an episode and the player should open. */
    val openPlayer = _openPlayer.asSharedFlow()

    /** The row's button: pause or resume the episode playing, or start this one. */
    fun play(episode: EpisodeEntity, show: String, newHandle: () -> PlayerHandle) {
        if (controller.nowPlaying.value?.episodeUuid == episode.uuid) {
            controller.togglePlayPause()
            return
        }
        viewModelScope.launch {
            val result = controller.playNow(episode, show, newHandle)
            if (result is PlayNowResult.Started && libraryPrefs.autoShowPlayer.first()) _openPlayer.emit(Unit)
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
            viewModelScope.launch { downloadManager.clearAll() }
        } else {
            _clearArmed.value = true
            disarmClear = viewModelScope.launch {
                delay(CLEAR_CONFIRM_MS)
                _clearArmed.value = false
            }
        }
    }
}

class EpisodeCollectionScreen(
    sealedActivity: SealedLightActivity,
    private val collection: EpisodeCollection,
) : SlowcastScreen<EpisodeCollectionViewModel>(sealedActivity) {

    override val viewModelClass: Class<EpisodeCollectionViewModel>
        get() = EpisodeCollectionViewModel::class.java

    override fun createViewModel() = EpisodeCollectionViewModel(
        collection = collection,
        library = AppGraph.libraryRepository(lightContext),
        libraryPrefs = AppGraph.libraryPrefs(lightContext),
        downloadManager = AppGraph.downloadManager(lightContext),
        controller = AppGraph.playbackController(lightContext),
    )

    @Composable
    override fun Content() {
        val ui by viewModel.ui.collectAsState()
        val playingUuid by viewModel.playingUuid.collectAsState()
        val clearArmed by viewModel.clearArmed.collectAsState()

        LaunchedEffect(Unit) { viewModel.openPlayer.collect { openPlayer() } }

        Frame(
            topBar = {
                TopBar(
                    title = collection.title,
                    left = BarAction.Icon(SlowIcons.BACK, "Back") { goBack(null) },
                    right = if (collection == EpisodeCollection.DOWNLOADS && ui.rows.isNotEmpty()) {
                        BarAction.Text(if (clearArmed) "SURE?" else "CLEAR", viewModel::tapClear)
                    } else {
                        null
                    },
                )
            },
        ) {
            SlowText(
                text = ui.summary,
                style = SlowStyle.LABEL,
                secondary = true,
                maxLines = 1,
                modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp(), bottom = 20.lp3Dp()),
            )
            SlowList(state = viewModel.listState, typicalRowPx = 220, modifier = Modifier.weight(1f)) {
                items(ui.rows, key = { it.episode.uuid }) { row ->
                    EpisodeRow(
                        topLine = row.show,
                        title = row.episode.title,
                        onOpen = { navigateTo(screenFactory = { EpisodeActionsScreen(it, row.episode.uuid) }) },
                        onPlay = { viewModel.play(row.episode, row.show, ::newPlayerHandle) },
                        downloaded = collection != EpisodeCollection.DOWNLOADS &&
                            row.episode.downloadState == DownloadState.DONE,
                        played = row.episode.playStatus == PlayStatus.COMPLETE,
                        playing = row.episode.uuid == playingUuid,
                        progress = row.progress,
                        progressLabel = row.progressLabel,
                        bottomLine = row.bottomLine,
                    )
                }
            }
        }
    }
}

private fun shortDate(epochMs: Long): String = SimpleDateFormat("MMM d", Locale.US).format(Date(epochMs))

private const val CLEAR_CONFIRM_MS = 3_000L
