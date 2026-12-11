package com.jomurgel.pocketcasts.data.artwork

import android.database.sqlite.SQLiteException
import com.jomurgel.pocketcasts.data.ArtworkMode
import com.jomurgel.pocketcasts.data.db.ArtworkDao
import com.jomurgel.pocketcasts.data.db.ArtworkEntity
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** What the cover server said. Anything else (no connection, a 5xx) is thrown and tried again later. */
sealed interface CoverResponse {
    class Fetched(val bytes: ByteArray, val etag: String?) : CoverResponse
    data object NotModified : CoverResponse
    data object NoCover : CoverResponse
}

fun interface CoverFetcher {
    suspend fun fetch(podcastUuid: String, etag: String?): CoverResponse
}

/** Turns the downloaded image into pixels; null when it can't be read. Android's decoder on the phone. */
fun interface CoverDecoder {
    fun decode(bytes: ByteArray, size: Int): IntArray?
}

/** Turns a converted cover into the bytes kept on disk. */
fun interface CoverEncoder {
    fun encode(image: GrayImage): ByteArray
}

/** The two sizes kept on disk: the small grid and headers use 240, the large grid and player 480. */
enum class CoverSize(val px: Int) { SMALL(240), LARGE(480) }

/** Where cover files live. On the phone, filesDir/artwork. */
interface CoverFiles {
    fun has(podcastUuid: String): Boolean
    fun path(podcastUuid: String, size: CoverSize): String
    fun writeSource(podcastUuid: String, bytes: ByteArray)
    fun readSource(podcastUuid: String): ByteArray?
    fun writeCover(podcastUuid: String, size: CoverSize, png: ByteArray)
    fun delete(podcastUuid: String)
    fun deleteAll()
    fun bytes(): Long
}

/**
 * Show covers, fetched once and kept small on disk. Nothing is fetched unless
 * covers are on and the connection is unmetered; at most four go at once;
 * a cover is asked about again weekly, with its ETag so an unchanged one
 * costs nothing. Each is converted when it lands, never while scrolling.
 */
class ArtworkRepository(
    private val dao: ArtworkDao,
    private val fetcher: CoverFetcher,
    private val decoder: CoverDecoder,
    private val encoder: CoverEncoder,
    private val files: CoverFiles,
    private val enabled: suspend () -> Boolean,
    private val unmetered: () -> Boolean,
    private val modeFor: suspend (podcastUuid: String) -> ArtworkMode,
    private val scope: CoroutineScope,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private val gate = Semaphore(MAX_AT_ONCE)

    // Downloads overlap; converting is CPU work, so it goes one cover at a time
    // and a first fetch of a whole library doesn't crowd out everything else.
    private val converting = Mutex()

    private val _versions = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** Bumped per show when its cover changes, so what's drawn can reload it. */
    val versions: StateFlow<Map<String, Int>> = _versions.asStateFlow()

    private val _changes = MutableStateFlow(0)

    /** Bumped whenever anything on disk changes, for whatever shows the space covers take. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    private val inFlight = mutableSetOf<String>()
    private val jobs = mutableSetOf<Job>()

    /**
     * Bumped by [clearAll]. A fetch that began before it finds a different
     * number when its answer lands and writes nothing, so signing out can't
     * be followed by covers for the old account. Read and bumped under [converting].
     */
    private var generation = 0

    fun path(podcastUuid: String, size: CoverSize): String? =
        files.path(podcastUuid, size).takeIf { files.has(podcastUuid) }

    /** Brings each show's cover up to date, four at a time, as far as the rules allow. */
    suspend fun refresh(podcastUuids: Collection<String>) {
        if (!enabled()) return
        coroutineScope {
            val started = converting.withLock { generation }
            podcastUuids.forEach { uuid -> launch { gate.withPermit { update(uuid, started) } } }
        }
    }

    /** A screen wants a cover it doesn't have; fetched in the background if the rules allow. */
    fun request(podcastUuid: String) {
        synchronized(inFlight) { if (!inFlight.add(podcastUuid)) return }
        val job = scope.launch {
            try {
                val started = converting.withLock { generation }
                if (enabled()) gate.withPermit { update(podcastUuid, started) }
            } finally {
                synchronized(inFlight) { inFlight.remove(podcastUuid) }
            }
        }
        synchronized(jobs) { jobs += job }
        job.invokeOnCompletion { synchronized(jobs) { jobs -= job } }
    }

    /** Covers were turned off: stop what's running. Files stay for next time. */
    fun cancelRequests() {
        synchronized(jobs) { jobs.toList() }.forEach { it.cancel() }
    }

    /** The show's artwork mode changed: convert again from the kept original, with no fetch. */
    suspend fun reconvert(podcastUuid: String) {
        val stored = converting.withLock {
            val source = files.readSource(podcastUuid) ?: return
            convertAndWrite(podcastUuid, source)
        }
        if (stored) bump(podcastUuid)
    }

    /** The show is gone; its rows go with it by cascade, its files go here. */
    fun remove(podcastUuid: String) {
        files.delete(podcastUuid)
        bump(podcastUuid)
    }

    suspend fun clearAll() {
        cancelRequests()
        converting.withLock {
            generation++
            dao.deleteAll()
            files.deleteAll()
        }
        _versions.update { versions -> versions.mapValues { it.value + 1 } }
        _changes.update { it + 1 }
    }

    fun bytesOnDisk(): Long = files.bytes()

    private suspend fun update(podcastUuid: String, started: Int) {
        // Checked per show, so dropping to mobile data part way stops the rest.
        if (!unmetered()) return
        val known = dao.get(podcastUuid)
        val have = files.has(podcastUuid)
        val fresh = known != null && now() - known.fetchedAt < WEEK_MS
        if (fresh && (have || known?.missing == true)) return

        val response = try {
            fetcher.fetch(podcastUuid, known?.etag?.takeIf { have })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            return
        }
        val stored = converting.withLock {
            if (generation != started) return
            when (response) {
                is CoverResponse.Fetched -> {
                    files.writeSource(podcastUuid, response.bytes)
                    val stored = convertAndWrite(podcastUuid, response.bytes)
                    if (!stored) files.delete(podcastUuid)
                    record(ArtworkEntity(podcastUuid, response.etag.takeIf { stored }, now(), missing = !stored))
                    stored
                }
                CoverResponse.NotModified -> {
                    record(ArtworkEntity(podcastUuid, known?.etag, now()))
                    false
                }
                CoverResponse.NoCover -> {
                    files.delete(podcastUuid)
                    record(ArtworkEntity(podcastUuid, null, now(), missing = true))
                    false
                }
            }
        }
        if (stored) bump(podcastUuid)
    }

    private suspend fun record(entity: ArtworkEntity) {
        try {
            dao.upsert(entity)
        } catch (_: SQLiteException) {
            // The show was unsubscribed while its cover was on the way.
            files.delete(entity.podcastUuid)
        }
    }

    /**
     * Converts [source] in this show's mode and writes both sizes. False when
     * it can't be read. Callers hold [converting]: one conversion at a time.
     */
    private suspend fun convertAndWrite(podcastUuid: String, source: ByteArray): Boolean {
        val pixels = decoder.decode(source, CoverSize.LARGE.px) ?: return false
        val large = CoverConverter.convert(pixels, CoverSize.LARGE.px, modeFor(podcastUuid))
        files.writeCover(podcastUuid, CoverSize.LARGE, encoder.encode(large))
        files.writeCover(podcastUuid, CoverSize.SMALL, encoder.encode(CoverConverter.halve(large)))
        return true
    }

    private fun bump(podcastUuid: String) {
        _versions.update { it + (podcastUuid to (it[podcastUuid] ?: 0) + 1) }
        _changes.update { it + 1 }
    }

    private companion object {
        const val MAX_AT_ONCE = 4

        // The server's own max-age for covers.
        const val WEEK_MS = 7 * 24 * 60 * 60 * 1000L
    }
}
