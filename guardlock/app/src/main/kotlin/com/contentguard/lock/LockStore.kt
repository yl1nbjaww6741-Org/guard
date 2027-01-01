package com.contentguard.lock

import android.content.Context
import android.os.SystemClock

class LockStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("lock", Context.MODE_PRIVATE)

    val armed get() = prefs.getBoolean("armed", false)
    val locked get() = armed && timer().phase != UnlockTimer.Phase.OPEN

    fun arm() { prefs.edit().putBoolean("armed", true).commit() }

    /** Only works while an unlock is open (any time in the trial build). */
    fun disarm() { if (BuildConfig.TRIAL || !locked) prefs.edit().clear().commit() }

    /** Current state, without writing: this runs on every Settings event. */
    fun timer() = UnlockTimer(
        UnlockTimer.Phase.valueOf(prefs.getString("phase", null) ?: "LOCKED"),
        prefs.getLong("ran", 0), prefs.getLong("tick", 0),
    ).tick(SystemClock.elapsedRealtime())

    /** Saves progress, so a reboot only loses the time since the last call. */
    fun saveProgress() { if (armed) save(timer()) }
    fun requestUnlock() = save(timer().request(SystemClock.elapsedRealtime()))
    fun relock() = save(UnlockTimer())

    private fun save(t: UnlockTimer) {
        prefs.edit().putString("phase", t.phase.name).putLong("ran", t.ranMs).putLong("tick", t.lastTick).commit()
    }
}
