package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.AuthRepository
import com.jomurgel.pocketcasts.data.runEvery
import com.jomurgel.pocketcasts.data.DataStoreTokenStore
import com.jomurgel.pocketcasts.data.LibraryPrefs
import com.jomurgel.pocketcasts.data.LibraryRepository
import com.jomurgel.pocketcasts.data.NetworkPolicy
import com.jomurgel.pocketcasts.data.toConnection
import com.jomurgel.pocketcasts.data.api.AuthSession
import com.jomurgel.pocketcasts.data.api.PocketCastsAuthApi
import com.jomurgel.pocketcasts.data.api.PocketCastsSyncApi
import com.jomurgel.pocketcasts.data.api.pocketCastsHttpClient
import com.jomurgel.pocketcasts.data.db.ALL_MIGRATIONS
import com.jomurgel.pocketcasts.data.db.PocketCastsDatabase
import com.jomurgel.pocketcasts.data.DownloadManager
import com.jomurgel.pocketcasts.data.EpisodeStateRepository
import com.jomurgel.pocketcasts.data.ProgressRepository
import com.jomurgel.pocketcasts.data.UpNextQueue
import com.jomurgel.pocketcasts.data.sync.PocketCastsSyncBackend
import com.jomurgel.pocketcasts.playback.PlaybackController
import com.jomurgel.pocketcasts.data.ShowNotesRepository
import com.jomurgel.pocketcasts.data.artwork.ArtworkRepository
import com.jomurgel.pocketcasts.data.artwork.BitmapCoverDecoder
import com.jomurgel.pocketcasts.data.artwork.BitmapCoverEncoder
import com.jomurgel.pocketcasts.data.artwork.FileCoverFiles
import com.jomurgel.pocketcasts.data.artwork.HttpCoverFetcher
import com.jomurgel.pocketcasts.data.StreamOnMetered
import com.jomurgel.pocketcasts.ui.MiniPlayerModel
import com.jomurgel.pocketcasts.ui.PlayControl
import com.jomurgel.pocketcasts.ui.StreamGate
import com.thelightphone.sdk.LightWork
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.buildDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Tiny hand-rolled service locator. Screens build their view models from
 * these in createViewModel(); everything is memoized after the first call.
 */
object AppGraph {
    @Volatile
    private var auth: AuthRepository? = null

    @Volatile
    private var library: LibraryRepository? = null

    @Volatile
    private var database: PocketCastsDatabase? = null

    @Volatile
    private var progress: ProgressRepository? = null

    @Volatile
    private var playback: PlaybackController? = null

    @Volatile
    private var upNext: UpNextQueue? = null

    @Volatile
    private var downloads: DownloadManager? = null

    @Volatile
    private var episodeState: EpisodeStateRepository? = null

    @Volatile
    private var network: NetworkPolicy? = null

    @Volatile
    private var miniPlayerModel: MiniPlayerModel? = null

    @Volatile
    private var gate: StreamGate? = null

    @Volatile
    private var notes: ShowNotesRepository? = null

    @Volatile
    private var covers: ArtworkRepository? = null

    // One connection pool and one sync API for the whole tool.
    private val httpClient by lazy { pocketCastsHttpClient() }

    @Volatile
    private var syncApiInstance: PocketCastsSyncApi? = null

    private fun syncApi(context: SealedLightContext): PocketCastsSyncApi {
        return syncApiInstance ?: synchronized(this) {
            syncApiInstance
                ?: PocketCastsSyncApi(httpClient, authRepository(context).session).also { syncApiInstance = it }
        }
    }

    private fun backend(context: SealedLightContext) = PocketCastsSyncBackend(syncApi(context))

    fun authRepository(context: SealedLightContext): AuthRepository {
        return auth ?: synchronized(this) {
            auth ?: buildAuth(context).also { auth = it }
        }
    }

    fun libraryRepository(context: SealedLightContext): LibraryRepository {
        return library ?: synchronized(this) {
            library ?: buildLibrary(context).also { library = it }
        }
    }

    fun libraryPrefs(context: SealedLightContext) = LibraryPrefs(context.dataStore)

    // One per process: it remembers a "stream on mobile data" yes for the rest of the session.
    fun networkPolicy(context: SealedLightContext): NetworkPolicy {
        return network ?: synchronized(this) {
            network ?: NetworkPolicy { context.connectivity.currentStatus.toConnection() }.also { network = it }
        }
    }

    fun progressRepository(context: SealedLightContext): ProgressRepository {
        return progress ?: synchronized(this) {
            progress ?: buildProgress(context).also { progress = it }
        }
    }

    fun upNextQueue(context: SealedLightContext): UpNextQueue {
        return upNext ?: synchronized(this) {
            upNext ?: buildUpNext(context).also { upNext = it }
        }
    }

    fun episodeStateRepository(context: SealedLightContext): EpisodeStateRepository {
        return episodeState ?: synchronized(this) {
            episodeState ?: run {
                EpisodeStateRepository(
                    episodeDao = db(context).episodeDao(),
                    pendingDao = db(context).pendingEpisodeStateDao(),
                    backend = backend(context),
                    schedulePush = { LightWork.enqueue(context, PUSH_PROGRESS_JOB_KEY) },
                ).also { episodeState = it }
            }
        }
    }

    fun downloadManager(context: SealedLightContext): DownloadManager {
        return downloads ?: synchronized(this) {
            downloads ?: DownloadManager(
                episodeDao = db(context).episodeDao(),
                client = httpClient,
                downloadsDir = File(context.filesDir, "episodes"),
                isOnline = { context.connectivity.currentStatus.isConnected },
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                tunnel = TunnelcastsGraph.tunnelDownloader(context), // Tunnelcasts: shows set to download through the tunnel
            ).also { downloads = it }
        }
    }

    private fun buildUpNext(context: SealedLightContext): UpNextQueue {
        return UpNextQueue(db(context).syncMetaDao(), backend(context))
    }

    fun playbackController(context: SealedLightContext): PlaybackController {
        return playback ?: synchronized(this) {
            playback ?: PlaybackController(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
                progressRepository = progressRepository(context),
                upNextQueue = upNextQueue(context),
                episodeLookup = { uuid -> db(context).episodeDao().get(uuid) },
                podcastTitleLookup = { uuid -> db(context).podcastDao().get(uuid)?.title ?: "" },
                defaultSpeed = { libraryPrefs(context).defaultSpeed.first() },
                noDirectStream = TunnelcastsGraph.tunnelShows(context)::isTunneled, // Tunnelcasts: tunnel shows never stream
            ).also { playback = it }
        }
    }

    fun miniPlayer(context: SealedLightContext): MiniPlayerModel {
        return miniPlayerModel ?: synchronized(this) {
            miniPlayerModel ?: MiniPlayerModel(
                controller = playbackController(context),
                upNextQueue = upNextQueue(context),
                library = libraryRepository(context),
                gate = streamGate(context),
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            ).also { miniPlayerModel = it }
        }
    }

    fun streamGate(context: SealedLightContext): StreamGate {
        return gate ?: synchronized(this) {
            gate ?: StreamGate(
                network = networkPolicy(context),
                setting = { libraryPrefs(context).streamOnMetered.first() },
                streamAlways = { libraryPrefs(context).setStreamOnMetered(StreamOnMetered.ALWAYS) },
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            ).also { gate = it }
        }
    }

    /** A play control for one screen's view model, on that view model's scope. */
    fun playControl(context: SealedLightContext, scope: CoroutineScope) = PlayControl(
        controller = playbackController(context),
        libraryPrefs = libraryPrefs(context),
        gate = streamGate(context),
        scope = scope,
    )

    /**
     * Covers, and the work that keeps them current: after every clean library
     * refresh, and whenever Show artwork is turned on. Turning it off stops
     * whatever is fetching.
     */
    fun artwork(context: SealedLightContext): ArtworkRepository {
        return covers ?: synchronized(this) {
            covers ?: buildArtwork(context).also { covers = it }
        }
    }

    private fun buildArtwork(context: SealedLightContext): ArtworkRepository {
        val prefs = libraryPrefs(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repository = ArtworkRepository(
            dao = db(context).artworkDao(),
            fetcher = HttpCoverFetcher(httpClient),
            decoder = BitmapCoverDecoder,
            encoder = BitmapCoverEncoder,
            files = FileCoverFiles(File(context.filesDir, "artwork")),
            enabled = { prefs.showArtwork.first() },
            unmetered = { networkPolicy(context).allowsBackgroundWork() },
            modeFor = { prefs.artworkMode(it).first() },
            scope = scope,
        )
        scope.launch {
            combine(prefs.showArtwork, libraryRepository(context).refreshedAt) { on, _ -> on }.collectLatest { on ->
                if (on) repository.refresh(db(context).podcastDao().allUuids()) else repository.cancelRequests()
            }
        }
        return repository
    }

    fun showNotes(context: SealedLightContext): ShowNotesRepository {
        return notes ?: synchronized(this) {
            notes ?: ShowNotesRepository(
                dao = db(context).showNotesDao(),
                fetch = { uuid -> syncApi(context).showNotes(uuid) },
            ).also { notes = it }
        }
    }

    private fun buildProgress(context: SealedLightContext): ProgressRepository {
        val db = db(context)
        return ProgressRepository(
            episodeDao = db.episodeDao(),
            pendingProgressDao = db.pendingProgressDao(),
            syncApi = syncApi(context),
            schedulePush = { LightWork.enqueue(context, PUSH_PROGRESS_JOB_KEY) },
        )
    }

    private fun db(context: SealedLightContext): PocketCastsDatabase {
        return database ?: run {
            // Schema changes migrate in place so an update never costs anyone
            // their downloads, positions or unsent changes.
            context.buildDatabase(PocketCastsDatabase::class.java, "pocketcasts.db") {
                addMigrations(*ALL_MIGRATIONS)
            }.also { database = it }
        }
    }

    private fun buildAuth(context: SealedLightContext): AuthRepository {
        val tokenStore = DataStoreTokenStore(context.dataStore)
        val authApi = PocketCastsAuthApi(httpClient)
        val session = AuthSession(tokenStore, authApi)
        val repository = AuthRepository(tokenStore, authApi, session) { clearAccountData(context) }
        session.onSessionExpired = { repository.onSessionExpired() }
        return repository
    }

    private fun buildLibrary(context: SealedLightContext): LibraryRepository {
        val db = db(context)
        return LibraryRepository(
            backend = backend(context),
            podcastDao = db.podcastDao(),
            episodeDao = db.episodeDao(),
            syncMetaDao = db.syncMetaDao(),
            pruneShowPrefs = libraryPrefs(context)::pruneShows,
            onShowRemoved = { artwork(context).remove(it) },
            unmetered = { networkPolicy(context).allowsBackgroundWork() },
        )
    }

    /**
     * Removes everything belonging to the signed-in account. Order matters:
     * whatever is still fetching or writing for the account is stopped first,
     * or it would put rows and files back after they were cleared.
     */
    private suspend fun clearAccountData(context: SealedLightContext) {
        runEvery(
            { withContext(Dispatchers.Main.immediate) { playbackController(context).reset() } },
            { networkPolicy(context).forgetStreamingApproval() },
            { libraryRepository(context).stopRefresh() },
            { downloadManager(context).cancelInFlight() },
            { downloadManager(context).clearAll() },
            { upNextQueue(context).reset() },
            { artwork(context).clearAll() },
            // Per-show choices are keyed by the account's shows, so they go too.
            { libraryPrefs(context).pruneShows(emptySet()) },
            { withContext(Dispatchers.IO) { db(context).clearAllTables() } },
        )
    }
}
