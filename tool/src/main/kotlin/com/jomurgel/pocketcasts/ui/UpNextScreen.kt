package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.viewModelScope
import com.jomurgel.pocketcasts.AppGraph
import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.QueueItem
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.data.db.isDownloaded
import com.jomurgel.pocketcasts.ui.components.ActionButton
import com.jomurgel.pocketcasts.ui.components.BarAction
import com.jomurgel.pocketcasts.ui.components.ProgressLine
import com.jomurgel.pocketcasts.ui.components.SlowIcon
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** One episode in Up Next, with what's known about it here. */
data class UpNextRow(
    val item: QueueItem,
    val meta: String,
    val episode: EpisodeEntity?,
)

data class UpNextUi(
    val nowPlaying: UpNextRow? = null,
    val nowPlayingProgress: Float = 0f,
    val upcoming: List<UpNextRow> = emptyList(),
    /** "3H 0M LEFT" across everything after the episode playing. */
    val timeLeft: String = "",
)

/**
 * "Never Seen It · 52m", or "· 43m left" once started, and "Downloaded" when
 * it is. An episode queued elsewhere and not stored here has only its show.
 */
internal fun upNextMeta(show: String, episode: EpisodeEntity?): String = listOfNotNull(
    show.takeIf { it.isNotBlank() },
    episode?.takeIf { it.durationSec > 0 }?.let {
        if (it.playStatus == PlayStatus.IN_PROGRESS) "${formatDuration(timeLeftSec(it))} left" else formatDuration(it.durationSec)
    },
    "Downloaded".takeIf { episode?.isDownloaded == true },
).joinToString(" · ")

internal fun upNextUi(queue: List<QueueItem>, episodes: Map<String, EpisodeEntity>, shows: Map<String, String>): UpNextUi {
    val rows = queue.map { item ->
        val episode = episodes[item.episodeUuid]
        UpNextRow(item, upNextMeta(shows[item.podcastUuid].orEmpty(), episode), episode)
    }
    val head = rows.firstOrNull()
    val progress = head?.episode?.takeIf { it.durationSec > 0 }?.let { it.positionSec.toFloat() / it.durationSec } ?: 0f
    return UpNextUi(
        nowPlaying = head,
        nowPlayingProgress = progress.coerceIn(0f, 1f),
        upcoming = rows.drop(1),
        timeLeft = knownDuration(upNextTimeLeftSec(queue, episodes))?.let { "${it.uppercase()} LEFT" }.orEmpty(),
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
class UpNextViewModel(
    library: LibraryRepository,
    private val upNextQueue: UpNextQueue,
) : LightViewModel<Unit>() {

    val listState = LazyListState()

    private val shows = library.podcasts.map { list -> list.associate { it.uuid to it.title } }

    val ui: StateFlow<UpNextUi> = upNextQueue.queue
        .flatMapLatest { queue ->
            combine(library.observeEpisodes(queue.map { it.episodeUuid }), shows) { episodes, titles ->
                upNextUi(queue, episodes.associateBy { it.uuid }, titles)
            }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, WhileShown, UpNextUi())

    private val _expanded = MutableStateFlow<String?>(null)

    /** The episode whose UP / DOWN / TOP / REMOVE buttons are showing. */
    val expanded = _expanded.asStateFlow()

    override fun onBackPressed(): Boolean {
        if (_expanded.value == null) return false
        _expanded.value = null
        return true
    }

    fun toggleExpanded(episodeUuid: String) {
        _expanded.value = if (_expanded.value == episodeUuid) null else episodeUuid
    }

    fun moveUp(episodeUuid: String) = edit { upNextQueue.moveUp(episodeUuid) }

    fun moveDown(episodeUuid: String) = edit { upNextQueue.moveDown(episodeUuid) }

    fun moveToTop(episodeUuid: String) {
        _expanded.value = null
        edit { upNextQueue.moveToTop(episodeUuid) }
    }

    fun remove(episodeUuid: String) {
        _expanded.value = null
        edit { upNextQueue.remove(episodeUuid) }
    }

    private val confirm = TwoTap<Unit>(viewModelScope)

    val clearArmed: StateFlow<Boolean> = confirm.armed.map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun tapClear() = confirm.tap(Unit) {
        _expanded.value = null
        edit { upNextQueue.clearUpcoming() }
    }

    private var pendingSync: Job? = null

    /**
     * The order changes here at once; the sync waits a moment, so a run of
     * UP taps goes to the server as one new order. Leaving before it fires
     * loses nothing: the change is saved and the next sync sends it.
     */
    private fun edit(change: suspend () -> Unit) {
        viewModelScope.launch { change() }
        pendingSync?.cancel()
        pendingSync = viewModelScope.launch {
            delay(SYNC_AFTER_MS)
            upNextQueue.sync()
        }
    }

    init {
        viewModelScope.launch { upNextQueue.sync() }
    }

    private companion object {
        const val SYNC_AFTER_MS = 1_500L
    }
}

class UpNextScreen(sealedActivity: SealedLightActivity) : SlowcastScreen<UpNextViewModel>(sealedActivity) {

    override val viewModelClass: Class<UpNextViewModel>
        get() = UpNextViewModel::class.java

    override fun createViewModel() = UpNextViewModel(
        library = AppGraph.libraryRepository(lightContext),
        upNextQueue = AppGraph.upNextQueue(lightContext),
    )

    @Composable
    override fun Content() {
        val ui by viewModel.ui.collectAsState()
        val expanded by viewModel.expanded.collectAsState()
        val clearArmed by viewModel.clearArmed.collectAsState()

        Frame(
            showMiniPlayer = false,
            topBar = {
                TopBar(
                    title = "Up Next",
                    left = BarAction.Icon(SlowIcons.BACK, "Back") { goBack(null) },
                    right = if (ui.upcoming.isEmpty()) null else BarAction.Text(if (clearArmed) "SURE?" else "CLEAR", viewModel::tapClear),
                )
            },
        ) {
            SlowList(state = viewModel.listState, typicalRowPx = 210, modifier = Modifier.weight(1f)) {
                val head = ui.nowPlaying
                if (head == null) {
                    item(key = "empty") { Label("NOTHING IN UP NEXT") }
                    return@SlowList
                }
                item(key = "now") {
                    Column {
                        Label("NOW PLAYING")
                        NowPlaying(head, ui.nowPlayingProgress)
                    }
                }
                if (ui.upcoming.isNotEmpty()) {
                    item(key = "count") {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 40.lp3Dp(), end = 80.lp3Dp(), top = 24.lp3Dp(), bottom = 8.lp3Dp()),
                            horizontalArrangement = Arrangement.spacedBy(24.lp3Dp()),
                        ) {
                            SlowText("UP NEXT · ${ui.upcoming.size}", SlowStyle.LABEL, secondary = true, maxLines = 1, modifier = Modifier.weight(1f))
                            SlowText(ui.timeLeft, SlowStyle.LABEL, maxLines = 1)
                        }
                    }
                }
                itemsIndexed(ui.upcoming, key = { _, row -> row.item.episodeUuid }) { index, row ->
                    QueueRow(
                        number = index + 1,
                        row = row,
                        open = expanded == row.item.episodeUuid,
                        first = index == 0,
                        last = index == ui.upcoming.lastIndex,
                    )
                }
            }
        }
    }

    @Composable
    private fun Label(text: String) {
        SlowText(text, SlowStyle.LABEL, secondary = true, maxLines = 1, modifier = Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp()))
    }

    @Composable
    private fun NowPlaying(row: UpNextRow, progress: Float) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .lightClickable(onClickLabel = "Open player", onClick = ::openPlayer)
                .padding(start = 40.lp3Dp(), end = 80.lp3Dp(), top = 8.lp3Dp(), bottom = 24.lp3Dp()),
        ) {
            SlowText(row.item.title, SlowStyle.TITLE, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.lp3Dp())) {
                ProgressLine(progress, Modifier.width(200.lp3Dp()))
                SlowText(row.meta, SlowStyle.META, secondary = true, maxLines = 1)
            }
        }
    }

    @Composable
    private fun QueueRow(number: Int, row: UpNextRow, open: Boolean, first: Boolean, last: Boolean) {
        val uuid = row.item.episodeUuid
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 40.lp3Dp(), end = 60.lp3Dp(), top = 20.lp3Dp(), bottom = 20.lp3Dp()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(24.lp3Dp()),
            ) {
                SlowText(number.toString(), SlowStyle.META, secondary = true, maxLines = 1, modifier = Modifier.width(40.lp3Dp()))
                Column(
                    Modifier
                        .weight(1f)
                        .lightClickable(onClickLabel = "Open episode") {
                            navigateTo(screenFactory = { EpisodeScreen(it, uuid) })
                        },
                ) {
                    SlowText(row.item.title, SlowStyle.TITLE, maxLines = 2)
                    SlowText(row.meta, SlowStyle.META, secondary = true, maxLines = 1)
                }
                Column(
                    modifier = Modifier
                        .width(100.lp3Dp())
                        .height(144.lp3Dp())
                        .lightClickable(onClickLabel = "Episode actions", role = Role.Button) { viewModel.toggleExpanded(uuid) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    SlowIcon(SlowIcons.MORE, 64, contentDescription = "Episode actions")
                }
            }
            if (open) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 40.lp3Dp(), end = 60.lp3Dp(), bottom = 24.lp3Dp()),
                    horizontalArrangement = Arrangement.spacedBy(16.lp3Dp()),
                ) {
                    val button = Modifier.weight(1f)
                    ActionButton("UP", SlowIcons.MOVE_UP, { viewModel.moveUp(uuid) }, button, heightPx = 144, iconPx = 56, gapPx = 6, enabled = !first)
                    ActionButton("DOWN", SlowIcons.MOVE_DOWN, { viewModel.moveDown(uuid) }, button, heightPx = 144, iconPx = 56, gapPx = 6, enabled = !last)
                    ActionButton("TOP", SlowIcons.MOVE_TOP, { viewModel.moveToTop(uuid) }, button, heightPx = 144, iconPx = 56, gapPx = 6, enabled = !first)
                    ActionButton("REMOVE", SlowIcons.REMOVE, { viewModel.remove(uuid) }, button, heightPx = 144, iconPx = 56, gapPx = 6)
                }
            }
        }
    }
}
