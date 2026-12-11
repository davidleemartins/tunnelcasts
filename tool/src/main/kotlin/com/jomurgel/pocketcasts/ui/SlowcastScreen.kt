package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.jomurgel.pocketcasts.AppGraph
import com.jomurgel.pocketcasts.playback.PlayerHandle
import com.jomurgel.pocketcasts.playback.detachedSpeechHandle
import com.jomurgel.pocketcasts.ui.components.MiniPlayer
import com.jomurgel.pocketcasts.ui.components.StreamPrompt
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.audio.DefaultLightAudio
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import kotlinx.coroutines.flow.SharingStarted

/**
 * How a screen's view model shares what it watches: only while the screen is
 * showing, with a few seconds' grace for a quick back-and-forth. The SDK keeps
 * view models alive under the screens stacked on top of them, and a covered
 * screen re-running its queries on every database write costs battery for
 * nothing. The last value is kept, so coming back shows it straight away.
 */
internal val WhileShown: SharingStarted = SharingStarted.WhileSubscribed(5_000)

/**
 * What every screen shares: the theme, swipe-back, the mini-player
 * at the foot, and a layer above it all for panels.
 */
abstract class SlowcastScreen<VM : LightViewModel<Unit>>(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, VM>(sealedActivity) {

    private val sealed = sealedActivity
    private val audio by lazy { DefaultLightAudio(sealed) }

    protected fun newPlayerHandle(): PlayerHandle = detachedSpeechHandle(audio)

    protected fun openPlayer() {
        navigateTo(screenFactory = { PlayerScreen(it) })
    }

    private val gate by lazy { AppGraph.streamGate(lightContext) }

    // The streaming prompt sits over whatever screen asked; back closes it first.
    override fun goBack(result: Unit?) {
        if (gate.cancel()) return
        super.goBack(result)
    }

    /**
     * [onSwipeBack] is what an edge swipe does. Home has nowhere to go back
     * to but still passes one, so the swipe never lands as a tap underneath.
     */
    @Composable
    protected fun Frame(
        topBar: @Composable () -> Unit,
        modifier: Modifier = Modifier,
        onSwipeBack: () -> Unit = { goBack(null) },
        showMiniPlayer: Boolean = true,
        overlay: @Composable BoxScope.() -> Unit = {},
        content: @Composable ColumnScope.() -> Unit,
    ) {
        val themeColors by LightThemeController.colors.collectAsState()
        LightTheme(colors = themeColors) {
            Box(
                modifier = modifier
                    .fillMaxSize()
                    .swipeBack(onSwipeBack)
                    .background(LightThemeTokens.colors.background),
            ) {
                Column(Modifier.fillMaxSize()) {
                    topBar()
                    Column(Modifier.weight(1f).fillMaxWidth(), content = content)
                    if (showMiniPlayer) MiniPlayerBar()
                }
                overlay()
                StreamPromptLayer()
            }
        }
    }

    @Composable
    private fun StreamPromptLayer() {
        val asking by gate.asking.collectAsState()
        if (asking) {
            StreamPrompt(
                onStream = { gate.stream(dontAskAgain = false) },
                onStreamAlways = { gate.stream(dontAskAgain = true) },
                onCancel = { gate.cancel() },
            )
        }
    }

    @Composable
    private fun MiniPlayerBar() {
        val model = AppGraph.miniPlayer(lightContext)
        val state by model.state.collectAsState()
        val ui = state ?: return
        MiniPlayer(
            title = ui.title,
            subtitle = ui.subtitle,
            progress = ui.progress,
            playing = ui.playing,
            onOpen = ::openPlayer,
            onPlayPause = { model.playPause(::newPlayerHandle, onUnavailable = ::openPlayer) },
        )
    }
}
