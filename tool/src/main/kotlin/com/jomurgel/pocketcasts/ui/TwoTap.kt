package com.jomurgel.pocketcasts.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * For actions that destroy something: the first tap arms one, and a second
 * tap on the same one within a few seconds runs it. Only one is armed at a
 * time, so arming another disarms the first.
 */
class TwoTap<T : Any>(private val scope: CoroutineScope, private val windowMs: Long = CONFIRM_WINDOW_MS) {
    private val _armed = MutableStateFlow<T?>(null)
    val armed: StateFlow<T?> = _armed.asStateFlow()

    private var disarm: Job? = null

    fun tap(action: T, run: () -> Unit) {
        disarm?.cancel()
        if (_armed.value == action) {
            _armed.value = null
            run()
            return
        }
        _armed.value = action
        disarm = scope.launch {
            delay(windowMs)
            _armed.value = null
        }
    }

    private companion object {
        const val CONFIRM_WINDOW_MS = 3_000L
    }
}
