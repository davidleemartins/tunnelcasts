package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.jomurgel.pocketcasts.AppGraph
import com.jomurgel.pocketcasts.data.EpisodeSort
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class EpisodeFilter(val label: String) {
    ALL("ALL"),
    UNPLAYED("UNPLAYED"),
    IN_PROGRESS("IN PROGRESS"),
}

data class EpisodeListUiState(
    val visible: List<EpisodeEntity> = emptyList(),
    val archivedCount: Int = 0,
    val filter: EpisodeFilter = EpisodeFilter.ALL,
    val sort: EpisodeSort = EpisodeSort.DEFAULT,
    val showArchived: Boolean = false,
)

/**
 * Archived episodes hide unless shown, the filter narrows by play state, and
 * the show's sort orders the rest. Unknown durations sort last either way, and
 * ties fall back to newest first so the list doesn't shuffle between refreshes.
 */
internal fun arrangeEpisodes(
    episodes: List<EpisodeEntity>,
    filter: EpisodeFilter,
    sort: EpisodeSort,
    showArchived: Boolean,
): List<EpisodeEntity> {
    val byTitle = compareBy(String.CASE_INSENSITIVE_ORDER) { episode: EpisodeEntity -> episode.title }
    // Zero means the feed never said; null sorts it last in both directions.
    val knownDuration = { episode: EpisodeEntity -> episode.durationSec.takeIf { it > 0 } }
    val order = when (sort) {
        EpisodeSort.NAME_ASC -> byTitle
        EpisodeSort.NAME_DESC -> byTitle.reversed()
        EpisodeSort.RELEASED_ASC -> compareBy { it.publishedAt }
        EpisodeSort.RELEASED_DESC -> compareByDescending { it.publishedAt }
        EpisodeSort.DURATION_ASC -> compareBy(nullsLast(naturalOrder()), knownDuration)
        EpisodeSort.DURATION_DESC -> compareBy(nullsLast(reverseOrder()), knownDuration)
    }
    return episodes
        .filter { showArchived || !it.isArchived }
        .filter {
            when (filter) {
                EpisodeFilter.ALL -> true
                EpisodeFilter.UNPLAYED -> it.playStatus == PlayStatus.UNPLAYED
                EpisodeFilter.IN_PROGRESS -> it.playStatus == PlayStatus.IN_PROGRESS
            }
        }
        .sortedWith(order.thenByDescending { it.publishedAt }.thenBy { it.uuid })
}

class EpisodeListViewModel(
    repository: LibraryRepository,
    private val libraryPrefs: LibraryPrefs,
    private val podcastUuid: String,
) : LightViewModel<Unit>() {

    // The play-state filter is per visit; sort and archived visibility are saved per show.
    private val filter = MutableStateFlow(EpisodeFilter.ALL)

    /** Held here so coming back from an episode returns to the same spot (see HomeViewModel). */
    val listState = LazyListState()

    val uiState: StateFlow<EpisodeListUiState> = combine(
        repository.episodesFor(podcastUuid),
        filter,
        libraryPrefs.episodeView(podcastUuid),
    ) { episodes, activeFilter, view ->
        EpisodeListUiState(
            visible = arrangeEpisodes(episodes, activeFilter, view.sort, view.showArchived),
            archivedCount = episodes.count { it.isArchived },
            filter = activeFilter,
            sort = view.sort,
            showArchived = view.showArchived,
        )
    }.stateIn(viewModelScope, SharingStarted.Lazily, EpisodeListUiState())

    init {
        // Pull this show's account state (progress, archived, starred).
        viewModelScope.launch { repository.refreshEpisodeStates(podcastUuid) }
    }

    fun cycleFilter() {
        val values = EpisodeFilter.entries
        filter.value = values[(values.indexOf(filter.value) + 1) % values.size]
    }

    fun toggleArchived() {
        viewModelScope.launch { libraryPrefs.toggleShowArchived(podcastUuid) }
    }

    fun cycleSort() {
        viewModelScope.launch { libraryPrefs.cycleEpisodeSort(podcastUuid) }
    }
}

class EpisodeListScreen(
    sealedActivity: SealedLightActivity,
    private val podcastUuid: String,
    private val podcastTitle: String,
) : LightScreen<Unit, EpisodeListViewModel>(sealedActivity) {

    override val viewModelClass: Class<EpisodeListViewModel>
        get() = EpisodeListViewModel::class.java

    override fun createViewModel() =
        EpisodeListViewModel(AppGraph.libraryRepository(lightContext), AppGraph.libraryPrefs(lightContext), podcastUuid)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val uiState by viewModel.uiState.collectAsState()
        val listState = viewModel.listState

        // The list keeps its first visible row anchored when its contents change,
        // so rows that appear above it (newly shown archived episodes, a new
        // order) would stay off screen. Jump to the top when the arrangement
        // changes here, but not on coming back from an episode.
        val arrangement = Triple(uiState.filter, uiState.sort, uiState.showArchived)
        var shownArrangement by remember { mutableStateOf<Triple<EpisodeFilter, EpisodeSort, Boolean>?>(null) }
        LaunchedEffect(arrangement) {
            if (shownArrangement != null && shownArrangement != arrangement) listState.scrollToItem(0)
            shownArrangement = arrangement
        }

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
                    center = LightTopBarCenter.Text(podcastTitle),
                    rightButton = LightBarButton.Text(
                        text = uiState.filter.label,
                        onClick = { viewModel.cycleFilter() },
                    ),
                    modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                )

                ListControl("SORT: ${uiState.sort.label}") { viewModel.cycleSort() }
                TunnelShowToggle(com.jomurgel.pocketcasts.TunnelcastsGraph.tunnelShows(lightContext), podcastUuid) // Tunnelcasts

                if (uiState.archivedCount > 0 || uiState.showArchived) {
                    ListControl(
                        if (uiState.showArchived) {
                            "SHOWING ARCHIVED · TAP TO HIDE"
                        } else {
                            "${uiState.archivedCount} ARCHIVED HIDDEN · TAP TO SHOW"
                        },
                    ) { viewModel.toggleArchived() }
                }

                if (uiState.visible.isEmpty()) {
                    LightText(
                        text = "Nothing here with this filter.",
                        variant = LightTextVariant.Copy,
                        lighten = true,
                        modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
                    )
                } else {
                    LazyColumn(state = listState) {
                        items(uiState.visible, key = { it.uuid }) { episode ->
                            EpisodeRow(episode) {
                                navigateTo(
                                    screenFactory = { EpisodeActionsScreen(it, episode.uuid) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * A full-width text control at least 48dp tall. Shorter stacked targets get
 * their hit areas stretched into each other, so a tap near the edge of one
 * lands on its neighbour.
 */
@Composable
private fun ListControl(label: String, onClick: () -> Unit) {
    LightText(
        text = label,
        variant = LightTextVariant.Detail,
        lighten = true,
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .wrapContentHeight(Alignment.CenterVertically)
            .padding(horizontal = 1f.gridUnitsAsDp()),
    )
}

@Composable
fun EpisodeRow(episode: EpisodeEntity, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            // Archived rows fade back so they read apart from the rest when shown.
            .alpha(if (episode.isArchived) ARCHIVED_ALPHA else 1f)
            .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.5f.gridUnitsAsDp()),
    ) {
        LightText(
            text = episode.title,
            variant = LightTextVariant.Copy,
            maxLines = 2,
        )
        LightText(
            text = episodeDetailLine(episode),
            variant = LightTextVariant.Detail,
            lighten = true,
        )
        TunnelAdMark(episode) // Tunnelcasts
    }
}

private const val ARCHIVED_ALPHA = 0.4f

internal fun episodeDetailLine(episode: EpisodeEntity): String {
    val date = SimpleDateFormat("MMM d", Locale.US).format(Date(episode.publishedAt))
    val duration = formatDuration(episode.durationSec)
    val progress = when {
        episode.playStatus == PlayStatus.COMPLETE -> " · played"
        episode.positionSec > 0 -> " · at ${formatDuration(episode.positionSec)}"
        else -> ""
    }
    val flags = buildString {
        if (episode.starred) append(" · starred")
        if (episode.isArchived) append(" · archived")
    }
    val downloaded = when (episode.downloadState) {
        com.jomurgel.pocketcasts.data.db.DownloadState.DONE -> " · downloaded"
        com.jomurgel.pocketcasts.data.db.DownloadState.DOWNLOADING -> " · downloading"
        com.jomurgel.pocketcasts.data.db.DownloadState.QUEUED -> " · queued"
        else -> ""
    }
    return "$date · $duration$progress$flags$downloaded"
}

internal fun formatDuration(totalSec: Long): String {
    val hours = totalSec / 3600
    val minutes = (totalSec % 3600) / 60
    return when {
        hours > 0 -> "${hours}h ${minutes}m"
        minutes > 0 -> "${minutes}m"
        else -> "${totalSec}s"
    }
}
