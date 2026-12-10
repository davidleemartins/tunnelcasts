package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewModelScope
import com.jomurgel.pocketcasts.AppGraph
import com.jomurgel.pocketcasts.data.ArtworkMode
import com.jomurgel.pocketcasts.data.EpisodeView
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.artwork.ArtworkRepository
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.playback.PlaybackController
import com.jomurgel.pocketcasts.ui.components.BarAction
import com.jomurgel.pocketcasts.ui.components.RowEnd
import com.jomurgel.pocketcasts.ui.components.SectionLabel
import com.jomurgel.pocketcasts.ui.components.SettingsRow
import com.jomurgel.pocketcasts.ui.components.SlowIcons
import com.jomurgel.pocketcasts.ui.components.TopBar
import com.jomurgel.pocketcasts.ui.theme.SlowStyle
import com.jomurgel.pocketcasts.ui.theme.SlowText
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightScrollBarPosition
import com.thelightphone.sdk.ui.LightScrollView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ShowAction { MARK_ALL_PLAYED, UNSUBSCRIBE }

enum class UnsubscribeState { IDLE, RUNNING, FAILED, DONE }

/** What "mark all played" would change: everything not already finished. */
internal fun unfinishedEpisodes(episodes: List<EpisodeEntity>): List<EpisodeEntity> =
    episodes.filter { it.playStatus != PlayStatus.COMPLETE }

class ShowSettingsViewModel(
    private val library: LibraryRepository,
    private val libraryPrefs: LibraryPrefs,
    private val controller: PlaybackController,
    private val artwork: ArtworkRepository,
    private val podcastUuid: String,
) : LightViewModel<Unit>() {

    val showArtwork: StateFlow<Boolean> = libraryPrefs.showArtwork
        .stateIn(viewModelScope, SharingStarted.Lazily, false)

    val artworkMode: StateFlow<ArtworkMode> = libraryPrefs.artworkMode(podcastUuid)
        .stateIn(viewModelScope, SharingStarted.Lazily, ArtworkMode.AUTO)

    /** Converted again from the kept original, so changing it needs no network. */
    fun cycleArtworkMode() {
        viewModelScope.launch {
            libraryPrefs.cycleArtworkMode(podcastUuid)
            withContext(Dispatchers.IO) { artwork.reconvert(podcastUuid) }
        }
    }

    val title: StateFlow<String> = library.podcasts
        .map { list -> list.firstOrNull { it.uuid == podcastUuid }?.title.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Lazily, "")

    val view: StateFlow<EpisodeView> = libraryPrefs.episodeView(podcastUuid)
        .stateIn(viewModelScope, SharingStarted.Lazily, EpisodeView())

    private val unfinished: StateFlow<List<EpisodeEntity>> = library.episodesFor(podcastUuid)
        .map(::unfinishedEpisodes)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val unfinishedCount: StateFlow<Int> = unfinished.map { it.size }
        .stateIn(viewModelScope, SharingStarted.Lazily, 0)

    private val confirm = TwoTap<ShowAction>(viewModelScope)
    val confirming = confirm.armed

    private val _unsubscribe = MutableStateFlow(UnsubscribeState.IDLE)
    val unsubscribe = _unsubscribe.asStateFlow()

    fun cycleFilter() {
        viewModelScope.launch { libraryPrefs.cycleEpisodeFilter(podcastUuid) }
    }

    fun cycleSort() {
        viewModelScope.launch { libraryPrefs.cycleEpisodeSort(podcastUuid) }
    }

    fun toggleArchived() {
        viewModelScope.launch { libraryPrefs.toggleShowArchived(podcastUuid) }
    }

    fun tapMarkAllPlayed() = confirm.tap(ShowAction.MARK_ALL_PLAYED) {
        val episodes = unfinished.value
        viewModelScope.launch { controller.markAllPlayed(episodes) }
    }

    fun tapUnsubscribe() {
        if (_unsubscribe.value == UnsubscribeState.RUNNING) return
        confirm.tap(ShowAction.UNSUBSCRIBE) {
            _unsubscribe.value = UnsubscribeState.RUNNING
            viewModelScope.launch {
                _unsubscribe.value = if (library.unsubscribe(podcastUuid)) UnsubscribeState.DONE else UnsubscribeState.FAILED
            }
        }
    }
}

/** One show's settings. Goes back with a result once the show is unsubscribed. */
class ShowSettingsScreen(
    sealedActivity: SealedLightActivity,
    private val podcastUuid: String,
) : SlowcastScreen<ShowSettingsViewModel>(sealedActivity) {

    override val viewModelClass: Class<ShowSettingsViewModel>
        get() = ShowSettingsViewModel::class.java

    override fun createViewModel() = ShowSettingsViewModel(
        library = AppGraph.libraryRepository(lightContext),
        libraryPrefs = AppGraph.libraryPrefs(lightContext),
        controller = AppGraph.playbackController(lightContext),
        artwork = AppGraph.artwork(lightContext),
        podcastUuid = podcastUuid,
    )

    @Composable
    override fun Content() {
        val title by viewModel.title.collectAsState()
        val view by viewModel.view.collectAsState()
        val unfinishedCount by viewModel.unfinishedCount.collectAsState()
        val confirming by viewModel.confirming.collectAsState()
        val unsubscribe by viewModel.unsubscribe.collectAsState()
        val showArtwork by viewModel.showArtwork.collectAsState()
        val artworkMode by viewModel.artworkMode.collectAsState()

        // Leaving any sooner would take the view model, and the unsubscribe it's running, with it.
        LaunchedEffect(unsubscribe) { if (unsubscribe == UnsubscribeState.DONE) goBack(Unit) }

        Frame(
            showMiniPlayer = false,
            topBar = {
                TopBar(
                    title = "Show settings",
                    left = BarAction.Icon(SlowIcons.BACK, "Back") { goBack(null) },
                    right = null,
                )
            },
        ) {
            LightScrollView(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                scrollBarPosition = LightScrollBarPosition.Inside,
            ) {
                SlowText(
                    text = title,
                    style = SlowStyle.META,
                    secondary = true,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp()),
                )

                SectionLabel("EPISODES")
                SettingsRow("Show", viewModel::cycleFilter, end = RowEnd.Value(view.filter.label))
                SettingsRow("Sort", viewModel::cycleSort, end = RowEnd.Value(view.sort.label))
                SettingsRow("Show archived", viewModel::toggleArchived, end = RowEnd.Toggle(view.showArchived))
                SettingsRow(
                    label = when {
                        unfinishedCount == 0 -> "All played"
                        confirming == ShowAction.MARK_ALL_PLAYED -> "Tap again to mark $unfinishedCount played"
                        else -> "Mark all played"
                    },
                    onClick = viewModel::tapMarkAllPlayed,
                    enabled = unfinishedCount > 0,
                )

                if (showArtwork) {
                    SectionLabel("DISPLAY")
                    SettingsRow("Artwork", viewModel::cycleArtworkMode, end = RowEnd.Value(artworkMode.label))
                }

                // Drawn now so the layout doesn't shift when they arrive; they do nothing yet.
                SectionLabel("PLAYBACK · LATER")
                SettingsRow("Speed", {}, end = RowEnd.Value("DEFAULT"), enabled = false)
                SettingsRow("Skip intro", {}, end = RowEnd.Value("OFF"), enabled = false)
                SettingsRow("Skip outro", {}, end = RowEnd.Value("OFF"), enabled = false)
                SettingsRow("Auto-download", {}, end = RowEnd.Toggle(false), enabled = false)

                SettingsRow(
                    label = when {
                        unsubscribe == UnsubscribeState.RUNNING || unsubscribe == UnsubscribeState.DONE -> "Unsubscribing…"
                        confirming == ShowAction.UNSUBSCRIBE -> "Tap again to unsubscribe"
                        else -> "Unsubscribe"
                    },
                    onClick = viewModel::tapUnsubscribe,
                    modifier = Modifier.padding(top = 32.lp3Dp()),
                    enabled = unsubscribe != UnsubscribeState.RUNNING && unsubscribe != UnsubscribeState.DONE,
                )
                if (unsubscribe == UnsubscribeState.FAILED) {
                    SlowText(
                        text = "Couldn't unsubscribe. Try again.",
                        style = SlowStyle.META,
                        secondary = true,
                        modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp(), bottom = 40.lp3Dp()),
                    )
                }
            }
        }
    }
}
