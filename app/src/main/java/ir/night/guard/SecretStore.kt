package ir.night.guard

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Password hash is stored in credential-encrypted storage; never in direct-boot metadata. */
class SecretStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("secret", Context.MODE_PRIVATE)

    fun isConfigured(): Boolean = prefs.contains(KEY_HASH) && prefs.contains(KEY_SALT)

    @Synchronized
    fun isLockedOut(
        elapsed: Long = SystemClock.elapsedRealtime(),
        wall: Long = System.currentTimeMillis()
    ): Boolean {
        val startElapsed = prefs.getLong(KEY_BLOCKED_AT_ELAPSED, -1L)
        val sameBoot = startElapsed >= 0L && elapsed >= startElapsed
        val blockedByMonotonic = sameBoot && elapsed < prefs.getLong(KEY_UNTIL_ELAPSED, 0L)
        val blockedByWall = wall < prefs.getLong(KEY_UNTIL_WALL, 0L)
        return blockedByMonotonic || blockedByWall
    }

    @Synchronized
    fun configure(password: CharArray, currentPassword: CharArray?) {
        require(password.size >= MIN_PASSWORD_LENGTH) { "رمز باید حداقل ۱۲ کاراکتر باشد" }
        if (isConfigured()) {
            check(!isLockedOut()) { "تلاش‌های ناموفق زیاد بوده است؛ یک ساعت دیگر امتحان کن." }
            require(currentPassword != null && verify(currentPassword)) { "رمز فعلی درست نیست." }
        }
        val salt = ByteArray(SALT_BYTES).also(rng::nextBytes)
        val hash = derive(password, salt)
        try {
            check(
                prefs.edit()
                    .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                    .putString(KEY_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
                    .putInt(KEY_FAILS, 0)
                    .putLong(KEY_UNTIL_ELAPSED, 0L)
                    .putLong(KEY_UNTIL_WALL, 0L)
                    .putLong(KEY_BLOCKED_AT_ELAPSED, 0L)
                    .commit()
            )
        } finally {
            hash.fill(0)
        }
    }

    @Synchronized
    fun verify(password: CharArray): Boolean {
        val elapsed = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        if (isLockedOut(elapsed, wall)) return false

        val saltString = prefs.getString(KEY_SALT, null) ?: return false
        val hashString = prefs.getString(KEY_HASH, null) ?: return false
        val salt = runCatching { Base64.decode(saltString, Base64.NO_WRAP) }.getOrNull() ?: return false
        val stored = runCatching { Base64.decode(hashString, Base64.NO_WRAP) }.getOrNull() ?: return false

        val candidate = derive(password, salt)
        val okay = try {
            MessageDigest.isEqual(stored, candidate)
        } finally {
            candidate.fill(0)
        }

        val attempts = if (okay) 0 else prefs.getInt(KEY_FAILS, 0) + 1
        val delay = if (attempts >= MAX_FAILED_ATTEMPTS) LOCKOUT_MILLIS else 0L
        check(
            prefs.edit()
                .putInt(KEY_FAILS, attempts)
                .putLong(KEY_UNTIL_ELAPSED, if (delay > 0L) elapsed + delay else 0L)
                .putLong(KEY_UNTIL_WALL, if (delay > 0L) wall + delay else 0L)
                .putLong(KEY_BLOCKED_AT_ELAPSED, if (delay > 0L) elapsed else 0L)
                .commit()
        )
        return okay
    }

    private fun derive(password: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password, salt, PBKDF2_ITERATIONS, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    companion object {
        private const val MIN_PASSWORD_LENGTH = 12
        private const val SALT_BYTES = 24
        private const val PBKDF2_ITERATIONS = 210_000
        private const val KEY_BITS = 256
        private const val MAX_FAILED_ATTEMPTS = 5
        private const val LOCKOUT_MILLIS = 60L * 60_000L

        private const val KEY_SALT = "pw_salt"
        private const val KEY_HASH = "pw_hash"
        private const val KEY_FAILS = "fails"
        private const val KEY_UNTIL_ELAPSED = "until_elapsed"
        private const val KEY_UNTIL_WALL = "until_wall"
        private const val KEY_BLOCKED_AT_ELAPSED = "blocked_at_elapsed"

        private val rng: SecureRandom by lazy { SecureRandom() }
    }
}