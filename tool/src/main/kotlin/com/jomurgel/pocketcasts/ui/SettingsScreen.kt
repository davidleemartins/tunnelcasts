package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewModelScope
import com.jomurgel.pocketcasts.AppGraph
import com.jomurgel.pocketcasts.NOT_AFFILIATED
import com.jomurgel.pocketcasts.TOOL_NAME
import com.jomurgel.pocketcasts.TOOL_VERSION
import com.jomurgel.pocketcasts.data.AuthRepository
import com.jomurgel.pocketcasts.data.AuthState
import com.jomurgel.pocketcasts.data.BadgeMode
import com.jomurgel.pocketcasts.data.DownloadManager
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.PodcastsView
import com.jomurgel.pocketcasts.data.artwork.ArtworkRepository
import com.jomurgel.pocketcasts.data.RefreshState
import com.jomurgel.pocketcasts.data.StreamOnMetered
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.jomurgel.pocketcasts.playback.SPEED_PRESETS
import com.jomurgel.pocketcasts.ui.components.BarAction
import com.jomurgel.pocketcasts.ui.components.RowEnd
import com.jomurgel.pocketcasts.ui.components.SectionLabel
import com.jomurgel.pocketcasts.ui.components.SettingsRow
import com.jomurgel.pocketcasts.ui.components.SlowIcons
import com.jomurgel.pocketcasts.ui.components.SlowLogo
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
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The two settings that destroy something take a second tap within a few seconds. */
enum class Confirming { CLEAR_DOWNLOADS, CLEAR_ARTWORK, SIGN_OUT }

class SettingsViewModel(
    private val authRepository: AuthRepository,
    private val downloadManager: DownloadManager,
    private val libraryRepository: LibraryRepository,
    private val libraryPrefs: LibraryPrefs,
    private val upNextQueue: UpNextQueue,
    private val artwork: ArtworkRepository,
) : LightViewModel<Unit>() {

    val authState = authRepository.authState
    val refreshState = libraryRepository.refreshState
    val refreshedAt = libraryRepository.refreshedAt.stateIn(viewModelScope, SharingStarted.Lazily, null)
    val downloadBytes = downloadManager.downloads
        .map { list -> list.sumOf { it.bytes } }
        .stateIn(viewModelScope, SharingStarted.Lazily, 0L)
    val badgeMode = libraryPrefs.badgeMode.stateIn(viewModelScope, SharingStarted.Lazily, BadgeMode.OFF)
    val autoShowPlayer = libraryPrefs.autoShowPlayer.stateIn(viewModelScope, SharingStarted.Lazily, true)
    val defaultSpeed = libraryPrefs.defaultSpeed.stateIn(viewModelScope, SharingStarted.Lazily, 1.0f)
    val streamOnMetered = libraryPrefs.streamOnMetered
        .stateIn(viewModelScope, SharingStarted.Lazily, StreamOnMetered.ASK)

    val showArtwork = libraryPrefs.showArtwork.stateIn(viewModelScope, SharingStarted.Lazily, false)
    val podcastsView = libraryPrefs.podcastsView.stateIn(viewModelScope, SharingStarted.Lazily, PodcastsView.LIST)

    /** Space the covers take, counted again whenever one changes. */
    val artworkBytes = artwork.changes
        .map { withContext(Dispatchers.IO) { artwork.bytesOnDisk() } }
        .stateIn(viewModelScope, SharingStarted.Lazily, 0L)

    fun toggleShowArtwork() {
        viewModelScope.launch { libraryPrefs.toggleShowArtwork() }
    }

    fun cyclePodcastsView() {
        val views = PodcastsView.entries
        val next = views[(views.indexOf(podcastsView.value) + 1) % views.size]
        viewModelScope.launch { libraryPrefs.setPodcastsView(next) }
    }

    fun tapClearArtwork() = confirm.tap(Confirming.CLEAR_ARTWORK) {
        viewModelScope.launch { artwork.clearAll() }
    }

    fun cycleBadgeMode() {
        viewModelScope.launch { libraryPrefs.cycleBadgeMode() }
    }

    fun toggleAutoShowPlayer() {
        viewModelScope.launch { libraryPrefs.toggleAutoShowPlayer() }
    }

    fun cycleDefaultSpeed() {
        val next = SPEED_PRESETS[(SPEED_PRESETS.indexOf(defaultSpeed.value) + 1).mod(SPEED_PRESETS.size)]
        viewModelScope.launch { libraryPrefs.setDefaultSpeed(next) }
    }

    fun cycleStreamOnMetered() {
        val values = StreamOnMetered.entries
        val next = values[(values.indexOf(streamOnMetered.value) + 1) % values.size]
        viewModelScope.launch { libraryPrefs.setStreamOnMetered(next) }
    }

    /** Full account refresh, matching the official app's "Refresh Now". */
    fun refreshNow() {
        viewModelScope.launch { upNextQueue.sync() }
        viewModelScope.launch { libraryRepository.refresh() }
    }

    private val confirm = TwoTap<Confirming>(viewModelScope)
    val confirming = confirm.armed

    fun tapClearDownloads() = confirm.tap(Confirming.CLEAR_DOWNLOADS) {
        viewModelScope.launch { downloadManager.clearAll() }
    }

    private val _signOut = MutableStateFlow(SignOutState.IDLE)
    val signOut = _signOut.asStateFlow()

    fun tapSignOut() = confirm.tap(Confirming.SIGN_OUT) {
        if (_signOut.value == SignOutState.IDLE) {
            _signOut.value = SignOutState.RUNNING
            viewModelScope.launch {
                authRepository.signOut()
                _signOut.value = SignOutState.DONE
            }
        }
    }
}

enum class SignOutState { IDLE, RUNNING, DONE }

class SettingsScreen(sealedActivity: SealedLightActivity) : SlowcastScreen<SettingsViewModel>(sealedActivity) {

    override val viewModelClass: Class<SettingsViewModel>
        get() = SettingsViewModel::class.java

    override fun createViewModel() = SettingsViewModel(
        AppGraph.authRepository(lightContext),
        AppGraph.downloadManager(lightContext),
        AppGraph.libraryRepository(lightContext),
        AppGraph.libraryPrefs(lightContext),
        AppGraph.upNextQueue(lightContext),
        AppGraph.artwork(lightContext),
    )

    @Composable
    override fun Content() {
        val authState by viewModel.authState.collectAsState()
        val refreshState by viewModel.refreshState.collectAsState()
        val refreshedAt by viewModel.refreshedAt.collectAsState()
        val downloadBytes by viewModel.downloadBytes.collectAsState()
        val badgeMode by viewModel.badgeMode.collectAsState()
        val showArtwork by viewModel.showArtwork.collectAsState()
        val podcastsView by viewModel.podcastsView.collectAsState()
        val artworkBytes by viewModel.artworkBytes.collectAsState()
        val autoShowPlayer by viewModel.autoShowPlayer.collectAsState()
        val defaultSpeed by viewModel.defaultSpeed.collectAsState()
        val streamOnMetered by viewModel.streamOnMetered.collectAsState()
        val confirming by viewModel.confirming.collectAsState()
        val signOut by viewModel.signOut.collectAsState()

        // Leaving any sooner would take the view model, and the sign-out it is running, with it.
        LaunchedEffect(signOut) { if (signOut == SignOutState.DONE) goBack(null) }

        Frame(
            // Settings is a place to change things, not to keep listening; the comps leave the bar off.
            showMiniPlayer = false,
            topBar = {
                TopBar(
                    title = "Settings",
                    left = BarAction.Icon(SlowIcons.BACK, "Back") { goBack(null) },
                    right = null,
                )
            },
        ) {
            LightScrollView(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                scrollBarPosition = LightScrollBarPosition.Inside,
            ) {
                val email = (authState as? AuthState.SignedIn)?.email
                Column(Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp(), bottom = 24.lp3Dp())) {
                    SlowText(email ?: "Not signed in", SlowStyle.TITLE, maxLines = 1)
                    val synced = if (refreshState is RefreshState.Refreshing) {
                        "Syncing…"
                    } else {
                        syncedLabel(refreshedAt, System.currentTimeMillis())
                    }
                    val saved = "${formatBytes(downloadBytes)} saved".takeIf { downloadBytes > 0 }
                    listOfNotNull(synced, saved).takeIf { it.isNotEmpty() }?.let {
                        SlowText(it.joinToString(" · "), SlowStyle.META, secondary = true, maxLines = 1)
                    }
                    (refreshState as? RefreshState.Failed)?.let {
                        SlowText(it.message, SlowStyle.META, secondary = true)
                    }
                }

                SectionLabel("LIBRARY")
                SettingsRow("Show artwork", viewModel::toggleShowArtwork, end = RowEnd.Toggle(showArtwork))
                // The grids need covers, so the choice only shows with them on.
                if (showArtwork) {
                    SettingsRow("Podcasts view", viewModel::cyclePodcastsView, end = RowEnd.Value(podcastsView.label.uppercase()))
                }
                SettingsRow("Badge", viewModel::cycleBadgeMode, end = RowEnd.Value(badgeMode.label))

                SectionLabel("PLAYBACK")
                SettingsRow("Default speed", viewModel::cycleDefaultSpeed, end = RowEnd.Value(formatSpeed(defaultSpeed)))
                SettingsRow("Auto-show player", viewModel::toggleAutoShowPlayer, end = RowEnd.Toggle(autoShowPlayer))

                SectionLabel("STORAGE AND DATA")
                SettingsRow(
                    label = if (confirming == Confirming.CLEAR_DOWNLOADS) "Tap again to clear" else "Downloads",
                    onClick = viewModel::tapClearDownloads,
                    end = RowEnd.Value(if (downloadBytes > 0) formatBytes(downloadBytes) else "NONE"),
                    enabled = downloadBytes > 0,
                )
                if (artworkBytes > 0) {
                    SettingsRow(
                        label = if (confirming == Confirming.CLEAR_ARTWORK) "Tap again to clear" else "Artwork",
                        onClick = viewModel::tapClearArtwork,
                        end = RowEnd.Value(formatBytes(artworkBytes)),
                    )
                }
                SettingsRow(
                    label = "Stream on mobile data",
                    onClick = viewModel::cycleStreamOnMetered,
                    end = RowEnd.Value(streamOnMetered.label),
                )

                if (email != null) {
                    SectionLabel("ACCOUNT")
                    SettingsRow(
                        label = if (refreshState is RefreshState.Refreshing) "Refreshing…" else "Refresh now",
                        onClick = viewModel::refreshNow,
                    )
                    SettingsRow(
                        label = when {
                            signOut != SignOutState.IDLE -> "Signing out…"
                            confirming == Confirming.SIGN_OUT -> "Tap again to sign out"
                            else -> "Sign out"
                        },
                        onClick = viewModel::tapSignOut,
                        enabled = signOut == SignOutState.IDLE,
                    )
                }

                Row(
                    modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp(), top = 48.lp3Dp(), bottom = 40.lp3Dp()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(28.lp3Dp()),
                ) {
                    SlowLogo(widthPx = 101)
                    Column {
                        SlowText("$TOOL_NAME $TOOL_VERSION", SlowStyle.META)
                        SlowText(NOT_AFFILIATED, SlowStyle.FINE, secondary = true)
                    }
                }
            }
        }
    }
}
