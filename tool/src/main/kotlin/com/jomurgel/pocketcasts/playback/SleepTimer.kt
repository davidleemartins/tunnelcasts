package com.jomurgel.pocketcasts.playback

private const val MINUTE_MS = 60_000L

/** The same presets as Pocket Casts' sleep timer, minus the custom one. */
private val TIMED_MINUTES = listOf(15, 30, 60)

sealed interface SleepTimer {
    data object Off : SleepTimer

    /** Times are on a monotonic clock, so changing the phone's time doesn't move them. */
    data class Timed(val minutes: Int, val endsAtMs: Long) : SleepTimer

    data object EndOfEpisode : SleepTimer
}

/** The next preset, counting down from [nowMs]. */
fun SleepTimer.next(nowMs: Long): SleepTimer {
    val nextMinutes = when (this) {
        SleepTimer.Off -> TIMED_MINUTES.first()
        is SleepTimer.Timed -> TIMED_MINUTES.getOrNull(TIMED_MINUTES.indexOf(minutes) + 1)
            ?: return SleepTimer.EndOfEpisode
        SleepTimer.EndOfEpisode -> return SleepTimer.Off
    }
    return SleepTimer.Timed(nextMinutes, nowMs + nextMinutes * MINUTE_MS)
}

fun SleepTimer.remainingMs(nowMs: Long): Long? =
    (this as? SleepTimer.Timed)?.let { (it.endsAtMs - nowMs).coerceAtLeast(0) }

/** "OFF", "END" or the time left, "14:59". */
fun SleepTimer.label(nowMs: Long): String = when (this) {
    SleepTimer.Off -> "OFF"
    SleepTimer.EndOfEpisode -> "END"
    is SleepTimer.Timed -> {
        // Rounded up, so it reads 0:01 rather than 0:00 in its last second.
        val seconds = (remainingMs(nowMs)!! + 999) / 1000
        "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
    }
}

/** The sleep timer list, in its order. */
enum class SleepChoice(val label: String, private val minutes: Int?) {
    FIFTEEN("15 minutes", 15),
    THIRTY("30 minutes", 30),
    SIXTY("60 minutes", 60),
    END_OF_EPISODE("End of episode", null),
    OFF("Off", null),
    ;

    fun timer(nowMs: Long): SleepTimer = when {
        minutes != null -> SleepTimer.Timed(minutes, nowMs + minutes * MINUTE_MS)
        this == END_OF_EPISODE -> SleepTimer.EndOfEpisode
        else -> SleepTimer.Off
    }

    /** Whether [timer] is this choice, so the list can mark it. */
    fun matches(timer: SleepTimer): Boolean = when (timer) {
        SleepTimer.Off -> this == OFF
        SleepTimer.EndOfEpisode -> this == END_OF_EPISODE
        is SleepTimer.Timed -> timer.minutes == minutes
    }
}
