package com.jomurgel.pocketcasts.tunnel

import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Asks each of [urls] in turn with [fetch] and returns the first answer. Only an HTTP error moves
 * on to the next one, since that means the tunnel worked and the site refused; anything else is
 * a tunnel or network problem the next site would hit too, so it's thrown straight away. If
 * every site refuses, the last refusal is thrown.
 */
suspend fun firstLocationAnswer(urls: List<String>, fetch: suspend (String) -> String): String {
    require(urls.isNotEmpty()) { "no location sites" }
    var refused: TunnelHttpException? = null
    for (url in urls) {
        try {
            return fetch(url)
        } catch (e: TunnelHttpException) {
            refused = e
        }
    }
    throw refused!!
}

/**
 * Says in words why "Test tunnel" failed after the tunnel itself came up.
 *
 * Only our own wording: never an exception's message, which can carry details from the network.
 * The release build renames classes, so a class name alone ("T") tells nobody anything; the
 * cases are matched by type instead.
 */
fun describeProbeFailure(e: Throwable): String = when (e) {
    is TunnelHttpException -> when (e.code) {
        429 -> "The tunnel works: the location sites answered through it, but they're limiting " +
            "lookups from this VPN server right now (HTTP 429). Try again later."
        else -> "The tunnel works: the location sites answered through it, but refused to say " +
            "where you are (HTTP ${e.code})."
    }
    is WgProtocolException ->
        "The VPN server's replies didn't check out. The keys in the config may not match the server."
    is UnknownHostException -> "The tunnel came up, but its DNS server didn't answer for the location site."
    is SocketTimeoutException -> "The tunnel came up, but the test timed out waiting for the location site."
    is SSLException -> "The tunnel came up, but the secure connection to the location site failed its checks."
    is SocketException -> "The tunnel came up, but the connection to the location site broke."
    is IOException -> "The tunnel came up, but the test didn't get through (a network error)."
    else -> "The test didn't get through (an unexpected error in the app)."
}

/** A few words on what kind of failure [e] was, matched by type since release builds rename classes. */
internal fun failureKind(e: Throwable): String = when (e) {
    is WgProtocolException -> "the VPN server's replies didn't check out"
    is UnknownHostException -> "the tunnel's DNS didn't answer"
    is SocketTimeoutException -> "it timed out"
    is SSLException -> "the secure connection failed its checks"
    is SocketException -> "the connection broke"
    is IOException -> "a network error"
    else -> "an unexpected error in the app"
}
