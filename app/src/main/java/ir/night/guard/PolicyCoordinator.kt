package ir.night.guard

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.os.UserManager
import android.provider.AlarmClock
import android.provider.Telephony
import android.telecom.TelecomManager
import android.util.Log
import java.time.ZonedDateTime

private const val TAG = "GuardPolicy"

data class GuardSnapshot(
    val flags: Int,
    val noonSeconds: Long,
    val nowSeconds: Long,
    val clockSuspect: Boolean,
    val isNativeAvailable: Boolean,
    val testLockEndSeconds: Long
) {
    fun has(bit: Int): Boolean = flags and bit != 0
}

data class AppEntry(
    val packageName: String,
    val label: String
)

class PolicyCoordinator(context: Context) {
    private val appContext = context.applicationContext
    val store = GuardStore(appContext)
    private val dpm: DevicePolicyManager? = appContext.getSystemService(DevicePolicyManager::class.java)
    private val admin = ComponentName(appContext, GuardAdminReceiver::class.java)

    private var staticPoliciesApplied = false
    private var appliedNightState: Boolean? = null

    val isDeviceOwner: Boolean
        get() = dpm?.isDeviceOwnerApp(appContext.packageName) == true

    fun snapshot(persistClock: Boolean = false): GuardSnapshot {
        val tehran = PrayerClock.nowInTehran()
        val now = System.currentTimeMillis() / 1000L
        val noon = PrayerClock.noonEpochSeconds(store, tehran.toLocalDate(), persistEstimate = persistClock)
        val suspect = store.clockSuspect(persistCheckpoint = persistClock)
        val minute = tehran.hour * 60 + tehran.minute
        val testEnd = store.testLockEndSeconds
        val flags = NativePolicy.evaluate(now, noon, minute, store.graceEndSeconds, suspect, testEnd)
        return GuardSnapshot(flags, noon, now, suspect, NativePolicy.available, testEnd)
    }

    fun isRealNightActive(s: GuardSnapshot = snapshot(persistClock = false)): Boolean =
        store.armed && s.has(NativePolicy.NIGHT_KIOSK)

    fun isKioskActive(s: GuardSnapshot = snapshot(persistClock = false)): Boolean =
        isRealNightActive(s) || s.has(NativePolicy.TEST_LOCK)

    fun canEdit(s: GuardSnapshot = snapshot(persistClock = false)): Boolean =
        !store.armed || s.has(NativePolicy.SETTINGS_ALLOWED)

    fun requireEditable() {
        check(canEdit(snapshot(persistClock = true))) { "زمان مجاز تغییر تنظیمات پایان یافته است." }
    }

    // Starts a bounded test lock outside real night hours and triggers reconciliation
    @Synchronized
    fun startTestLock(durationMinutes: Long): GuardSnapshot {
        require(
            durationMinutes in NativePolicy.MIN_TEST_DURATION_MINUTES..NativePolicy.MAX_TEST_DURATION_MINUTES
        ) {
            "مدت تایمر تست باید بین ${NativePolicy.MIN_TEST_DURATION_MINUTES} تا ${NativePolicy.MAX_TEST_DURATION_MINUTES} دقیقه باشد."
        }
        val current = snapshot(persistClock = false)
        check(!isRealNightActive(current)) {
            "در زمان قفل واقعی شب (۲۳ تا ۰۵) امکان شروع تایمر تست وجود ندارد."
        }
        check(!current.has(NativePolicy.TEST_LOCK)) {
            "یک تایمر تست هم‌اکنون فعال است."
        }
        check(store.selectedPackages.isNotEmpty()) {
            "ابتدا دست‌کم یک برنامه در بخش «برنامه‌های منتخب» انتخاب کن."
        }
        store.startTestLock(current.nowSeconds, durationMinutes * 60L)
        return reconcile("test-start", forceApply = true)
    }

    // Clears test lock expiry and reconciles without blindly lifting real night policies
    @Synchronized
    fun stopTestLock(): GuardSnapshot {
        store.clearTestLock()
        return reconcile("test-stop", forceApply = true)
    }

    @Synchronized
    fun redeemTrustedCode(password: CharArray): String {
        if (!store.armed) return "ابتدا محافظ را فعال کن."
        if (!GuardRuntime.isUserUnlocked(appContext)) {
            return "پس از اولین بازکردن قفل سیستم، رمز را وارد کن."
        }
        val s = snapshot(persistClock = true)
        val allowed = NativePolicy.canStartGrace(
            s.nowSeconds,
            store.graceEndSeconds,
            store.everUsedRecovery,
            store.earliestReuseSeconds,
            s.flags,
            s.clockSuspect
        )
        if (!allowed) {
            return "امکان استفاده مجدد از رمز فقط در پنجره ظهر بعد از پایان ۴۸ ساعت وجود دارد."
        }
        val secret = SecretStore(appContext)
        if (secret.isLockedOut()) {
            return "به دلیل تلاش‌های ناموفق زیاد، بررسی رمز موقتاً به مدت یک ساعت محدود شده است."
        }
        if (!secret.verify(password)) {
            return "رمز اشتباه است یا تلاش‌های زیاد موقتاً محدود شده‌اند."
        }
        store.startGrace(s.nowSeconds)
        reconcile("grace-start", forceApply = true)
        return "آزادی ۴۸ ساعته فعال شد؛ امکان تمدید ندارد."
    }

    /**
     * Re-evaluate at boot, user unlock, policy alarms and foreground launch.
     * IMPORTANT: persisted DPM restrictions, NOT this background process, protect the boot gap.
     */
    @Synchronized
    fun reconcile(reason: String, forceApply: Boolean = false): GuardSnapshot {
        var s = snapshot(persistClock = true)
        if (s.testLockEndSeconds > 0L && s.nowSeconds >= s.testLockEndSeconds) {
            store.clearTestLock()
            s = snapshot(persistClock = false)
        }
        val testActive = s.has(NativePolicy.TEST_LOCK)

        if (!store.armed) {
            staticPoliciesApplied = false
            val policyManager = dpm
            val owner = policyManager != null && policyManager.isDeviceOwnerApp(appContext.packageName)
            val needsCleanup = store.testPoliciesApplied || store.suspendedPackages.isNotEmpty()

            if (owner && (testActive || needsCleanup)) {
                // Apply or tear down dynamic test policies only; never install static hardening while unarmed
                try {
                    val safePackages = safeCommunicationPackages()
                    if (appliedNightState != testActive || forceApply || (!testActive && store.testPoliciesApplied)) {
                        setDynamicPolicies(policyManager, testActive, safePackages)
                        appliedNightState = if (testActive) true else null
                    }
                    reconcileSuspensions(
                        policyManager,
                        night = testActive,
                        blockSelected = false,
                        safePackages = safePackages
                    )
                    if (store.testPoliciesApplied != testActive) {
                        store.testPoliciesApplied = testActive
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Test lock policy apply error", e)
                }
            } else {
                appliedNightState = null
                if (!testActive && store.testPoliciesApplied) {
                    store.testPoliciesApplied = false
                }
            }

            if (testActive) {
                PolicyScheduler.scheduleNext(appContext, s, store, forceReschedule = forceApply)
            } else {
                PolicyScheduler.cancel(appContext)
            }
            return s
        }

        val policyManager = dpm
        if (policyManager == null || !policyManager.isDeviceOwnerApp(appContext.packageName)) {
            Log.e(TAG, "ARMED without Device Owner; cannot guarantee uninstall protection")
            if (testActive) {
                PolicyScheduler.scheduleNext(appContext, s, store, forceReschedule = forceApply)
            } else {
                PolicyScheduler.cancel(appContext)
            }
            return s
        }
        try {
            if (!staticPoliciesApplied || forceApply) {
                installStaticPolicies(policyManager)
                staticPoliciesApplied = true
            }
            val realNight = s.has(NativePolicy.NIGHT_KIOSK)
            val kiosk = realNight || testActive
            val safePackages = safeCommunicationPackages()
            if (appliedNightState != kiosk || forceApply) {
                setDynamicPolicies(policyManager, kiosk, safePackages)
                appliedNightState = kiosk
            }
            reconcileSuspensions(policyManager, kiosk, s.has(NativePolicy.BLOCK_SELECTED), safePackages)
            reconcilePrivateDnsAsync(
                policyManager,
                desired = store.adultSiteFilter && !s.has(NativePolicy.GRACE_ACTIVE)
            )
            if (store.testPoliciesApplied != testActive) {
                store.testPoliciesApplied = testActive
            }
            val firstNight = realNight && !store.lastNight
            if (store.lastNight != realNight) {
                store.lastNight = realNight
            }
            if (firstNight) {
                // Turn display off at real night entry only; never during test lock
                try {
                    policyManager.lockNow()
                } catch (e: SecurityException) {
                    Log.w(TAG, "lockNow refused", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Policy apply error during $reason", e)
        }
        PolicyScheduler.scheduleNext(appContext, s, store, forceReschedule = forceApply)
        return s
    }

    private fun installStaticPolicies(policyManager: DevicePolicyManager) {
        check(policyManager.isDeviceOwnerApp(appContext.packageName)) {
            "Device Owner is required for hardening"
        }
        runCatching {
            policyManager.setShortSupportMessage(admin,
                "محافظ خواب فعال است. خروج از مدیریت در برنامه، از ۳۰ دقیقه پیش تا ۳۰ دقیقه پس از اذان ظهر یزد باز است.")
        }.onFailure { Log.w(TAG, "Admin support message unavailable", it) }
        // Guard against the reboot -> fast uninstall race: DPM enforces this independently.
        policyManager.setUninstallBlocked(admin, appContext.packageName, true)
        if (Build.VERSION.SDK_INT >= 30) {
            policyManager.setUserControlDisabledPackages(admin, listOf(appContext.packageName))
            policyManager.setAutoTimeEnabled(admin, true)
            policyManager.setAutoTimeZoneEnabled(admin, true)
        }
        MANAGED_USER_RESTRICTIONS.forEach { restriction ->
            try {
                policyManager.addUserRestriction(admin, restriction)
            } catch (e: Exception) {
                Log.w(TAG, "Restriction unsupported: $restriction", e)
            }
        }
        // Intentionally DO NOT set DISALLOW_FACTORY_RESET or FRP: recovery must remain possible.
    }

    /** Cloudflare Families category DNS. Not a custom-site filter or bypass-proof VPN. */
    private fun reconcilePrivateDnsAsync(policyManager: DevicePolicyManager, desired: Boolean) {
        if (store.adultFilterApplied == desired) return
        GuardRuntime.networkExecutor.execute {
            try {
                if (!policyManager.isDeviceOwnerApp(appContext.packageName)) return@execute
                val result = if (desired) {
                    policyManager.setGlobalPrivateDnsModeSpecifiedHost(admin, PRIVATE_DNS_HOST)
                } else {
                    policyManager.setGlobalPrivateDnsModeOpportunistic(admin)
                }
                if (result == DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR) {
                    store.adultFilterApplied = desired
                } else {
                    Log.w(TAG, "Private DNS policy refused: $result")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Private DNS unavailable", e)
            }
        }
    }

    private fun setDynamicPolicies(
        policyManager: DevicePolicyManager,
        night: Boolean,
        safePackages: Set<String>
    ) {
        val me = appContext.packageName
        if (night) {
            val allow = (safePackages + me).toTypedArray()
            policyManager.setLockTaskPackages(admin, allow)
            policyManager.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
            val home = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            policyManager.addPersistentPreferredActivity(
                admin,
                home,
                ComponentName(appContext, MainActivity::class.java)
            )
            policyManager.setStatusBarDisabled(admin, true)
        } else {
            policyManager.setStatusBarDisabled(admin, false)
            policyManager.clearPackagePersistentPreferredActivities(admin, me)
            policyManager.setLockTaskPackages(admin, emptyArray())
        }
    }

    /**
     * Packages that must never be suspended and must remain reachable in Lock Task mode,
     * including dialer, emergency dialer, SMS, and clock/alarm handlers.
     */
    private fun safeCommunicationPackages(): Set<String> {
        val pm = appContext.packageManager
        val packages = LinkedHashSet<String>()

        val telecom = appContext.getSystemService(TelecomManager::class.java)
        telecom?.defaultDialerPackage?.let(packages::add)
        telecom?.systemDialerPackage?.let(packages::add)
        runCatching { Telephony.Sms.getDefaultSmsPackage(appContext) }.getOrNull()?.let(packages::add)

        val intents = listOf(
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:123")),
            Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:123")),
            Intent(AlarmClock.ACTION_SET_ALARM),
            Intent("com.android.phone.EmergencyDialer.DIAL"),
            Intent("android.telephony.action.EMERGENCY_DIAL")
        )
        for (intent in intents) {
            resolveDefaultActivity(pm, intent)?.activityInfo?.packageName?.let(packages::add)
        }
        packages.remove("android")
        packages.remove(appContext.packageName)
        return packages
    }

    fun listUserLaunchableApps(): List<AppEntry> {
        val pm = appContext.packageManager
        val essential = safeCommunicationPackages()
        return queryUserLauncherApps(pm)
            .filterNot { it.packageName in essential }
            .map { appInfo ->
                AppEntry(
                    packageName = appInfo.packageName,
                    label = pm.getApplicationLabel(appInfo).toString()
                )
            }
            .sortedBy { it.label.lowercase() }
    }

    private fun queryUserLauncherApps(pm: PackageManager): List<ApplicationInfo> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities: List<ResolveInfo> = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        return activities
            .map { it.activityInfo.applicationInfo }
            .filter {
                it.packageName != appContext.packageName &&
                    it.flags and ApplicationInfo.FLAG_SYSTEM == 0
            }
            .distinctBy { it.packageName }
    }

    private fun resolveDefaultActivity(pm: PackageManager, intent: Intent): ResolveInfo? {
        return if (Build.VERSION.SDK_INT >= 33) {
            pm.resolveActivity(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }
    }

    private fun reconcileSuspensions(
        policyManager: DevicePolicyManager,
        night: Boolean,
        blockSelected: Boolean,
        safePackages: Set<String>
    ) {
        val protectedSet = safePackages + appContext.packageName
        val nightTargets = if (night) {
            queryUserLauncherApps(appContext.packageManager).map { it.packageName }.toSet()
        } else {
            emptySet()
        }
        val selectedTargets = if (blockSelected) store.selectedPackages else emptySet()
        val desired = (selectedTargets + nightTargets) - protectedSet
        val previous = store.suspendedPackages
        if (desired == previous) return

        val toUndo = (previous - desired).toTypedArray()
        val toApply = (desired - previous).toTypedArray()
        val actuallySuspended = previous.toMutableSet()

        if (toUndo.isNotEmpty()) {
            val failed = policyManager.setPackagesSuspended(admin, toUndo, false).toSet()
            actuallySuspended.removeAll(toUndo.toSet() - failed)
            if (failed.isNotEmpty()) Log.w(TAG, "Could not unsuspend: $failed")
        }
        if (toApply.isNotEmpty()) {
            val failed = policyManager.setPackagesSuspended(admin, toApply, true).toSet()
            actuallySuspended.addAll(toApply.toSet() - failed)
            if (failed.isNotEmpty()) Log.w(TAG, "Could not suspend: $failed")
        }
        if (actuallySuspended != previous) {
            store.suspendedPackages = actuallySuspended
        }
    }

    /** Explicit uninstall flow, only inside verified noon window. Deprecated owner exit may fail. */
    @Synchronized
    @Suppress("DEPRECATION")
    fun releaseOwnership(exit: NativePolicy.OwnerExit): Boolean {
        val s = snapshot(persistClock = true)
        check(exit.permitted(store.armed, s.flags)) {
            "خروج بسته است. زمان مجاز از ۳۰ دقیقه پیش تا ۳۰ دقیقه پس از اذان ظهر یزد است."
        }
        val policyManager = dpm ?: return false
        if (!policyManager.isDeviceOwnerApp(appContext.packageName)) return false
        try {
            // Remove DPC-controlled constraints before any attempt to relinquish ownership.
            policyManager.setStatusBarDisabled(admin, false)
            policyManager.setLockTaskPackages(admin, emptyArray())
            policyManager.clearPackagePersistentPreferredActivities(admin, appContext.packageName)
            if (store.suspendedPackages.isNotEmpty()) {
                val remaining = policyManager.setPackagesSuspended(admin, store.suspendedPackages.toTypedArray(), false)
                store.suspendedPackages = remaining.toSet()
                if (remaining.isNotEmpty()) Log.w(TAG, "Could not release all recorded packages")
            }
            MANAGED_USER_RESTRICTIONS.forEach { restriction ->
                runCatching { policyManager.clearUserRestriction(admin, restriction) }
            }
            if (Build.VERSION.SDK_INT >= 30) {
                policyManager.setUserControlDisabledPackages(admin, emptyList())
            }
            // Restore opportunistic DNS on owner exit; may not restore a prior custom provider.
            if (store.adultFilterApplied) {
                check(policyManager.setGlobalPrivateDnsModeOpportunistic(admin) == DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR)
                store.adultFilterApplied = false
            }
            policyManager.setUninstallBlocked(admin, appContext.packageName, false)
            // Android 8+ deprecates this; it is NOT guaranteed to work on Android 16/HyperOS.
            check(exit.permitted(store.armed, snapshot(persistClock = true).flags))
            policyManager.clearDeviceOwnerApp(appContext.packageName)
            if (!policyManager.isDeviceOwnerApp(appContext.packageName)) {
                store.armed = false
                store.suspendedPackages = emptySet()
                store.lastNight = false
                store.clearTestLock()
                store.testPoliciesApplied = false
                staticPoliciesApplied = false
                appliedNightState = null
                PolicyScheduler.cancel(appContext)
                return true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not exit Device Owner", e)
        }
        // Reconcile partially released settings while this app still owns the device.
        staticPoliciesApplied = false
        appliedNightState = null
        reconcile("owner-exit-incomplete", forceApply = true)
        return false
    }

    companion object {
        private const val PRIVATE_DNS_HOST = "family.cloudflare-dns.com"
        private val MANAGED_USER_RESTRICTIONS = listOf(
            UserManager.DISALLOW_ADD_USER,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_CONFIG_DATE_TIME
        )
    }
}

object PolicyScheduler {
    const val ACTION = "ir.night.guard.POLICY_ALARM"
    private const val REQUEST_CODE = 1001

    @Volatile
    private var lastScheduledTriggerMs: Long = 0L

    private fun alarmIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context.applicationContext,
            REQUEST_CODE,
            Intent(context.applicationContext, BootAndAlarmReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun cancel(context: Context) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        alarm.cancel(alarmIntent(context))
        lastScheduledTriggerMs = 0L
    }

    /**
     * Schedule only the next actual policy-changing boundary to minimize CPU wakeups:
     * - While test lock is active: include testLockEndSeconds.
     * - While armed + grace active: include graceEndSeconds.
     * - While armed (no grace): include next 23:00 (sleep lock start) or 05:00 (sleep lock end).
     */
    fun scheduleNext(
        context: Context,
        s: GuardSnapshot,
        store: GuardStore,
        forceReschedule: Boolean = false
    ) {
        val nowMs = System.currentTimeMillis()
        val hasActiveTest = s.has(NativePolicy.TEST_LOCK)
        if (!store.armed && !hasActiveTest) {
            cancel(context)
            return
        }
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val nowZdt = ZonedDateTime.now(PrayerClock.zone)

        val candidates = ArrayList<Long>(3)
        if (hasActiveTest) {
            candidates.add(NativePolicy.expiryAlarmMillis(s.testLockEndSeconds, nowMs))
        }
        if (store.armed) {
            if (s.has(NativePolicy.GRACE_ACTIVE)) {
                candidates.add(NativePolicy.expiryAlarmMillis(store.graceEndSeconds, nowMs))
            } else {
                candidates.add(nextClockMillis(nowZdt, 23, 0))
                candidates.add(nextClockMillis(nowZdt, 5, 0))
            }
        }
        val next = candidates.filter { it > nowMs }.minOrNull() ?: return

        if (!forceReschedule && lastScheduledTriggerMs == next) return
        val pending = alarmIntent(context)
        try {
            if (Build.VERSION.SDK_INT < 31 || alarm.canScheduleExactAlarms()) {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending)
            } else {
                Log.w(TAG, "Exact alarm permission absent; boundary can be late")
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending)
            }
            lastScheduledTriggerMs = next
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not schedule exact alarm", e)
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending)
            lastScheduledTriggerMs = next
        }
    }

    /** Lightweight foreground refresh timer covering noon window, test countdown, and policy transitions. */
    fun nextUiRefreshDelayMillis(s: GuardSnapshot, store: GuardStore): Long {
        val nowMs = System.currentTimeMillis()
        val nowZdt = ZonedDateTime.now(PrayerClock.zone)
        val halfWindowMs = NativePolicy.PRAYER_WINDOW_HALF_SECONDS * 1000L
        val todayNoonMs = s.noonSeconds * 1000L
        val tomorrowNoonMs = PrayerClock.estimatedNoon(nowZdt.toLocalDate().plusDays(1)) * 1000L

        val candidates = listOf(
            nextClockMillis(nowZdt, 23, 0),
            nextClockMillis(nowZdt, 5, 0),
            todayNoonMs - halfWindowMs,
            todayNoonMs + halfWindowMs,
            tomorrowNoonMs - halfWindowMs,
            store.graceEndSeconds * 1000L,
            store.testLockEndSeconds * 1000L
        ).filter { it > nowMs }

        val target = candidates.minOrNull() ?: (nowMs + 30L * 60_000L)
        val maxDelay = if (s.has(NativePolicy.TEST_LOCK)) 15_000L else 60L * 60_000L
        return (target - nowMs + 500L).coerceIn(1_000L, maxDelay)
    }

    private fun nextClockMillis(now: ZonedDateTime, hour: Int, minute: Int): Long {
        var target = now.toLocalDate().atTime(hour, minute).atZone(PrayerClock.zone)
        if (!target.isAfter(now)) target = target.plusDays(1)
        return target.toInstant().toEpochMilli()
    }
}
