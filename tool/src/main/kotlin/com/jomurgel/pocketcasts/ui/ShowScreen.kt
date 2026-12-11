package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.viewModelScope
import com.jomurgel.pocketcasts.AppGraph
import com.jomurgel.pocketcasts.data.EpisodeFilter
import com.jomurgel.pocketcasts.data.EpisodeSort
import com.jomurgel.pocketcasts.data.EpisodeView
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.artwork.ArtworkRepository
import com.jomurgel.pocketcasts.data.artwork.CoverSize
import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.data.db.PodcastEntity
import com.jomurgel.pocketcasts.data.db.isDownloaded
import com.jomurgel.pocketcasts.ui.components.BarAction
import com.jomurgel.pocketcasts.ui.components.CoverImage
import com.jomurgel.pocketcasts.ui.components.EpisodeRow
import com.jomurgel.pocketcasts.ui.components.SlowIcons
import com.jomurgel.pocketcasts.ui.components.SlowList
import com.jomurgel.pocketcasts.ui.components.TopBar
import com.jomurgel.pocketcasts.ui.theme.SlowStyle
import com.jomurgel.pocketcasts.ui.theme.SlowText
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Archived episodes hide unless shown, the filter narrows by play state, and
 * the show's sort orders the rest. Unknown durations sort last either way, and
 * ties fall back to newest first so the list doesn't shuffle between refreshes.
 */
internal fun arrangeEpisodes(episodes: List<EpisodeEntity>, view: EpisodeView): List<EpisodeEntity> {
    val byTitle = compareBy(String.CASE_INSENSITIVE_ORDER) { episode: EpisodeEntity -> episode.title }
    // Zero means the feed never said; null sorts it last in both directions.
    val knownDuration = { episode: EpisodeEntity -> episode.durationSec.takeIf { it > 0 } }
    val order = when (view.sort) {
        EpisodeSort.NAME_ASC -> byTitle
        EpisodeSort.NAME_DESC -> byTitle.reversed()
        EpisodeSort.RELEASED_ASC -> compareBy { it.publishedAt }
        EpisodeSort.RELEASED_DESC -> compareByDescending { it.publishedAt }
        EpisodeSort.DURATION_ASC -> compareBy(nullsLast(naturalOrder()), knownDuration)
        EpisodeSort.DURATION_DESC -> compareBy(nullsLast(reverseOrder()), knownDuration)
    }
    return episodes
        .filter { view.showArchived || !it.isArchived }
        .filter {
            when (view.filter) {
                EpisodeFilter.ALL -> true
                EpisodeFilter.UNPLAYED -> it.playStatus == PlayStatus.UNPLAYED
                EpisodeFilter.IN_PROGRESS -> it.playStatus == PlayStatus.IN_PROGRESS
            }
        }
        .sortedWith(order.thenByDescending { it.publishedAt }.thenBy { it.uuid })
}

/** "ALL · NEWEST FIRST", plus whether archived episodes are showing. */
internal fun showFilterLine(view: EpisodeView): String =
    listOfNotNull(view.filter.label, view.sort.label, "WITH ARCHIVED".takeIf { view.showArchived })
        .joinToString(" · ")

/** "1131 episodes · 3 unplayed"; archived episodes don't count as waiting to be played. */
internal fun showCountsLine(episodes: List<EpisodeEntity>): String {
    val unplayed = episodes.count { it.playStatus == PlayStatus.UNPLAYED && !it.isArchived }
    val total = "${episodes.size} ${if (episodes.size == 1) "episode" else "episodes"}"
    return if (unplayed == 0) total else "$total · $unplayed unplayed"
}

/** New means not started, not archived, and out in the last couple of weeks. */
internal fun isNewEpisode(episode: EpisodeEntity, now: Long): Boolean =
    episode.playStatus == PlayStatus.UNPLAYED && !episode.isArchived && now - episode.publishedAt < NEW_FOR_MS

/** "Dec 8 · 39m", with how far a download has got while it runs. */
internal fun episodeMetaLine(episode: EpisodeEntity): String = listOfNotNull(
    shortDate(episode.publishedAt),
    episode.durationSec.takeIf { it > 0 }?.let(::formatDuration),
    when (episode.downloadState) {
        DownloadState.QUEUED -> "Queued"
        DownloadState.DOWNLOADING -> "${episode.downloadProgress}%"
        else -> null
    },
).joinToString(" · ")

private const val NEW_FOR_MS = 14 * 24 * 60 * 60 * 1000L

data class ShowUi(
    val podcast: PodcastEntity? = null,
    val episodes: List<EpisodeEntity> = emptyList(),
    val counts: String = "",
    val view: EpisodeView = EpisodeView(),
)

class ShowViewModel(
    library: LibraryRepository,
    libraryPrefs: LibraryPrefs,
    playControl: (CoroutineScope) -> PlayControl,
    val artwork: ArtworkRepository,
    private val podcastUuid: String,
) : LightViewModel<Unit>() {

    val showArtwork: StateFlow<Boolean> = libraryPrefs.showArtwork
        .stateIn(viewModelScope, WhileShown, false)

    /** Held here so coming back from an episode returns to the same spot. */
    val listState = LazyListState()

    val play = playControl(viewModelScope)

    private val podcast = library.podcasts.map { list -> list.firstOrNull { it.uuid == podcastUuid } }

    val ui: StateFlow<ShowUi> = combine(
        podcast,
        library.episodesFor(podcastUuid),
        libraryPrefs.episodeView(podcastUuid),
    ) { show, episodes, view ->
        ShowUi(show, arrangeEpisodes(episodes, view), showCountsLine(episodes), view)
    }
        // Sorting a thousand-episode show is real work; it stays off the main thread.
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, WhileShown, ShowUi())

    init {
        // This show's account state (progress, archived, starred) can be newer than the last refresh.
        viewModelScope.launch { library.refreshEpisodeStates(podcastUuid) }
    }
}

class ShowScreen(
    sealedActivity: SealedLightActivity,
    private val podcastUuid: String,
) : SlowcastScreen<ShowViewModel>(sealedActivity) {

    override val viewModelClass: Class<ShowViewModel>
        get() = ShowViewModel::class.java

    override fun createViewModel() = ShowViewModel(
        library = AppGraph.libraryRepository(lightContext),
        libraryPrefs = AppGraph.libraryPrefs(lightContext),
        playControl = { AppGraph.playControl(lightContext, it) },
        artwork = AppGraph.artwork(lightContext),
        podcastUuid = podcastUuid,
    )

    private fun openSettings() {
        // A result means the show was unsubscribed, so there's nothing left here to go back to.
        navigateTo(screenFactory = { ShowSettingsScreen(it, podcastUuid) }) { goBack(null) }
    }

    @Composable
    override fun Content() {
        val ui by viewModel.ui.collectAsState()
        val playingUuid by viewModel.play.playingUuid.collectAsState()
        val failure by viewModel.play.failure.collectAsState()
        val showArtwork by viewModel.showArtwork.collectAsState()
        val listState = viewModel.listState

        LaunchedEffect(Unit) { viewModel.play.openPlayer.collect { openPlayer() } }

        // The list keeps its first visible row anchored when its contents
        // change, so a new arrangement would open part way down. Jump to the
        // top when it changes here, but not on coming back from an episode.
        var shownView by remember { mutableStateOf<EpisodeView?>(null) }
        LaunchedEffect(ui.view) {
            if (shownView != null && shownView != ui.view) listState.scrollToItem(0)
            shownView = ui.view
        }

        val now = System.currentTimeMillis()
        val show = ui.podcast?.title.orEmpty()
        Frame(
            topBar = {
                TopBar(
                    title = null,
                    left = BarAction.Icon(SlowIcons.BACK, "Back") { goBack(null) },
                    right = BarAction.Icon(SlowIcons.MORE, "Show settings", onClick = ::openSettings),
                )
            },
        ) {
            SlowList(state = listState, typicalRowPx = 220, modifier = Modifier.weight(1f)) {
                item(key = "header") { Header(ui, showArtwork) }
                item(key = "filter") {
                    SlowText(
                        text = showFilterLine(ui.view),
                        style = SlowStyle.LABEL,
                        secondary = true,
                        maxLines = 1,
                        modifier = Modifier
                            .padding(top = 16.lp3Dp())
                            .fillMaxWidth()
                            .height(104.lp3Dp())
                            .lightClickable(onClickLabel = "Show settings", onClick = ::openSettings)
                            .wrapContentHeight(Alignment.CenterVertically)
                            .padding(start = 40.lp3Dp(), end = 80.lp3Dp()),
                    )
                }
                failure?.let { message ->
                    item(key = "failure") { Note(message) }
                }
                if (ui.podcast != null && ui.episodes.isEmpty()) {
                    item(key = "empty") { Note("Nothing here with these settings.") }
                }
                items(ui.episodes, key = { it.uuid }) { episode ->
                    val inProgress = episode.playStatus == PlayStatus.IN_PROGRESS && episode.durationSec > 0
                    EpisodeRow(
                        topLine = episodeMetaLine(episode),
                        title = episode.title,
                        onOpen = { navigateTo(screenFactory = { EpisodeScreen(it, episode.uuid) }) },
                        onPlay = { viewModel.play.play(episode, show, ::newPlayerHandle) },
                        // Archived rows fade back so they read apart from the rest when shown.
                        modifier = Modifier.alpha(if (episode.isArchived) ARCHIVED_ALPHA else 1f),
                        isNew = isNewEpisode(episode, now),
                        downloaded = episode.isDownloaded,
                        played = episode.playStatus == PlayStatus.COMPLETE,
                        playing = episode.uuid == playingUuid,
                        progress = if (inProgress) episode.positionSec.toFloat() / episode.durationSec else null,
                        progressLabel = if (inProgress) "${formatDuration(timeLeftSec(episode))} left" else null,
                        bottomLine = tunnelAdMark(episode), // Tunnelcasts
                    )
                }
            }
        }
    }

    @Composable
    private fun Header(ui: ShowUi, showArtwork: Boolean) {
        val podcast = ui.podcast
        if (podcast == null) {
            SlowText(
                text = "This show isn't in your library.",
                style = SlowStyle.TITLE,
                secondary = true,
                modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp()),
            )
            return
        }
        // The space on top keeps the cover's ring, drawn outside it, clear of the list's edge.
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 80.lp3Dp()).padding(top = 24.lp3Dp()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (showArtwork) {
                CoverImage(
                    viewModel.artwork,
                    podcast.uuid,
                    podcast.title,
                    CoverSize.SMALL,
                    Modifier.padding(bottom = 32.lp3Dp()).size(240.lp3Dp()),
                )
            }
            SlowText(podcast.title, SlowStyle.SHOW_TITLE, maxLines = 2, align = TextAlign.Center)
            showByline(podcast.author, podcast.title)?.let {
                SlowText(it, SlowStyle.META, secondary = true, maxLines = 1, align = TextAlign.Center)
            }
            SlowText(ui.counts, SlowStyle.META, secondary = true, maxLines = 1, align = TextAlign.Center)
        }
    }

    @Composable
    private fun Note(text: String) {
        SlowText(
            text = text,
            style = SlowStyle.META,
            secondary = true,
            modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp(), top = 8.lp3Dp(), bottom = 8.lp3Dp()),
        )
    }
}

private const val ARCHIVED_ALPHA = 0.4f
