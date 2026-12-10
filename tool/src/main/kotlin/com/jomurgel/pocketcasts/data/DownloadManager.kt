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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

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
    /** The most a download that doesn't say its size may run to. */
    private val maxUnsizedBytes: Long = 2L * 1024 * 1024 * 1024,
) {
    // Two stages so an episode shows as queued straight away, even while an
    // earlier download is still in flight.
    private val intake = Channel<String>(Channel.UNLIMITED)
    private val requests = Channel<String>(Channel.UNLIMITED)

    @Volatile
    private var transfer: Job? = null

    /** The episode being fetched right now, whose .part file the sweep must leave alone. */
    @Volatile
    private var downloading: String? = null

    init {
        downloadsDir.mkdirs()
        scope.launch {
            episodeDao.resetInterruptedDownloads()
            sweepOrphans()
            launch {
                for (uuid in intake) {
                    accept(uuid)
                }
            }
            for (uuid in requests) {
                // A job of its own, so one transfer can be abandoned without
                // taking the queue behind it down too.
                val job = launch { process(uuid) }
                transfer = job
                job.join()
            }
        }
    }

    fun enqueue(episodeUuid: String) {
        intake.trySend(episodeUuid)
    }

    /** Marks a requested episode queued, in the order requests were made. */
    private suspend fun accept(episodeUuid: String) {
        // Already on disk or on its way: re-queueing would discard the file
        // (or the in-flight transfer) and fetch the whole episode again.
        val state = episodeDao.get(episodeUuid)?.downloadState
        if (state == DownloadState.QUEUED ||
            state == DownloadState.DOWNLOADING ||
            state == DownloadState.DONE
        ) {
            return
        }
        episodeDao.updateDownloadState(episodeUuid, DownloadState.QUEUED, 0, null)
        requests.send(episodeUuid)
    }

    suspend fun delete(episodeUuid: String) {
        episodeDao.get(episodeUuid)?.filePath?.let { File(it).delete() }
        episodeDao.updateDownloadState(episodeUuid, DownloadState.NONE, 0, null)
    }

    /** Abandon the transfer in progress and everything waiting behind it. */
    suspend fun cancelInFlight() {
        while (intake.tryReceive().isSuccess) Unit
        while (requests.tryReceive().isSuccess) Unit
        transfer?.cancelAndJoin()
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
            client.prepareGet(episode.audioUrl) {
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
