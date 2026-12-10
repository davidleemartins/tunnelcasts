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
import com.jomurgel.pocketcasts.data.DownloadManager
import com.jomurgel.pocketcasts.data.EpisodeStateRepository
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.data.toQueueItem
import com.jomurgel.pocketcasts.playback.PlayNowResult
import com.jomurgel.pocketcasts.playback.PlaybackController
import com.jomurgel.pocketcasts.playback.detachedSpeechHandle
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.audio.DefaultLightAudio
import com.thelightphone.sdk.audio.LightAudio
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class EpisodeActionsViewModel(
    private val library: LibraryRepository,
    private val upNextQueue: UpNextQueue,
    private val downloadManager: DownloadManager,
    private val stateRepository: EpisodeStateRepository,
    private val controller: PlaybackController,
    private val libraryPrefs: LibraryPrefs,
    private val audio: LightAudio,
    private val episodeUuid: String,
) : LightViewModel<Unit>() {

    private val _episode = MutableStateFlow<EpisodeEntity?>(null)
    val episode = _episode.asStateFlow()

    private val _queued = MutableStateFlow<String?>(null)
    val queued = _queued.asStateFlow()

    init {
        viewModelScope.launch {
            library.observeEpisode(episodeUuid).collect { _episode.value = it }
        }
    }

    fun download() = downloadManager.enqueue(episodeUuid)

    fun toggleArchived() {
        val episode = _episode.value ?: return
        viewModelScope.launch {
            stateRepository.setArchived(episodeUuid, episode.podcastUuid, !episode.isArchived)
        }
    }

    fun toggleStarred() {
        val episode = _episode.value ?: return
        viewModelScope.launch {
            stateRepository.setStarred(episodeUuid, episode.podcastUuid, !episode.starred)
        }
    }

    fun togglePlayed() {
        val episode = _episode.value ?: return
        viewModelScope.launch {
            if (episode.playStatus == PlayStatus.COMPLETE) {
                controller.markUnplayed(episode)
            } else {
                controller.markPlayed(episode)
            }
        }
    }

    fun deleteDownload() {
        viewModelScope.launch { downloadManager.delete(episodeUuid) }
    }

    private val _openPlayer = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Fires once PLAY NOW has started an episode and the player should open. */
    val openPlayer = _openPlayer.asSharedFlow()

    fun playNow() {
        val episode = _episode.value ?: return
        viewModelScope.launch {
            val result = controller.playNow(episode, library.podcastTitle(episode.podcastUuid)) {
                detachedSpeechHandle(audio)
            }
            when {
                result is PlayNowResult.Failed -> _queued.value = result.message
                libraryPrefs.autoShowPlayer.first() -> _openPlayer.emit(Unit)
                else -> _queued.value = "Playing"
            }
        }
    }

    fun playNext() = queueAction("Queued next") { upNextQueue.playNext(it) }

    fun playLast() = queueAction("Queued last") { upNextQueue.playLast(it) }

    private fun queueAction(label: String, action: suspend (com.jomurgel.pocketcasts.data.QueueItem) -> Unit) {
        val episode = _episode.value ?: return
        viewModelScope.launch {
            action(episode.toQueueItem())
            _queued.value = label
            upNextQueue.sync()
        }
    }
}

/** Episode detail: play now, queue next/last, mark played, download, archive and star. */
class EpisodeActionsScreen(
    sealedActivity: SealedLightActivity,
    private val episodeUuid: String,
) : LightScreen<Unit, EpisodeActionsViewModel>(sealedActivity) {

    private val sealed = sealedActivity

    override val viewModelClass: Class<EpisodeActionsViewModel>
        get() = EpisodeActionsViewModel::class.java

    override fun createViewModel() = EpisodeActionsViewModel(
        AppGraph.libraryRepository(lightContext),
        AppGraph.upNextQueue(lightContext),
        AppGraph.downloadManager(lightContext),
        AppGraph.episodeStateRepository(lightContext),
        AppGraph.playbackController(lightContext),
        AppGraph.libraryPrefs(lightContext),
        DefaultLightAudio(sealed),
        episodeUuid,
    )

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val episode by viewModel.episode.collectAsState()
        val queued by viewModel.queued.collectAsState()

        LaunchedEffect(Unit) {
            viewModel.openPlayer.collect { navigateTo(screenFactory = { PlayerScreen(it) }) }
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
                    center = LightTopBarCenter.Text("Episode"),
                    rightButton = null,
                    modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                )

                val current = episode
                if (current == null) {
                    LightText(
                        text = "Episode not found.",
                        variant = LightTextVariant.Copy,
                        lighten = true,
                        modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
                    )
                    return@Column
                }

                // A long title wraps to several lines; without scrolling the
                // last actions would fall off the bottom of the screen.
                LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    LightText(
                        text = current.title,
                        variant = LightTextVariant.Heading,
                        maxLines = 4,
                        modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
                    )
                    LightText(
                        text = episodeDetailLine(current),
                        variant = LightTextVariant.Detail,
                        lighten = true,
                        modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.5f.gridUnitsAsDp()),
                    )
                    LightText(
                        text = downloadStatusLine(current),
                        variant = LightTextVariant.Detail,
                        lighten = true,
                        modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
                    )
                    TunnelEpisodeNote(com.jomurgel.pocketcasts.TunnelcastsGraph.tunnelShows(lightContext), current, AppGraph.downloadManager(lightContext)) // Tunnelcasts

                    queued?.let {
                        LightText(
                            text = it,
                            variant = LightTextVariant.Detail,
                            modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
                        )
                    }

                    ActionRow("PLAY NOW") { viewModel.playNow() }
                    ActionRow("PLAY NEXT") { viewModel.playNext() }
                    ActionRow("PLAY LAST") { viewModel.playLast() }
                    ActionRow(if (current.playStatus == PlayStatus.COMPLETE) "MARK UNPLAYED" else "MARK PLAYED") {
                        viewModel.togglePlayed()
                    }

                    ActionRow(if (current.isArchived) "UNARCHIVE" else "ARCHIVE") { viewModel.toggleArchived() }
                    ActionRow(if (current.starred) "UNSTAR" else "STAR") { viewModel.toggleStarred() }

                    when (current.downloadState) {
                        DownloadState.QUEUED -> ActionRow("QUEUED…") {}
                        DownloadState.DOWNLOADING ->
                            ActionRow("DOWNLOADING ${current.downloadProgress}%") {}
                        DownloadState.DONE -> ActionRow("DELETE DOWNLOAD") { viewModel.deleteDownload() }
                        DownloadState.FAILED -> ActionRow("RETRY DOWNLOAD") { viewModel.download() }
                        else -> ActionRow("DOWNLOAD") { viewModel.download() }
                    }
                }
            }
        }
    }

    @Composable
    private fun ActionRow(label: String, onClick: () -> Unit) {
        ActionRowImpl(label, onClick)
    }
}

internal fun downloadStatusLine(episode: EpisodeEntity): String = when (episode.downloadState) {
    DownloadState.QUEUED -> "Download queued"
    DownloadState.DOWNLOADING -> "Downloading… ${episode.downloadProgress}%"
    DownloadState.DONE -> "Downloaded — plays offline"
    DownloadState.FAILED -> "Download failed — will stream when played"
    else -> "Not downloaded — streams when played"
}

@androidx.compose.runtime.Composable
private fun ActionRowImpl(label: String, onClick: () -> Unit) {
        LightText(
            text = label,
            variant = LightTextVariant.Heading,
            modifier = Modifier
                .fillMaxWidth()
                .lightClickable(onClick = onClick)
                .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
        )
}
