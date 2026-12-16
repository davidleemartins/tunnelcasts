package com.jomurgel.pocketcasts.tunnel

import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Says in words why "Test tunnel" failed after the tunnel itself came up.
 *
 * Only our own wording: never an exception's message, which can carry details from the network.
 * The release build renames classes, so a class name alone ("T") tells nobody anything; the
 * cases are matched by type instead.
 */
fun describeProbeFailure(e: Throwable): String = when (e) {
    is TunnelHttpException -> when (e.code) {
        429 -> "The tunnel works: ipinfo.io answered through it, but it's limiting lookups " +
            "from this VPN server right now (HTTP 429). Try again later."
        else -> "The tunnel works: ipinfo.io answered through it, but refused the lookup (HTTP ${e.code})."
    }
    is WgProtocolException ->
        "The VPN server's replies didn't check out. The keys in the config may not match the server."
    is UnknownHostException -> "The tunnel came up, but its DNS server didn't answer for ipinfo.io."
    is SocketTimeoutException -> "The tunnel came up, but the test timed out waiting for ipinfo.io."
    is SSLException -> "The tunnel came up, but the secure connection to ipinfo.io failed its checks."
    is SocketException -> "The tunnel came up, but the connection to ipinfo.io broke."
    is IOException -> "The tunnel came up, but the test didn't get through (a network error)."
    else -> "The test didn't get through (an unexpected error in the app)."
}
