package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.jomurgel.pocketcasts.AppGraph
import com.jomurgel.pocketcasts.TOOL_NAME
import com.jomurgel.pocketcasts.data.AuthRepository
import com.jomurgel.pocketcasts.data.AuthState
import com.jomurgel.pocketcasts.data.BadgeMode
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.PodcastBadge
import com.jomurgel.pocketcasts.data.PodcastOrder
import com.jomurgel.pocketcasts.data.RefreshState
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.jomurgel.pocketcasts.data.db.PodcastEntity
import com.jomurgel.pocketcasts.data.podcastBadge
import com.jomurgel.pocketcasts.data.sortPodcasts
import com.jomurgel.pocketcasts.playback.PlaybackController
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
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
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class HomeViewModel(
    private val authRepository: AuthRepository,
    private val libraryRepository: LibraryRepository,
    private val libraryPrefs: LibraryPrefs,
    playbackController: PlaybackController,
    private val upNextQueue: UpNextQueue,
) : LightViewModel<Unit>() {

    val authState = authRepository.authState
    val refreshState = libraryRepository.refreshState

    /**
     * Lives here rather than in the composition: the SDK drops a screen's
     * composition while another screen covers it but keeps its view model, so
     * this is what brings you back to the same spot.
     */
    val listState = LazyListState()

    /** Live session here, or a synced queue head from another device. */
    val showPlaying: StateFlow<Boolean> =
        combine(playbackController.nowPlaying, upNextQueue.queue) { nowPlaying, queue ->
            nowPlaying != null || queue.isNotEmpty()
        }.stateIn(viewModelScope, SharingStarted.Lazily, false)

    val podcastOrder: StateFlow<PodcastOrder> = libraryPrefs.podcastOrder
        .stateIn(viewModelScope, SharingStarted.Lazily, PodcastOrder())

    val podcasts: StateFlow<List<PodcastEntity>> =
        combine(libraryRepository.podcasts, libraryPrefs.podcastOrder, ::sortPodcasts)
            .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    /** Badge per podcast uuid; the stats query only runs while a badge is on. */
    @OptIn(ExperimentalCoroutinesApi::class)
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
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyMap())

    fun cyclePodcastSort() {
        viewModelScope.launch { libraryPrefs.cyclePodcastSort() }
    }

    fun togglePodcastDirection() {
        viewModelScope.launch { libraryPrefs.togglePodcastDirection() }
    }

    private var refreshedThisSession = false
    private var lastQueueSyncMs = 0L

    /** Re-sync the queue whenever Home comes back on screen (throttled). */
    override fun onScreenShow(screen: com.thelightphone.sdk.SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        // A tunnel config uploaded through Tool Manager is read and deleted as soon as the tool is open.
        viewModelScope.launch(Dispatchers.IO) { AppGraph.importTunnelUploadIfRunning() }
        val now = System.currentTimeMillis()
        if (now - lastQueueSyncMs < 30_000) return
        lastQueueSyncMs = now
        viewModelScope.launch { upNextQueue.sync() }
    }

    init {
        viewModelScope.launch {
            authRepository.restore()
            authRepository.authState.collect { state ->
                // Sign-out can come from Settings or an expired session, so the
                // next sign-in has to refresh no matter where this one ended.
                if (state is AuthState.SignedOut) refreshedThisSession = false
                if (state is AuthState.SignedIn && !refreshedThisSession) {
                    refreshedThisSession = true
                    // Queue sync first: it's one cheap call and drives the
                    // PLAYING affordance; the full library refresh can take
                    // a while on a large account.
                    launch { upNextQueue.sync() }
                    libraryRepository.refresh()
                }
            }
        }
    }

    fun refresh() {
        viewModelScope.launch { libraryRepository.refresh() }
    }

    fun signOut() {
        viewModelScope.launch {
            authRepository.signOut()
        }
    }
}

@InitialScreen
class HomeScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, HomeViewModel>(sealedActivity) {

    override val viewModelClass: Class<HomeViewModel>
        get() = HomeViewModel::class.java

    override fun createViewModel(): HomeViewModel {
        // Touch the download manager at startup: its init recovers
        // interrupted downloads and sweeps orphaned files.
        AppGraph.downloadManager(lightContext)
        AppGraph.tunnelConfigStore(lightContext)
        return HomeViewModel(
            AppGraph.authRepository(lightContext),
            AppGraph.libraryRepository(lightContext),
            AppGraph.libraryPrefs(lightContext),
            AppGraph.playbackController(lightContext),
            AppGraph.upNextQueue(lightContext),
        )
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val authState by viewModel.authState.collectAsState()
        val refreshState by viewModel.refreshState.collectAsState()
        val podcasts by viewModel.podcasts.collectAsState()
        val podcastOrder by viewModel.podcastOrder.collectAsState()
        val badges by viewModel.badges.collectAsState()
        val showPlaying by viewModel.showPlaying.collectAsState()

        LightTheme(colors = themeColors) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    // Home is the top: an edge swipe has nowhere to go back to, but
                    // it still mustn't fall through as a tap on the show underneath.
                    .swipeBack {}
                    .background(LightThemeTokens.colors.background),
            ) {
                LightTopBar(
                    leftButton = if (showPlaying) {
                        LightBarButton.Text(
                            text = "PLAYING",
                            onClick = { navigateTo(screenFactory = { PlayerScreen(it) }) },
                        )
                    } else {
                        null
                    },
                    center = LightTopBarCenter.Text(TOOL_NAME),
                    rightButton = LightBarButton.Text(
                        text = "SETTINGS",
                        onClick = { navigateTo(screenFactory = { SettingsScreen(it) }) },
                    ),
                    modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                )

                when (authState) {
                    is AuthState.Unknown -> Unit

                    is AuthState.SignedOut -> SignedOutContent()

                    is AuthState.SignedIn -> SignedInContent(
                        podcasts = podcasts,
                        podcastOrder = podcastOrder,
                        badges = badges,
                        refreshState = refreshState,
                    )
                }
            }
        }
    }

    @Composable
    private fun SignedOutContent() {
        LightText(
            text = "A quiet podcast tool. Sign in with your Pocket Casts account.",
            variant = LightTextVariant.Copy,
            lighten = true,
            modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
        )
        LightText(
            text = "SIGN IN",
            variant = LightTextVariant.Heading,
            modifier = Modifier
                .fillMaxWidth()
                .lightClickable { navigateTo(screenFactory = { SignInScreen(it) }) }
                .padding(1f.gridUnitsAsDp()),
        )
    }

    @Composable
    private fun SignedInContent(
        podcasts: List<PodcastEntity>,
        podcastOrder: PodcastOrder,
        badges: Map<String, PodcastBadge>,
        refreshState: RefreshState,
    ) {
        if (refreshState is RefreshState.Failed) {
            LightText(
                text = refreshState.message,
                variant = LightTextVariant.Detail,
                modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
            )
        }

        if (podcasts.isEmpty() && refreshState is RefreshState.Refreshing) {
            LightText(
                text = "Syncing your library…",
                variant = LightTextVariant.Copy,
                lighten = true,
                modifier = Modifier.padding(1f.gridUnitsAsDp()),
            )
            return
        }

        LazyColumn(state = viewModel.listState) {
            // Home is podcasts only; a Now Playing surface (current episode +
            // queue) arrives with the player and navigates from the top bar.
            item {
                PodcastsHeader(
                    order = podcastOrder,
                    onCycleSort = viewModel::cyclePodcastSort,
                    onToggleDirection = viewModel::togglePodcastDirection,
                )
            }
            if (podcasts.isEmpty()) {
                item {
                    LightText(
                        text = "No subscriptions found on this account.",
                        variant = LightTextVariant.Copy,
                        lighten = true,
                        modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
                    )
                }
            }
            items(podcasts, key = { it.uuid }) { podcast ->
                PodcastRow(podcast, badges[podcast.uuid]) {
                    navigateTo(
                        screenFactory = { EpisodeListScreen(it, podcast.uuid, podcast.title) },
                    )
                }
            }

        }
    }
}

/** "PODCASTS · NAME A-Z": the field and the direction are separate tap targets. */
@Composable
private fun PodcastsHeader(
    order: PodcastOrder,
    onCycleSort: () -> Unit,
    onToggleDirection: () -> Unit,
) {
    val (field, direction) = order.labels()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp()).padding(horizontal = 1f.gridUnitsAsDp()),
    ) {
        LightText(text = "PODCASTS ·", variant = LightTextVariant.Detail, lighten = true)
        HeaderControl(field, onCycleSort)
        HeaderControl(direction, onToggleDirection)
    }
}

/** At least 48dp each way so the two side-by-side targets never share a tap. */
@Composable
private fun HeaderControl(label: String, onClick: () -> Unit) {
    LightText(
        text = label,
        variant = LightTextVariant.Detail,
        modifier = Modifier
            .lightClickable(onClick = onClick)
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            // Start-aligned so a short label like "A-Z" doesn't drift away from its neighbour.
            .wrapContentSize(Alignment.CenterStart)
            .padding(horizontal = 0.5f.gridUnitsAsDp()),
    )
}

/** Inverted pill: theme content color behind the number, so it flips with light and dark. */
@Composable
private fun CountBubble(label: String) {
    val colors = LightThemeTokens.colors
    LightText(
        text = label,
        variant = LightTextVariant.Detail,
        color = colors.background,
        modifier = Modifier
            .padding(start = 0.5f.gridUnitsAsDp())
            .background(colors.content, RoundedCornerShape(percent = 50))
            .padding(horizontal = 0.4f.gridUnitsAsDp()),
    )
}

@Composable
private fun BadgeDot() {
    Box(
        modifier = Modifier
            .padding(start = 0.5f.gridUnitsAsDp())
            .size(0.4f.gridUnitsAsDp())
            .background(LightThemeTokens.colors.content, CircleShape)
            .semantics { contentDescription = "Latest episode unplayed" },
    )
}

@Composable
private fun PodcastRow(podcast: PodcastEntity, badge: PodcastBadge?, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.5f.gridUnitsAsDp()),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // The title gives up width to the badge, never the other way round.
            LightText(
                text = podcast.title,
                variant = LightTextVariant.Copy,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            when (badge) {
                is PodcastBadge.Count -> CountBubble(badge.label)
                PodcastBadge.Dot -> BadgeDot()
                null -> Unit
            }
        }
        LightText(
            text = if (podcast.author.isBlank()) {
                "${podcast.episodeCount} episodes"
            } else {
                "${podcast.author} · ${podcast.episodeCount} episodes"
            },
            variant = LightTextVariant.Detail,
            lighten = true,
            maxLines = 1,
        )
    }
}
