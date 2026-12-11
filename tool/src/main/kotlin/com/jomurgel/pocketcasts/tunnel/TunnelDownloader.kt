package com.jomurgel.pocketcasts.tunnel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.net.URI

/** Why a download for a tunnel show didn't happen. The message is shown on the episode screen. */
class TunnelDownloadException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Downloads for shows set to "Download through tunnel".
 *
 * There's no direct route in here at all. If the tunnel can't be used, the download fails with
 * a message saying why, and nothing is fetched any other way. [downloadIfTunneled] returns false
 * only when it has read the show's setting and the setting is off.
 */
class TunnelDownloader(
    private val isTunneled: suspend (podcastUuid: String) -> Boolean,
    private val loadConfig: suspend () -> WgConfig?,
    /** Saves the message for an episode's failed download, or clears it with null. */
    private val recordFailure: suspend (episodeUuid: String, message: String?) -> Unit,
    private val userAgent: String? = null,
    /** Runs after each finished tunnel download. Null leaves it out. */
    private val adCheck: AdCheck? = null,
    private val fetch: suspend (WgConfig, String, File, String?, (List<String>) -> Unit, (Long, Long?) -> Unit) -> Long =
        { config, url, out, agent, addresses, progress ->
            Tunnel.fetch(config, url, out, userAgent = agent, onAddresses = addresses, onProgress = progress)
        },
) {
    /** Where each finished tunnel download came from, final address first, until [afterDownload] takes it. */
    private val addresses = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /**
     * False if the show downloads directly. Otherwise downloads [url] into [outFile] through the
     * tunnel and returns true, or throws [TunnelDownloadException]. [onPercent] gets the progress
     * in steps of five.
     */
    suspend fun downloadIfTunneled(
        episodeUuid: String,
        podcastUuid: String,
        url: String,
        outFile: File,
        onPercent: suspend (Int) -> Unit = {},
    ): Boolean {
        forgetAdCheck(episodeUuid)
        val tunneled = try {
            isTunneled(podcastUuid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Can't tell whether this show is a tunnel show, so it isn't downloaded at all.
            fail(episodeUuid, "Tunnel download failed: couldn't read this show's tunnel setting.", e)
        }
        if (!tunneled) return false
        recordFailure(episodeUuid, null)

        checkAddress(url)?.let { fail(episodeUuid, it) }
        val config = try {
            loadConfig()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(episodeUuid, "Tunnel download failed: the stored tunnel config couldn't be opened.", e)
        } ?: fail(episodeUuid, NO_CONFIG)

        addresses.remove(episodeUuid)
        try {
            fetchWithProgress(config, url, outFile, onPercent) { addresses[episodeUuid] = it }
        } catch (e: CancellationException) {
            addresses.remove(episodeUuid)
            throw e
        } catch (e: Exception) {
            addresses.remove(episodeUuid)
            fail(episodeUuid, describe(e), e)
        } finally {
            config.wipe()
        }
        return true
    }

    /**
     * Called once a download is saved as [file]. For an episode this downloader just fetched
     * through the tunnel, runs the ad check. Never throws, so a failed check can't fail the
     * download it follows.
     */
    suspend fun afterDownload(episodeUuid: String, file: File) {
        val chain = addresses.remove(episodeUuid) ?: return
        val check = adCheck ?: return
        try {
            check.run(episodeUuid, chain, file)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // AdCheck records its own outcome; anything that escapes it is dropped here.
        }
    }

    /**
     * A new download replaces the old file, so the old ad check no longer applies to it. This runs
     * for every download, tunneled or not, so a show that's moved out of the tunnel and back
     * never shows a mark for a file it doesn't describe.
     */
    private suspend fun forgetAdCheck(episodeUuid: String) {
        try {
            adCheck?.clear(episodeUuid)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Only a stale note on the episode screen is at stake; the download goes ahead.
        }
    }

    private suspend fun fetchWithProgress(
        config: WgConfig,
        url: String,
        outFile: File,
        onPercent: suspend (Int) -> Unit,
        onAddresses: (List<String>) -> Unit,
    ) =
        coroutineScope {
            // The tunnel reports progress on its own thread; hand it over to the caller here.
            val percent = MutableStateFlow(0)
            val reporter = launch { percent.collectLatest { if (it > 0) onPercent(it) } }
            try {
                fetch(config, url, outFile, userAgent, onAddresses) { done, total ->
                    if (total != null && total > 0) {
                        val step = ((done * 100 / total).toInt() / 5) * 5
                        if (step > percent.value) percent.value = step
                    }
                }
            } finally {
                reporter.cancel()
            }
        }

    private suspend fun fail(episodeUuid: String, message: String, cause: Throwable? = null): Nothing {
        recordFailure(episodeUuid, message)
        throw TunnelDownloadException(message, cause)
    }

    companion object {
        const val NO_CONFIG =
            "Tunnel download failed: no tunnel config is loaded. Load one in Settings > Tunnel, then retry."

        /**
         * Pocket Casts' own servers never go through the tunnel. Returns why [url] can't be
         * fetched through it, or null if it can.
         */
        internal fun checkAddress(url: String): String? {
            val uri = try {
                URI(url)
            } catch (_: Exception) {
                return "Tunnel download failed: the episode's address isn't a web address."
            }
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()?.trimEnd('.')
            if ((scheme != "https" && scheme != "http") || host.isNullOrEmpty()) {
                return "Tunnel download failed: the episode's address isn't a web address."
            }
            if (POCKET_CASTS_DOMAINS.any { host == it || host.endsWith(".$it") }) {
                return "Tunnel download failed: this episode is on Pocket Casts' servers, which never go through the tunnel."
            }
            return null
        }

        private val POCKET_CASTS_DOMAINS = listOf("pocketcasts.com", "pocketcasts.net")

        /** A message for the episode screen. Only our own wording and HTTP codes; nothing from the config. */
        internal fun describe(e: Throwable): String = when (e) {
            is TunnelUnavailableException -> "Tunnel download failed: the tunnel didn't connect. ${e.message}"
            is TunnelHttpException -> "Tunnel download failed: the episode's server answered HTTP ${e.code}."
            is TunnelTooLargeException -> "Tunnel download failed: the server sent more than the episode's size, so it was stopped."
            else -> "Tunnel download failed: the download through the tunnel stopped (${e::class.simpleName})."
        } + " Nothing was downloaded directly."
    }
}
