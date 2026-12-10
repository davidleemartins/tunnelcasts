package com.jomurgel.pocketcasts.data

import com.thelightphone.sdk.NetworkStatus

enum class Connection { OFFLINE, METERED, UNMETERED }

/** Where [NetworkPolicy] reads the connection from: the SDK's LightConnectivity on the phone. */
fun interface ConnectionSource {
    fun current(): Connection
}

// Metered wins over Wi-Fi: a hotspot is Wi-Fi to this phone, but another phone's data plan pays for it.
fun NetworkStatus.toConnection(): Connection = when {
    !isConnected -> Connection.OFFLINE
    isMetered -> Connection.METERED
    else -> Connection.UNMETERED
}

enum class StreamOnMetered(val label: String) {
    ASK("ASK"),
    ALWAYS("ALWAYS"),
}

/**
 * What may use the network right now. Anything the tool does on its own waits
 * for an unmetered connection; anything someone taps for goes on whatever
 * connection there is. Sync and refresh are small enough to skip this.
 */
class NetworkPolicy(private val source: ConnectionSource) {

    // Lives as long as the process, which is what "this session" means to someone listening.
    @Volatile
    private var streamingApproved = false

    /** A new account hasn't said yes to anything yet. */
    fun forgetStreamingApproval() {
        streamingApproved = false
    }

    fun allowsBackgroundWork(): Boolean = source.current() == Connection.UNMETERED

    fun allowsUserDownload(): Boolean = source.current() != Connection.OFFLINE

    /** Offline isn't asked about: there's nothing to stream, and playback reports that itself. */
    fun shouldAskBeforeStreaming(setting: StreamOnMetered, downloaded: Boolean): Boolean =
        !downloaded &&
            setting == StreamOnMetered.ASK &&
            !streamingApproved &&
            source.current() == Connection.METERED

    fun approveStreamingForSession() {
        streamingApproved = true
    }
}
