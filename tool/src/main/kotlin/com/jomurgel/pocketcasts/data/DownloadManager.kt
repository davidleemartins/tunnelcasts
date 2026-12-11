package com.jomurgel.pocketcasts.data

import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.data.db.EpisodeDao
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class Download(val episode: EpisodeEntity, val bytes: Long)

/**
 * Serial episode downloader: one at a time (kind to the LP3 modem), streamed
 * to a .part file and atomically renamed on completion. State lives on the
 * episode row, so every screen reflects it through the usual Room flows.
 */
class DownloadManager(
    private val episodeDao: EpisodeDao,
    private val client: HttpClient,
    private val downloadsDir: File,
    private val isOnline: suspend () -> Boolean,
    private val scope: CoroutineScope,
    // Tunnelcasts: takes the downloads of shows set to "Download through tunnel". Null in Slowcast's own tests.
    private val tunnel: com.jomurgel.pocketcasts.tunnel.TunnelDownloader? = null,
    /** The most a download that doesn't say its size may run to. */
    private val maxUnsizedBytes: Long = 2L * 1024 * 1024 * 1024,
) {
    // Two stages so an episode shows as queued straight away, even while an
    // earlier download is still in flight.
    private val intake = Channel<Request>(Channel.UNLIMITED)
    private val requests = Channel<Request>(Channel.UNLIMITED)

    // Guards accepting, starting and cancelling, so cancelInFlight can't miss a
    // request that's halfway through being accepted or a transfer that's just
    // starting. Each cancel starts a new generation; requests from an older
    // generation are dropped instead of being downloaded.
    private val gate = Mutex()
    @Volatile
    private var generation = 0L
    private var transfer: Job? = null

    private class Request(val uuid: String, val generation: Long)
    /** The episode being fetched right now, whose .part file the sweep must leave alone. */
    @Volatile
    private var downloading: String? = null

    init {
        downloadsDir.mkdirs()
        scope.launch {
            episodeDao.resetInterruptedDownloads()
            sweepOrphans()
            launch {
                for (request in intake) {
                    accept(request)
                }
            }
            for (request in requests) {
                // A job of its own, so one transfer can be abandoned without
                // taking the queue behind it down too. It's recorded before it
                // starts, under the gate, so a cancel always sees it.
                val job = gate.withLock {
                    if (request.generation != generation) {
                        null
                    } else {
                        launch(start = CoroutineStart.LAZY) { process(request.uuid) }
                            .also { transfer = it }
                    }
                } ?: continue
                job.start()
                job.join()
            }
        }
    }

    fun enqueue(episodeUuid: String) {
        intake.trySend(Request(episodeUuid, generation))
    }

    /** Marks a requested episode queued, in the order requests were made. */
    private suspend fun accept(request: Request) = gate.withLock {
        // Asked for before the last cancel: forgotten along with the rest.
        if (request.generation != generation) return@withLock
        val episodeUuid = request.uuid
        // Already on disk or on its way: re-queueing would discard the file
        // (or the in-flight transfer) and fetch the whole episode again.
        val state = episodeDao.get(episodeUuid)?.downloadState
        if (state == DownloadState.QUEUED ||
            state == DownloadState.DOWNLOADING ||
            state == DownloadState.DONE
        ) {
            return@withLock
        }
        episodeDao.updateDownloadState(episodeUuid, DownloadState.QUEUED, 0, null)
        requests.send(request)
    }

    suspend fun delete(episodeUuid: String) {
        episodeDao.get(episodeUuid)?.filePath?.let { File(it).delete() }
        episodeDao.updateDownloadState(episodeUuid, DownloadState.NONE, 0, null)
    }

    /** Abandon the transfer in progress and everything waiting behind it. */
    suspend fun cancelInFlight() {
        val inFlight = gate.withLock {
            generation++
            while (intake.tryReceive().isSuccess) Unit
            while (requests.tryReceive().isSuccess) Unit
            transfer.also { transfer = null }
        }
        inFlight?.cancelAndJoin()
        episodeDao.resetInterruptedDownloads()
    }

    suspend fun clearAll() {
        episodeDao.downloadedEpisodes().forEach { delete(it.uuid) }
        sweepOrphans()
    }

    /** Finished downloads, newest episode first, each with its size on disk. */
    val downloads: Flow<List<Download>> = episodeDao.observeDownloaded()
        .map { episodes -> episodes.map { Download(it, it.filePath?.let { path -> File(path).length() } ?: 0L) } }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    /** Total bytes on disk across downloaded episodes. */
    suspend fun storageBytes(): Long =
        episodeDao.downloadedEpisodes().sumOf { episode ->
            episode.filePath?.let { File(it).length() } ?: 0L
        }

    private suspend fun process(uuid: String) {
        val episode = episodeDao.get(uuid) ?: return
        if (episode.downloadState != DownloadState.QUEUED) return
        if (!isOnline()) {
            episodeDao.updateDownloadState(uuid, DownloadState.FAILED, 0, null)
            return
        }
        episodeDao.updateDownloadState(uuid, DownloadState.DOWNLOADING, 0, null)
        downloading = uuid
        val part = File(downloadsDir, "${uuid.fileStem()}.part")
        val destination = File(downloadsDir, "${uuid.fileStem()}.mp3")
        try {
            // Tunnelcasts: a tunnel show either downloads through the tunnel or fails here, never directly.
            val tunneled = tunnel?.downloadIfTunneled(uuid, episode.podcastUuid, episode.audioUrl, part) { percent ->
                episodeDao.updateDownloadState(uuid, DownloadState.DOWNLOADING, percent, null)
            } ?: false
            if (!tunneled) client.prepareGet(episode.audioUrl) {
                // The client's request timeout covers the whole call, body included,
                // and an episode takes minutes on a phone connection. Bound the gap
                // between reads instead so a stalled transfer still fails.
                timeout {
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                    socketTimeoutMillis = DOWNLOAD_STALL_TIMEOUT_MS
                }
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    throw IOException("HTTP ${response.status.value}")
                }
                val totalBytes = response.contentLength() ?: -1L
                // A host that sends more than it said, or never stops, mustn't fill the phone.
                val limit = if (totalBytes > 0) totalBytes + totalBytes / 10 else maxUnsizedBytes
                val channel = response.bodyAsChannel()
                var received = 0L
                var lastReportedPercent = -1
                part.outputStream().use { output ->
                    val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                    while (true) {
                        val read = channel.readAvailable(buffer, 0, buffer.size)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        received += read
                        if (received > limit) throw IOException("more than the episode's size")
                        if (totalBytes > 0) {
                            val percent = ((received * 100) / totalBytes).toInt()
                            if (percent >= lastReportedPercent + 5) {
                                lastReportedPercent = percent
                                episodeDao.updateDownloadState(uuid, DownloadState.DOWNLOADING, percent, null)
                            }
                        }
                    }
                }
            }
            if (!part.renameTo(destination)) throw IOException("rename failed")
            episodeDao.updateDownloadState(uuid, DownloadState.DONE, 100, destination.absolutePath)
            tunnel?.afterDownload(uuid, destination) // Tunnelcasts: the ad check, for tunnel downloads only
        } catch (error: CancellationException) {
            // Abandoned or shutting down: whoever cancelled resets the row,
            // and failing that the next start does.
            part.delete()
            throw error
        } catch (error: Exception) {
            part.delete()
            episodeDao.updateDownloadState(uuid, DownloadState.FAILED, 0, null)
        }
    }

    /** Files no episode claims (crashed installs, replaced feeds) get removed;
     * downloaded rows whose file vanished go back to not-downloaded. */
    private suspend fun sweepOrphans() {
        val downloaded = episodeDao.downloadedEpisodes()
        val claimed = downloaded.mapNotNull { it.filePath }.map { File(it).name }.toSet() +
            listOfNotNull(downloading?.let { "${it.fileStem()}.part" })
        downloadsDir.listFiles()?.forEach { file ->
            if (file.name !in claimed) file.delete()
        }
        downloaded.forEach { episode ->
            val path = episode.filePath
            if (path == null || !File(path).exists()) {
                episodeDao.updateDownloadState(episode.uuid, DownloadState.NONE, 0, null)
            }
        }
    }

    private companion object {
        const val DOWNLOAD_BUFFER_BYTES = 64 * 1024
        const val DOWNLOAD_STALL_TIMEOUT_MS = 30_000L
    }
}
