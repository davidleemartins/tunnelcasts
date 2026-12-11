package com.jomurgel.pocketcasts.ui

import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.isDownloaded
import com.jomurgel.pocketcasts.playback.PlayNowResult
import com.jomurgel.pocketcasts.playback.PlaybackController
import com.jomurgel.pocketcasts.playback.PlayerHandle
import com.jomurgel.pocketcasts.playback.tunnelWontStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * What a play button does on an episode row or the episode screen, so every
 * list behaves the same. Held by the screen's view model, on its scope.
 */
class PlayControl(
    private val controller: PlaybackController,
    private val libraryPrefs: LibraryPrefs,
    private val gate: StreamGate,
    private val scope: CoroutineScope,
) {
    /** The episode whose button shows pause. */
    val playingUuid: StateFlow<String?> = combine(controller.nowPlaying, controller.isPlaying) { playing, isPlaying ->
        playing?.episodeUuid?.takeIf { isPlaying }
    }.stateIn(scope, WhileShown, null)

    private val _openPlayer = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Fires when a play started an episode and the player should open. */
    val openPlayer: SharedFlow<Unit> = _openPlayer.asSharedFlow()

    private val _failure = MutableStateFlow<String?>(null)

    /** Why the last play didn't start, until the next one. */
    val failure: StateFlow<String?> = _failure.asStateFlow()

    /** Pause or resume the episode loaded, or start this one. */
    fun play(episode: EpisodeEntity, show: String, newHandle: () -> PlayerHandle) {
        _failure.value = null
        val loaded = controller.nowPlaying.value?.episodeUuid == episode.uuid
        if (loaded && controller.isPlaying.value) {
            controller.togglePlayPause()
            return
        }
        scope.launch {
            gate.guard(episode.isDownloaded || controller.tunnelWontStream(episode)) { // Tunnelcasts: playNow says why it can't play
                if (loaded) {
                    controller.togglePlayPause()
                    return@guard
                }
                when (val result = controller.playNow(episode, show, newHandle)) {
                    is PlayNowResult.Failed -> _failure.value = result.message
                    PlayNowResult.Started -> if (libraryPrefs.autoShowPlayer.first()) _openPlayer.emit(Unit)
                    PlayNowResult.AlreadyPlaying -> Unit
                }
            }
        }
    }
}
