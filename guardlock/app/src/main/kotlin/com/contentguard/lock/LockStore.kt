package com.contentguard.lock

import android.content.Context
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

    fun disarm(password: String) = verify(password) && prefs.edit().clear().commit()

    private fun enc(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun hash(pw: String, salt: ByteArray) =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pw.toCharArray(), salt, 120_000, 256)).encoded
}
