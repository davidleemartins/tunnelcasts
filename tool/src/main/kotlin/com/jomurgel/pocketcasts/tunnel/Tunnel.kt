package com.jomurgel.pocketcasts.tunnel

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The tunnel as the rest of the app sees it. Each call brings up its own
 * WireGuard session, does its work and tears the session down again, wiping
 * the keys. Cancelling the coroutine stops the transfer at once.
 */
object Tunnel {
    /** Answers with the public IP, city and country it sees us coming from. */
    const val PROBE_URL = "https://ipinfo.io/json"

    /** Fetches [url] through the tunnel and returns the body as text. For "Test tunnel". */
    suspend fun probe(config: WgConfig, url: String = PROBE_URL, log: (String) -> Unit = {}): String =
        withSession(config, log) { session ->
            session.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code} from the test page")
                response.body.string()
            }
        }

    /**
     * Downloads [url] through the tunnel into [outFile], replacing it.
     * [onProgress] gets bytes so far and the total, if the server sent one.
     * [onAddresses] gets the addresses the download went through, the final one
     * (after redirects) first. Returns the number of bytes written.
     */
    suspend fun fetch(
        config: WgConfig,
        url: String,
        outFile: File,
        log: (String) -> Unit = {},
        userAgent: String? = null,
        onAddresses: (List<String>) -> Unit = {},
        onProgress: (downloaded: Long, total: Long?) -> Unit = { _, _ -> },
    ): Long = withSession(config, log) { session ->
        val request = Request.Builder().url(url).apply { userAgent?.let { header("User-Agent", it) } }.build()
        session.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw TunnelHttpException(response.code)
            onAddresses(generateSequence(response) { it.priorResponse }.map { it.request.url.toString() }.toList())
            val body = response.body
            val total = body.contentLength().takeIf { it >= 0 }
            var written = 0L
            body.byteStream().use { input ->
                FileOutputStream(outFile).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n == -1) break
                        out.write(buffer, 0, n)
                        written += n
                        onProgress(written, total)
                    }
                }
            }
            if (total != null && written != total) throw IOException("Download ended early ($written of $total bytes).")
            written
        }
    }

    /**
     * Runs [block] with a fresh session on its own thread. If the coroutine
     * is cancelled, closing the session breaks any blocked read at once, and
     * the caller sees a plain CancellationException.
     */
    internal suspend fun <T> withSession(config: WgConfig, log: (String) -> Unit, block: (TunnelSession) -> T): T =
        suspendCancellableCoroutine { cont ->
            val session = TunnelSession(config, log)
            cont.invokeOnCancellation { session.close() }
            Thread({
                val result = runCatching {
                    session.use {
                        try {
                            it.start()
                        } catch (e: IOException) {
                            throw TunnelUnavailableException(e)
                        }
                        block(it)
                    }
                }
                // After a cancel the continuation is already finished and these are ignored.
                result.onSuccess { cont.resume(it) }.onFailure { cont.resumeWithException(it) }
            }, "tunnel-session").apply {
                isDaemon = true
                start()
            }
        }
}

/** The WireGuard session didn't come up: the server didn't answer, or its name didn't resolve. */
class TunnelUnavailableException(cause: IOException) : IOException(
    when (cause) {
        is java.net.SocketTimeoutException -> "The VPN server didn't answer."
        else -> if (cause.message?.startsWith("Couldn't look up") == true) {
            "Couldn't look up the VPN server's address."
        } else {
            "The tunnel didn't start (${cause::class.simpleName})."
        }
    },
    cause,
)

/** The server answered through the tunnel, but not with the file. */
class TunnelHttpException(val code: Int) : IOException("HTTP $code")

/** One WireGuard session with its own TCP/IP stack, DNS and OkHttp client. */
internal class TunnelSession(config: WgConfig, private val log: (String) -> Unit = {}) : Closeable {
    val stack = NetStack(config.address, config.mtu, log)
    private val wg = WgTunnel(config, onPacket = stack::deliver, log = log)
    private val dns = TunnelDns(stack, config.dns)

    val client: OkHttpClient = OkHttpClient.Builder()
        // Never use a system proxy: everything goes through our socket factory.
        .proxy(Proxy.NO_PROXY)
        .socketFactory(TunnelSocketFactory(stack))
        .dns(dns)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    init {
        stack.link = wg
    }

    fun start() {
        wg.start()
        // The TCP window stays at its full size whatever UDP buffer the OS
        // gives us. Our receive thread empties that buffer as packets come in,
        // so it only has to ride out short bursts; tying the window to it
        // capped a 40 ms link near 7 Mbit/s with Linux's default buffer. If a
        // burst does overflow it, SACK resends just what was dropped.
        log("receive window ${stack.receiveWindow / 1024} KiB, UDP buffer ${wg.receiveBufferBytes / 1024} KiB")
    }

    override fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        stack.close() // closes the WireGuard session too, wiping its keys
    }
}
