package ir.night.guard

/**
 * Deterministic policy core implemented entirely in Kotlin.
 * No JNI, NDK, Rust, Android framework, or internet required to evaluate these rules.
 * Caller supplies the clock and verified prayer time.
 */
object NativePolicy {
    const val available: Boolean = true
    const val NIGHT: Int = 1
    const val PRAYER_WINDOW: Int = 2
    const val GRACE_ACTIVE: Int = 4
    const val BLOCK_SELECTED: Int = 8
    const val NIGHT_KIOSK: Int = 16
    const val SETTINGS_ALLOWED: Int = 32
    const val TEST_LOCK: Int = 64

    const val NIGHT_START_MINUTE: Int = 23 * 60
    const val NIGHT_END_MINUTE: Int = 5 * 60
    const val PRAYER_WINDOW_HALF_SECONDS: Long = 1800L
    const val GRACE_DURATION_SECONDS: Long = 48L * 60L * 60L
    const val MIN_TEST_DURATION_MINUTES: Long = 1L
    const val MAX_TEST_DURATION_MINUTES: Long = 120L

    @JvmStatic
    fun evaluate(
        nowSeconds: Long,
        noonSeconds: Long,
        tehranMinuteOfDay: Int,
        graceEndSeconds: Long,
        clockSuspect: Boolean,
        testLockEndSeconds: Long = 0L
    ): Int {
        require(tehranMinuteOfDay in 0..1439) { "Invalid minute of day" }
        val isNight = tehranMinuteOfDay >= NIGHT_START_MINUTE || tehranMinuteOfDay < NIGHT_END_MINUTE
        val isPrayerWindow = noonSeconds > 0L &&
            nowSeconds >= noonSeconds - PRAYER_WINDOW_HALF_SECONDS &&
            nowSeconds < noonSeconds + PRAYER_WINDOW_HALF_SECONDS
        val isGrace = !clockSuspect && graceEndSeconds > nowSeconds
        val isTestLock = testLockEndSeconds > nowSeconds

        var flags = 0
        if (isNight) flags = flags or NIGHT
        if (isPrayerWindow) flags = flags or PRAYER_WINDOW
        if (isGrace) flags = flags or GRACE_ACTIVE
        if (!isGrace) flags = flags or BLOCK_SELECTED
        if (isNight && !isGrace) flags = flags or NIGHT_KIOSK
        if (isPrayerWindow && !isNight && !clockSuspect) flags = flags or SETTINGS_ALLOWED
        if (isTestLock) flags = flags or TEST_LOCK
        return flags
    }

    enum class OwnerExit {
        CANCEL_SETUP, END_PROTECTION;

        fun permitted(armed: Boolean, flags: Int): Boolean = when (this) {
            CANCEL_SETUP -> !armed
            END_PROTECTION -> armed && flags and SETTINGS_ALLOWED != 0
        }
    }

    // Policy application may finish after a boundary seen as active in the snapshot.
    fun expiryAlarmMillis(endSeconds: Long, nowMillis: Long): Long =
        maxOf(endSeconds * 1000L, nowMillis + 1L)

    @JvmStatic
    fun canStartGrace(
        nowSeconds: Long,
        previousGraceEndSeconds: Long,
        everUsed: Boolean,
        earliestReuseSeconds: Long,
        flags: Int,
        clockSuspect: Boolean
    ): Boolean {
        if (clockSuspect) return false
        if (previousGraceEndSeconds > nowSeconds) return false
        if (!everUsed) return true
        return nowSeconds >= earliestReuseSeconds && flags and SETTINGS_ALLOWED != 0
    }
}
