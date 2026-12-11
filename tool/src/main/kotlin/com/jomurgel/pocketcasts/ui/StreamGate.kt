package com.jomurgel.pocketcasts.ui

import com.jomurgel.pocketcasts.data.NetworkPolicy
import com.jomurgel.pocketcasts.data.StreamOnMetered
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Every play button goes through here. On mobile data, with the setting at
 * ASK, starting an episode that isn't downloaded waits for an answer to the
 * prompt instead. One per process: one yes covers the rest of the session,
 * and whichever screen is showing draws the prompt.
 */
class StreamGate(
    private val network: NetworkPolicy,
    private val setting: suspend () -> StreamOnMetered,
    private val streamAlways: suspend () -> Unit,
    private val scope: CoroutineScope,
) {
    private val _asking = MutableStateFlow(false)
    val asking: StateFlow<Boolean> = _asking.asStateFlow()

    private var pending: (suspend () -> Unit)? = null

    /** Runs [start] now, or holds it until someone answers the prompt. A newer tap replaces a held one. */
    suspend fun guard(downloaded: Boolean, start: suspend () -> Unit) {
        if (!network.shouldAskBeforeStreaming(setting(), downloaded)) {
            start()
            return
        }
        pending = start
        _asking.value = true
    }

    /** STREAM, or STREAM AND DON'T ASK AGAIN with [dontAskAgain]. */
    fun stream(dontAskAgain: Boolean) {
        val start = pending ?: return
        pending = null
        _asking.value = false
        network.approveStreamingForSession()
        scope.launch {
            if (dontAskAgain) streamAlways()
            start()
        }
    }

    /** CANCEL, or back while asking. True if there was a prompt to close. */
    fun cancel(): Boolean {
        val wasAsking = _asking.value
        pending = null
        _asking.value = false
        return wasAsking
    }
}
