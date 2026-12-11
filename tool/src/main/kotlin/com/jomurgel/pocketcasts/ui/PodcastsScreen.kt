package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.viewModelScope
import com.jomurgel.pocketcasts.AppGraph
import com.jomurgel.pocketcasts.data.BadgeMode
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.PodcastBadge
import com.jomurgel.pocketcasts.data.PodcastOrder
import com.jomurgel.pocketcasts.data.PodcastSort
import com.jomurgel.pocketcasts.data.PodcastsView
import com.jomurgel.pocketcasts.data.artwork.ArtworkRepository
import com.jomurgel.pocketcasts.data.artwork.CoverSize
import com.jomurgel.pocketcasts.data.db.PodcastEntity
import com.jomurgel.pocketcasts.data.podcastBadge
import com.jomurgel.pocketcasts.data.sortPodcasts
import com.jomurgel.pocketcasts.ui.components.BarAction
import com.jomurgel.pocketcasts.ui.components.ChoiceRow
import com.jomurgel.pocketcasts.ui.components.CoverImage
import com.jomurgel.pocketcasts.ui.components.FullScreenPanel
import com.jomurgel.pocketcasts.ui.components.NewDot
import com.jomurgel.pocketcasts.ui.components.OverlayState
import com.jomurgel.pocketcasts.ui.components.SectionLabel
import com.jomurgel.pocketcasts.ui.components.SlowIcons
import com.jomurgel.pocketcasts.ui.components.SlowList
import com.jomurgel.pocketcasts.ui.components.TopBar
import com.jomurgel.pocketcasts.ui.theme.SlowStyle
import com.jomurgel.pocketcasts.ui.theme.SlowText
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The panels the Podcasts screen can open over itself. */
enum class PodcastsPanel { SORT_AND_VIEW }

@OptIn(ExperimentalCoroutinesApi::class)
class PodcastsViewModel(
    libraryRepository: LibraryRepository,
    private val libraryPrefs: LibraryPrefs,
    val artwork: ArtworkRepository,
) : LightViewModel<Unit>() {

    /**
     * Lives here rather than in the composition: the SDK drops a screen's
     * composition while another screen covers it but keeps its view model, so
     * this is what brings you back to the same spot.
     */
    val listState = LazyListState()

    val panel = OverlayState<PodcastsPanel>()

    override fun onBackPressed(): Boolean = panel.close()

    val order: StateFlow<PodcastOrder> = libraryPrefs.podcastOrder
        .stateIn(viewModelScope, WhileShown, PodcastOrder())

    val podcasts: StateFlow<List<PodcastEntity>> =
        combine(libraryRepository.podcasts, libraryPrefs.podcastOrder, ::sortPodcasts)
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, WhileShown, emptyList())

    /** Badge per podcast uuid; the stats query only runs while a badge is on. */
    val badges: StateFlow<Map<String, PodcastBadge>> = libraryPrefs.badgeMode
        .flatMapLatest { mode ->
            if (mode == BadgeMode.OFF) {
                flowOf(emptyMap())
            } else {
                libraryRepository.badgeStats.map { stats ->
                    stats.mapNotNull { stat -> podcastBadge(mode, stat)?.let { stat.podcastUuid to it } }.toMap()
                }
            }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, WhileShown, emptyMap())

    fun pickSort(sort: PodcastSort) {
        panel.close()
        viewModelScope.launch { libraryPrefs.setPodcastSort(sort) }
    }

    val showArtwork: StateFlow<Boolean> = libraryPrefs.showArtwork
        .stateIn(viewModelScope, WhileShown, false)

    val view: StateFlow<PodcastsView> = libraryPrefs.podcastsView
        .stateIn(viewModelScope, WhileShown, PodcastsView.LIST)

    fun pickView(view: PodcastsView) {
        panel.close()
        viewModelScope.launch { libraryPrefs.setPodcastsView(view) }
    }

    val badgeMode: StateFlow<BadgeMode> = libraryPrefs.badgeMode
        .stateIn(viewModelScope, WhileShown, BadgeMode.OFF)

    fun pickBadge(mode: BadgeMode) {
        panel.close()
        viewModelScope.launch { libraryPrefs.setBadgeMode(mode) }
    }
}

class PodcastsScreen(sealedActivity: SealedLightActivity) : SlowcastScreen<PodcastsViewModel>(sealedActivity) {

    override val viewModelClass: Class<PodcastsViewModel>
        get() = PodcastsViewModel::class.java

    override fun createViewModel() = PodcastsViewModel(
        AppGraph.libraryRepository(lightContext),
        AppGraph.libraryPrefs(lightContext),
        AppGraph.artwork(lightContext),
    )

    @Composable
    override fun Content() {
        val order by viewModel.order.collectAsState()
        val podcasts by viewModel.podcasts.collectAsState()
        val badges by viewModel.badges.collectAsState()
        val panel by viewModel.panel.open.collectAsState()
        val showArtwork by viewModel.showArtwork.collectAsState()
        val view by viewModel.view.collectAsState()
        val badgeMode by viewModel.badgeMode.collectAsState()

        // The list keeps its first visible row anchored when the order changes,
        // so a new order would open somewhere in the middle. Jump to the top
        // when the sort changes here, but not on coming back from a show.
        var shown by remember { mutableStateOf<Pair<PodcastSort, PodcastsView>?>(null) }
        LaunchedEffect(order.sort, view) {
            if (shown != null && shown != order.sort to view) viewModel.listState.scrollToItem(0)
            shown = order.sort to view
        }

        Frame(
            topBar = {
                TopBar(
                    title = "Podcasts",
                    left = BarAction.Icon(SlowIcons.BACK, "Back") { goBack(null) },
                    right = BarAction.Icon(SlowIcons.MORE, "Sort and view") {
                        viewModel.panel.show(PodcastsPanel.SORT_AND_VIEW)
                    },
                )
            },
            overlay = {
                if (panel == PodcastsPanel.SORT_AND_VIEW) SortAndViewPanel(order.sort, view, badgeMode, showArtwork)
            },
        ) {
            SlowText(
                text = podcastsSummary(order.sort, podcasts.size),
                style = SlowStyle.LABEL,
                secondary = true,
                maxLines = 1,
                modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp(), bottom = 20.lp3Dp()),
            )
            val open = { podcast: PodcastEntity -> navigateTo(screenFactory = { ShowScreen(it, podcast.uuid) }) }
            when (view) {
                PodcastsView.LIST -> SlowList(state = viewModel.listState, typicalRowPx = 176, modifier = Modifier.weight(1f)) {
                    items(podcasts, key = { it.uuid }) { podcast ->
                        PodcastRow(podcast, badges[podcast.uuid]) { open(podcast) }
                    }
                }
                PodcastsView.SMALL_GRID -> CoverGrid(podcasts, badges, columns = 4, large = false, open = open)
                PodcastsView.LARGE_GRID -> CoverGrid(podcasts, badges, columns = 2, large = true, open = open)
            }
        }
    }

    @Composable
    private fun ColumnScope.CoverGrid(
        podcasts: List<PodcastEntity>,
        badges: Map<String, PodcastBadge>,
        columns: Int,
        large: Boolean,
        open: (PodcastEntity) -> Unit,
    ) {
        val rows = remember(podcasts, columns) { podcasts.chunked(columns) }
        SlowList(state = viewModel.listState, typicalRowPx = if (large) 564 else 246, modifier = Modifier.weight(1f)) {
            // Room for the first row's rings, which sit outside the covers, inside the list's edge.
            item(key = "top") { Spacer(Modifier.height(4.lp3Dp())) }
            items(rows, key = { row -> row.first().uuid }) { row ->
                Row(
                    modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp(), bottom = (if (large) 32 else 24).lp3Dp()),
                    horizontalArrangement = Arrangement.spacedBy((if (large) 40 else 24).lp3Dp()),
                ) {
                    row.forEach { podcast ->
                        CoverTile(podcast, badges[podcast.uuid], large, Modifier.weight(1f)) { open(podcast) }
                    }
                    // A short last row keeps its tiles the same size as the rest.
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }

    @Composable
    private fun CoverTile(podcast: PodcastEntity, badge: PodcastBadge?, large: Boolean, modifier: Modifier, onClick: () -> Unit) {
        Column(
            modifier = modifier.lightClickable(onClickLabel = podcast.title, onClick = onClick),
            verticalArrangement = Arrangement.spacedBy(12.lp3Dp()),
        ) {
            Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                CoverImage(
                    artwork = viewModel.artwork,
                    podcastUuid = podcast.uuid,
                    title = podcast.title,
                    size = if (large) CoverSize.LARGE else CoverSize.SMALL,
                    modifier = Modifier.fillMaxSize(),
                )
                badge?.let { TileBadge(it, large, Modifier.align(Alignment.TopEnd).padding((if (large) 16 else 8).lp3Dp())) }
            }
            if (large) SlowText(podcast.title, SlowStyle.META, maxLines = 1)
        }
    }

    @Composable
    private fun SortAndViewPanel(current: PodcastSort, view: PodcastsView, badge: BadgeMode, showArtwork: Boolean) {
        FullScreenPanel(title = "Sort and view", onClose = { viewModel.panel.close() }) {
            SectionLabel("SORT BY", topPx = 24)
            PodcastSort.entries.forEach { sort ->
                ChoiceRow(label = sort.label, selected = sort == current, onClick = { viewModel.pickSort(sort) })
            }
            // The grids need covers, so the choice only shows with them on.
            if (showArtwork) {
                SectionLabel("VIEW", topPx = 24)
                PodcastsView.entries.forEach { option ->
                    ChoiceRow(label = option.label, selected = option == view, onClick = { viewModel.pickView(option) })
                }
            }
            SectionLabel("BADGE", topPx = 24)
            BadgeMode.entries.forEach { mode ->
                ChoiceRow(label = mode.label, selected = mode == badge, onClick = { viewModel.pickBadge(mode) })
            }
        }
    }
}

@Composable
private fun PodcastRow(podcast: PodcastEntity, badge: PodcastBadge?, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 144.lp3Dp())
            .lightClickable(onClickLabel = "Open show", onClick = onClick)
            .padding(start = 40.lp3Dp(), end = 80.lp3Dp(), top = 16.lp3Dp(), bottom = 16.lp3Dp()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(32.lp3Dp()),
    ) {
        // The title gives up width to the badge, never the other way round.
        Column(Modifier.weight(1f)) {
            SlowText(podcast.title, SlowStyle.TITLE, maxLines = 2)
            SlowText(
                text = showByline(podcast.author, podcast.title) ?: "${podcast.episodeCount} episodes",
                style = SlowStyle.BYLINE,
                secondary = true,
                maxLines = 1,
            )
        }
        when (badge) {
            is PodcastBadge.Count -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.lp3Dp()),
            ) {
                NewDot()
                SlowText(badge.label, SlowStyle.COUNT, maxLines = 1)
            }
            PodcastBadge.Dot -> NewDot()
            null -> Unit
        }
    }
}

/** The count or dot over a cover tile. White on black in either theme, so it reads over any cover. */
@Composable
private fun TileBadge(badge: PodcastBadge, large: Boolean, modifier: Modifier = Modifier) {
    val size = (if (large) 72 else 52).lp3Dp()
    val shape = RoundedCornerShape(50)
    when (badge) {
        is PodcastBadge.Count -> Box(
            modifier = modifier
                .height(size)
                .widthIn(min = size)
                .background(Color.White, shape)
                .border(4.lp3Dp(), Color.Black, shape)
                .padding(horizontal = (if (large) 18 else 12).lp3Dp()),
            contentAlignment = Alignment.Center,
        ) {
            SlowText(badge.label, if (large) SlowStyle.BADGE_LARGE else SlowStyle.BADGE, color = Color.Black, maxLines = 1)
        }
        PodcastBadge.Dot -> Box(
            modifier
                .size((if (large) 36 else 28).lp3Dp())
                .background(Color.White, CircleShape)
                .border(4.lp3Dp(), Color.Black, CircleShape),
        )
    }
}
