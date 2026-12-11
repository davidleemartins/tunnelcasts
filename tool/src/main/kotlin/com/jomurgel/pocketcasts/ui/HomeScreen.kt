package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.viewModelScope
import com.jomurgel.pocketcasts.AppGraph
import com.jomurgel.pocketcasts.TOOL_NAME
import com.jomurgel.pocketcasts.data.AuthRepository
import com.jomurgel.pocketcasts.data.AuthState
import com.jomurgel.pocketcasts.data.BadgeMode
import com.jomurgel.pocketcasts.data.DownloadManager
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.RefreshState
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.jomurgel.pocketcasts.ui.components.BarAction
import com.jomurgel.pocketcasts.ui.components.NewDot
import com.jomurgel.pocketcasts.ui.components.SlowIcons
import com.jomurgel.pocketcasts.ui.components.TopBar
import com.jomurgel.pocketcasts.ui.theme.SlowStyle
import com.jomurgel.pocketcasts.ui.theme.SlowText
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModel(
    private val authRepository: AuthRepository,
    private val libraryRepository: LibraryRepository,
    libraryPrefs: LibraryPrefs,
    downloadManager: DownloadManager,
    private val upNextQueue: UpNextQueue,
) : LightViewModel<Unit>() {

    val authState = authRepository.authState
    val refreshState = libraryRepository.refreshState

    /**
     * Set while Sign in is open over Home. Coming back still signed out means
     * the person backed out of signing in, and with nothing to show without
     * an account, the tool closes rather than opening Sign in again.
     */
    var signInOpen = false

    val podcasts: StateFlow<IndexValue> = libraryPrefs.badgeMode
        .flatMapLatest { mode ->
            // The badge query only runs while a badge is on.
            if (mode == BadgeMode.OFF) {
                libraryRepository.podcasts.map { podcastsValue(mode, it.size, emptyList()) }
            } else {
                combine(libraryRepository.podcasts, libraryRepository.badgeStats) { shows, stats ->
                    podcastsValue(mode, shows.size, stats)
                }
            }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, WhileShown, IndexValue(""))

    val libraryEmpty: StateFlow<Boolean> = libraryRepository.podcasts
        .map { it.isEmpty() }
        .stateIn(viewModelScope, WhileShown, false)

    val inProgress: StateFlow<IndexValue> = libraryRepository.inProgressCount
        .map { IndexValue(it.toString()) }
        .stateIn(viewModelScope, WhileShown, IndexValue(""))

    val starred: StateFlow<IndexValue> = libraryRepository.starredCount
        .map { IndexValue(it.toString()) }
        .stateIn(viewModelScope, WhileShown, IndexValue(""))

    val downloads: StateFlow<IndexValue> = downloadManager.downloads
        .map { list -> downloadsValue(list.sumOf { it.bytes }) }
        .stateIn(viewModelScope, WhileShown, IndexValue(""))

    val upNext: StateFlow<IndexValue> = upNextQueue.queue
        .flatMapLatest { queue ->
            libraryRepository.observeEpisodes(queue.map { it.episodeUuid })
                .map { episodes -> upNextValue(queue, episodes.associateBy { it.uuid }) }
        }
        .stateIn(viewModelScope, WhileShown, IndexValue(""))

    private var refreshedThisSession = false
    private var lastQueueSyncMs = 0L

    /**
     * Re-sync the queue whenever Home comes back on screen (throttled). A
     * refresh that failed, say on a launch with no connection, gets another
     * go too, so its error doesn't sit on Home for the rest of the session.
     */
    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        // Tunnelcasts: a tunnel config uploaded through Tool Manager is read and deleted as soon as the tool is open.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { com.jomurgel.pocketcasts.TunnelcastsGraph.importTunnelUploadIfRunning() }
        val now = System.currentTimeMillis()
        if (now - lastQueueSyncMs < 30_000) return
        lastQueueSyncMs = now
        viewModelScope.launch { upNextQueue.sync() }
        if (libraryRepository.refreshState.value is RefreshState.Failed) {
            viewModelScope.launch { libraryRepository.refresh() }
        }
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
                    // mini-player; the full library refresh can take a while
                    // on a large account.
                    launch { upNextQueue.sync() }
                    libraryRepository.refresh()
                }
            }
        }
    }
}

@InitialScreen
class HomeScreen(sealedActivity: SealedLightActivity) : SlowcastScreen<HomeViewModel>(sealedActivity) {

    override val viewModelClass: Class<HomeViewModel>
        get() = HomeViewModel::class.java

    override fun createViewModel(): HomeViewModel {
        // Touch the download manager at startup: its init recovers
        // interrupted downloads and sweeps orphaned files.
        val downloads = AppGraph.downloadManager(lightContext)
        // And the covers, whose upkeep runs from the moment they're built.
        AppGraph.artwork(lightContext)
        return HomeViewModel(
            AppGraph.authRepository(lightContext),
            AppGraph.libraryRepository(lightContext),
            AppGraph.libraryPrefs(lightContext),
            downloads,
            AppGraph.upNextQueue(lightContext),
        )
    }

    @Composable
    override fun Content() {
        val authState by viewModel.authState.collectAsState()

        // The composition restarts each time Home comes back on screen, so
        // this also sees the return from Sign in.
        LaunchedEffect(authState) {
            when (authState) {
                is AuthState.SignedOut -> if (viewModel.signInOpen) {
                    goBack(null)
                } else {
                    viewModel.signInOpen = true
                    navigateTo(screenFactory = { SignInScreen(it) })
                }
                is AuthState.SignedIn -> viewModel.signInOpen = false
                AuthState.Unknown -> Unit
            }
        }

        Frame(
            // Home is the top: an edge swipe has nowhere to go back to.
            onSwipeBack = {},
            showMiniPlayer = authState is AuthState.SignedIn,
            topBar = {
                TopBar(
                    title = TOOL_NAME,
                    // Search sits on the left once it ships.
                    left = null,
                    right = BarAction.Icon(SlowIcons.SETTINGS, "Settings") {
                        navigateTo(screenFactory = { SettingsScreen(it) })
                    },
                )
            },
        ) {
            if (authState is AuthState.SignedIn) SignedInContent()
        }
    }

    @Composable
    private fun SignedInContent() {
        val podcasts by viewModel.podcasts.collectAsState()
        val inProgress by viewModel.inProgress.collectAsState()
        val starred by viewModel.starred.collectAsState()
        val downloads by viewModel.downloads.collectAsState()
        val upNext by viewModel.upNext.collectAsState()
        val refreshState by viewModel.refreshState.collectAsState()
        val libraryEmpty by viewModel.libraryEmpty.collectAsState()

        IndexRow("Podcasts", podcasts, Modifier.padding(top = 20.lp3Dp())) {
            navigateTo(screenFactory = { PodcastsScreen(it) })
        }
        IndexRow("In progress", inProgress) {
            navigateTo(screenFactory = { EpisodeCollectionScreen(it, EpisodeCollection.IN_PROGRESS) })
        }
        IndexRow("Starred", starred) {
            navigateTo(screenFactory = { EpisodeCollectionScreen(it, EpisodeCollection.STARRED) })
        }
        IndexRow("Downloads", downloads) {
            navigateTo(screenFactory = { EpisodeCollectionScreen(it, EpisodeCollection.DOWNLOADS) })
        }
        IndexRow("Up Next", upNext) { navigateTo(screenFactory = { UpNextScreen(it) }) }

        val status = when (val state = refreshState) {
            is RefreshState.Failed -> state.message
            is RefreshState.Refreshing -> "Syncing your library…".takeIf { libraryEmpty }
            else -> null
        }
        status?.let {
            SlowText(
                text = it,
                style = SlowStyle.META,
                secondary = true,
                modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp(), top = 24.lp3Dp()),
            )
        }
    }
}

/** A 160 px Home row: the big light label, and its number across from it. */
@Composable
private fun IndexRow(label: String, value: IndexValue, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(160.lp3Dp())
            .lightClickable(role = Role.Button, onClick = onClick)
            .padding(start = 40.lp3Dp(), end = 80.lp3Dp()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(32.lp3Dp()),
    ) {
        SlowText(label, SlowStyle.DISPLAY, maxLines = 1, modifier = Modifier.weight(1f))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.lp3Dp())) {
            if (value.highlighted) NewDot()
            SlowText(value.text, SlowStyle.LABEL, secondary = !value.highlighted, maxLines = 1)
        }
    }
}
