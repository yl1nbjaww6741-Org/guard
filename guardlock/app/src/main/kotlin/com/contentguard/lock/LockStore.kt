package com.contentguard.lock

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class LockStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("lock", Context.MODE_PRIVATE)

    val armed get() = prefs.contains("hash")

    /** Setting the password arms the lock. There is no way to replace it while armed. */
    fun arm(password: String) {
        check(!armed)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        prefs.edit().putString("salt", enc(salt)).putString("hash", enc(hash(password, salt))).commit()
    }

    fun verify(password: String): Boolean {
        val salt = Base64.decode(prefs.getString("salt", null) ?: return false, Base64.NO_WRAP)
        val want = Base64.decode(prefs.getString("hash", null) ?: return false, Base64.NO_WRAP)
        return MessageDigest.isEqual(want, hash(password, salt))
    }

    /** Only reachable during an open unlock window. */
    fun disarm() {
        if (timer().phase == UnlockTimer.Phase.OPEN) prefs.edit().clear().commit()
    }

    fun timer(): UnlockTimer {
        val old = UnlockTimer(
            UnlockTimer.Phase.valueOf(prefs.getString("phase", null) ?: "LOCKED"),
            prefs.getLong("ran", 0), prefs.getLong("tick", 0),
        )
        return old.tick(SystemClock.elapsedRealtime()).also { if (it != old) save(it) }
    }

    fun requestUnlock() = save(timer().request(SystemClock.elapsedRealtime()))
    fun relock() = save(UnlockTimer())

    val locked get() = armed && timer().phase != UnlockTimer.Phase.OPEN

    private fun save(t: UnlockTimer) {
        prefs.edit().putString("phase", t.phase.name).putLong("ran", t.ranMs).putLong("tick", t.lastTick).commit()
    }

    private fun enc(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun hash(pw: String, salt: ByteArray) =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pw.toCharArray(), salt, 120_000, 256)).encoded
}
