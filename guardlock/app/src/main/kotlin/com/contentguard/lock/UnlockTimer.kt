package com.contentguard.lock

/**
 * The wait between asking for an unlock and getting it. Counts only time the
 * phone was observed running, from the monotonic clock, so changing the date
 * can't shorten it. A reboot just pauses it, and ends an open unlock window.
 */
data class UnlockTimer(val phase: Phase = Phase.LOCKED, val ranMs: Long = 0, val lastTick: Long = 0) {
    enum class Phase { LOCKED, WAITING, OPEN }

    fun request(now: Long) = if (phase == Phase.LOCKED) UnlockTimer(Phase.WAITING, 0, now) else this

    fun tick(now: Long): UnlockTimer {
        if (phase == Phase.LOCKED) return this
        if (now < lastTick) { // rebooted: the monotonic clock restarted
            return if (phase == Phase.OPEN) UnlockTimer() else copy(lastTick = now)
        }
        val ran = ranMs + (now - lastTick)
        return when {
            phase == Phase.WAITING && ran >= WAIT_MS -> UnlockTimer(Phase.OPEN, 0, now)
            phase == Phase.OPEN && ran >= OPEN_MS -> UnlockTimer()
            else -> copy(ranMs = ran, lastTick = now)
        }
    }

    val remainingMs get() = when (phase) {
        Phase.LOCKED -> 0
        Phase.WAITING -> WAIT_MS - ranMs
        Phase.OPEN -> OPEN_MS - ranMs
    }

    /** e.g. "6d 23h 59m" */
    fun remaining(): String {
        val m = (remainingMs + 59_999) / 60_000
        return "${m / 1440}d ${m / 60 % 24}h ${m % 60}m"
    }

    companion object {
        val WAIT_MS = if (BuildConfig.TRIAL) 2 * 60_000L else 7 * 24 * 60 * 60_000L
        val OPEN_MS = if (BuildConfig.TRIAL) 2 * 60_000L else 24 * 60 * 60_000L
        val WAIT_LABEL = if (BuildConfig.TRIAL) "2-minute" else "7-day"
    }
}
