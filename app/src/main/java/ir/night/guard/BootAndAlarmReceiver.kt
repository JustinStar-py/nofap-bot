package ir.night.guard

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Registered for LOCKED_BOOT_COMPLETED; DPC restrictions themselves survive app restart. */
class BootAndAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val appContext = context.applicationContext
        val pending = goAsync()
        GuardRuntime.policyExecutor.execute {
            try {
                val controller = GuardRuntime.coordinator(appContext)
                val forceApply = action in FORCE_APPLY_ACTIONS
                controller.reconcile("boot-or-alarm:$action", forceApply = forceApply)

                if (shouldRefreshPrayer(appContext, action)) {
                    GuardRuntime.networkExecutor.execute {
                        runCatching {
                            if (PrayerClock.refreshOnline(controller.store)) {
                                GuardRuntime.policyExecutor.execute {
                                    runCatching { controller.reconcile("prayer-refresh") }
                                        .onFailure { Log.e(TAG, "Post-prayer reconcile failed", it) }
                                }
                            }
                        }.onFailure { Log.w(TAG, "Prayer refresh failed", it) }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Reconciliation failed for $action", e)
            } finally {
                pending.finish()
            }
        }
    }

    private fun shouldRefreshPrayer(context: Context, action: String): Boolean {
        if (!GuardRuntime.isUserUnlocked(context)) return false
        return action == Intent.ACTION_BOOT_COMPLETED || action == PolicyScheduler.ACTION
    }

    companion object {
        private const val TAG = "BootAndAlarm"
        private val FORCE_APPLY_ACTIONS = setOf(
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        )
    }
}