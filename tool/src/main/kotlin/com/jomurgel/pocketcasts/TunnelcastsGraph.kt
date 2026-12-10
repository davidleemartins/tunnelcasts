package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.TunnelShows
import com.jomurgel.pocketcasts.data.buildTunnelConfigStore
import com.jomurgel.pocketcasts.tunnel.ImportResult
import com.jomurgel.pocketcasts.tunnel.TunnelConfigStore
import com.jomurgel.pocketcasts.tunnel.TunnelDownloader
import com.thelightphone.sdk.SealedLightContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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

    fun tunnelShows(context: SealedLightContext) = TunnelShows(context.dataStore)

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
        )
    }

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
