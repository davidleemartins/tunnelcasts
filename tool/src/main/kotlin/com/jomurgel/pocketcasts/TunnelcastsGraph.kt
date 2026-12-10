package com.jomurgel.pocketcasts

import android.media.MediaMetadataRetriever
import android.util.Log
import com.jomurgel.pocketcasts.data.TunnelShows
import com.jomurgel.pocketcasts.data.buildTunnelConfigStore
import com.jomurgel.pocketcasts.tunnel.AdCheck
import com.jomurgel.pocketcasts.tunnel.ImportResult
import com.jomurgel.pocketcasts.tunnel.TunnelConfigStore
import com.jomurgel.pocketcasts.tunnel.TunnelDownloader
import com.thelightphone.sdk.SealedLightContext
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Everything Tunnelcasts adds, wired up in one place. Slowcast's own files only call in here
 * (each call is marked "Tunnelcasts:"), so changes from upstream merge with few conflicts.
 */
object TunnelcastsGraph {
    @Volatile
    private var tunnelStore: TunnelConfigStore? = null

    private val _lastTunnelImport = MutableStateFlow<ImportResult?>(null)

    /** The latest import of an uploaded tunnel config, for the Tunnel screen to report. */
    val lastTunnelImport: StateFlow<ImportResult?> = _lastTunnelImport.asStateFlow()

    fun tunnelConfigStore(context: SealedLightContext): TunnelConfigStore {
        return tunnelStore ?: synchronized(this) {
            tunnelStore ?: buildTunnelConfigStore(context).also { tunnelStore = it }
        }
    }

    @Volatile
    private var shows: TunnelShows? = null

    fun tunnelShows(context: SealedLightContext): TunnelShows =
        shows ?: TunnelShows(context.dataStore).also { shows = it }

    /** The shows store once any screen has set it up, for places that have no context of their own. */
    fun tunnelShowsIfRunning(): TunnelShows? = shows

    /**
     * Downloads for shows set to "Download through tunnel". The download manager asks it first
     * for every episode; it only takes the ones whose show has the setting on.
     */
    fun tunnelDownloader(context: SealedLightContext): TunnelDownloader {
        val shows = tunnelShows(context)
        val store = tunnelConfigStore(context)
        return TunnelDownloader(
            isTunneled = shows::isTunneled,
            loadConfig = { store.load() },
            recordFailure = shows::setFailure,
            userAgent = USER_AGENT,
            adCheck = AdCheck(
                // Through the tunnel, like the download itself.
                listedDurationMs = AdCheck.spreakerListedDurationThroughTunnel(USER_AGENT, loadConfig = {
                    withContext(Dispatchers.IO) { store.load() }
                }),
                fileDurationMs = ::measuredDurationMs,
                record = shows::setAdCheck,
                log = { Log.i(LOG_TAG, it) },
            ),
        )
    }

    /** The downloaded file's own length, read from its headers by Android's media framework. */
    private suspend fun measuredDurationMs(file: File): Long? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
        } finally {
            retriever.release()
        }
    }

    private const val LOG_TAG = "Tunnelcasts"

    /**
     * Reads, stores and deletes an uploaded tunnel config if one is waiting. Called whenever
     * the tool has a context to do it with: when a screen opens, from the Tool Manager "Load
     * config" job, and when Tool Manager reports new files while the tool is running.
     */
    fun importTunnelUpload(context: SealedLightContext): ImportResult =
        importTunnelUpload(tunnelConfigStore(context))

    /** As above, but only if the store was already set up in this process; null otherwise. */
    fun importTunnelUploadIfRunning(): ImportResult? = tunnelStore?.let(::importTunnelUpload)

    private fun importTunnelUpload(store: TunnelConfigStore): ImportResult {
        val result = store.importWaiting()
        if (result != ImportResult.NothingWaiting) _lastTunnelImport.value = result
        return result
    }
}
