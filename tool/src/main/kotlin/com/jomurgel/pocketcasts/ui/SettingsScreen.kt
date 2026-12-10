package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import com.jomurgel.pocketcasts.data.RefreshState
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SettingsViewModel(
    private val authRepository: AuthRepository,
    private val downloadManager: DownloadManager,
    private val libraryRepository: LibraryRepository,
    private val libraryPrefs: LibraryPrefs,
    private val upNextQueue: UpNextQueue,
) : LightViewModel<Unit>() {

    val authState = authRepository.authState
    val refreshState = libraryRepository.refreshState
    val badgeMode = libraryPrefs.badgeMode.stateIn(viewModelScope, SharingStarted.Lazily, BadgeMode.OFF)
    val autoShowPlayer = libraryPrefs.autoShowPlayer.stateIn(viewModelScope, SharingStarted.Lazily, true)

    fun toggleAutoShowPlayer() {
        viewModelScope.launch { libraryPrefs.toggleAutoShowPlayer() }
    }

    fun cycleBadgeMode() {
        viewModelScope.launch { libraryPrefs.cycleBadgeMode() }
    }

    /** Full account refresh, matching the official app's "Refresh Now". */
    fun refreshNow() {
        viewModelScope.launch { upNextQueue.sync() }
        viewModelScope.launch { libraryRepository.refresh() }
    }

    private val _storageBytes = MutableStateFlow(0L)
    val storageBytes = _storageBytes.asStateFlow()

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        refreshStorage()
    }

    fun clearDownloads() {
        viewModelScope.launch {
            downloadManager.clearAll()
            refreshStorage()
        }
    }

    private val _signOut = MutableStateFlow(SignOutState.IDLE)
    val signOut = _signOut.asStateFlow()

    fun signOut() {
        if (_signOut.value != SignOutState.IDLE) return
        _signOut.value = SignOutState.RUNNING
        viewModelScope.launch {
            authRepository.signOut()
            _signOut.value = SignOutState.DONE
        }
    }

    private fun refreshStorage() {
        viewModelScope.launch { _storageBytes.value = downloadManager.storageBytes() }
    }
}

enum class SignOutState { IDLE, RUNNING, DONE }

class SettingsScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, SettingsViewModel>(sealedActivity) {

    override val viewModelClass: Class<SettingsViewModel>
        get() = SettingsViewModel::class.java

    override fun createViewModel() = SettingsViewModel(
        AppGraph.authRepository(lightContext),
        AppGraph.downloadManager(lightContext),
        AppGraph.libraryRepository(lightContext),
        AppGraph.libraryPrefs(lightContext),
        AppGraph.upNextQueue(lightContext),
    )

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val authState by viewModel.authState.collectAsState()
        val storageBytes by viewModel.storageBytes.collectAsState()
        val refreshState by viewModel.refreshState.collectAsState()
        val signOut by viewModel.signOut.collectAsState()
        val badgeMode by viewModel.badgeMode.collectAsState()
        val autoShowPlayer by viewModel.autoShowPlayer.collectAsState()

        // Leaving any sooner would take the view model, and the sign-out it is running, with it.
        LaunchedEffect(signOut) { if (signOut == SignOutState.DONE) goBack(null) }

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
                    center = LightTopBarCenter.Text("Settings"),
                    rightButton = null,
                    modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                )

                // With the footer, the rows run past the bottom of the screen
                // (sooner with a refresh error showing), so they scroll.
                LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    val signedInAs = (authState as? AuthState.SignedIn)?.email
                    LightText(
                        text = signedInAs?.let { "Signed in as $it" } ?: "Not signed in",
                        variant = LightTextVariant.Copy,
                        modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
                    )
                    LightText(
                        text = "Downloads: ${formatBytes(storageBytes)}",
                        variant = LightTextVariant.Detail,
                        lighten = true,
                        modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.5f.gridUnitsAsDp()),
                    )

                    SettingsAction("BADGE: ${badgeMode.label}") { viewModel.cycleBadgeMode() }
                    SettingsAction("AUTO-SHOW PLAYER: ${if (autoShowPlayer) "ON" else "OFF"}") {
                        viewModel.toggleAutoShowPlayer()
                    }
                    if (signedInAs != null) {
                        SettingsAction(
                            if (refreshState is RefreshState.Refreshing) "REFRESHING…" else "REFRESH NOW",
                        ) { viewModel.refreshNow() }
                        if (refreshState is RefreshState.Failed) {
                            LightText(
                                text = (refreshState as RefreshState.Failed).message,
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
                            )
                        }
                    }
                    SettingsAction("TUNNEL") { navigateTo(screenFactory = { TunnelScreen(it) }) } // Tunnelcasts
                    SettingsAction("CLEAR DOWNLOADS") { viewModel.clearDownloads() }
                    if (signOut != SignOutState.IDLE) {
                        SettingsAction("SIGNING OUT…") {}
                    } else if (signedInAs != null) {
                        SettingsAction("SIGN OUT") { viewModel.signOut() }
                    }
                    LightText(
                        text = "$TOOL_NAME $TOOL_VERSION",
                        variant = LightTextVariant.Detail,
                        modifier = Modifier.padding(start = 1f.gridUnitsAsDp(), end = 1f.gridUnitsAsDp(), top = 1f.gridUnitsAsDp()),
                    )
                    LightText(
                        text = NOT_AFFILIATED,
                        variant = LightTextVariant.Detail,
                        lighten = true,
                        modifier = Modifier.padding(start = 1f.gridUnitsAsDp(), end = 1f.gridUnitsAsDp(), bottom = 1f.gridUnitsAsDp()),
                    )
                }
            }
        }
    }

    @Composable
    private fun SettingsAction(label: String, onClick: () -> Unit) {
        LightText(
            text = label,
            variant = LightTextVariant.Heading,
            modifier = Modifier
                .fillMaxWidth()
                .lightClickable(onClick = onClick)
                .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
        )
    }
}

internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1_000_000_000.0)
    bytes >= 1_000_000 -> "%.0f MB".format(bytes / 1_000_000.0)
    bytes >= 1_000 -> "%.0f KB".format(bytes / 1_000.0)
    else -> "$bytes B"
}
