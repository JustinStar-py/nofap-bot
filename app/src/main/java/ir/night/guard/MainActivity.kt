package ir.night.guard

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.AlarmClock
import android.provider.Settings
import android.telephony.SmsManager
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Native Kotlin UI. Restrictive system policies require separate Device Owner provisioning. */
class MainActivity : Activity() {
    private enum class MotionTier { OFF, LITE, FULL }

    private data class PageTransitionKey(
        val page: Int,
        val subState: Int,
        val onboardingStep: Int
    ) {
        fun serialize(): String = "$page:$subState:$onboardingStep"

        companion object {
            fun deserialize(raw: String?): PageTransitionKey? {
                val parts = raw?.split(':') ?: return null
                if (parts.size != 3) return null
                val p = parts[0].toIntOrNull() ?: return null
                val s = parts[1].toIntOrNull() ?: return null
                val o = parts[2].toIntOrNull() ?: return null
                return PageTransitionKey(p, s, o)
            }
        }
    }

    private data class PermissionStatus(
        val admin: Boolean,
        val owner: Boolean,
        val exact: Boolean,
        val battery: Boolean,
        val sms: Boolean,
        val notifications: Boolean
    ) {
        val readyCount: Int
            get() = listOf(admin, owner, exact, battery, sms, notifications).count { it }
        val totalCount: Int
            get() = 6
        val ratio: Float
            get() = readyCount.toFloat() / totalCount.toFloat()
    }

    private lateinit var controller: PolicyCoordinator
    private lateinit var root: LinearLayout

    private var powerManager: PowerManager? = null
    private var backdropDrawable: AppBackdropDrawable? = null

    private var dayShell: LinearLayout? = null
    private var dayScroll: ScrollView? = null
    private var dayNavBar: LinearLayout? = null
    private var navCells: List<LinearLayout> = emptyList()
    private var navIcons: List<TextView> = emptyList()
    private var navLabels: List<TextView> = emptyList()
    private var showingNightScreen: Boolean? = null

    // Tracks active night screen variant so test countdown updates in-place and transitions cleanly at 23:00
    private var nightScreenMode: Int = NIGHT_MODE_NONE
    private var nightCountdownView: TextView? = null

    // Hero breathing animation state (Home tab only, max 3 cycles)
    private var heroCardView: View? = null
    private var heroMoonView: View? = null
    private var heroBreathAnimator: ValueAnimator? = null

    // Page transition guard preserved across render() calls and savedInstanceState
    private var lastAnimatedPageKey: PageTransitionKey? = null
    private var subState = 0
    private var onboardingStep = 0

    private val springInterpolator = SpringInterpolator()
    private val easeOutInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    private var activeDialog: AlertDialog? = null
    private var page = 0
    private var busy = false
    private var density = 1f
    private var isLowRamDevice = false

    private var topInset = 0
    private var bottomInset = 0

    private val regularTypeface by lazy { Typeface.create("sans-serif", Typeface.NORMAL) }
    private val boldTypeface by lazy { Typeface.create("sans-serif-medium", Typeface.BOLD) }

    private val p: Palette
        get() = Palette.current

    // Keep night-screen dialogs dark even if day theme is set to light
    private fun dialogPalette(): Palette =
        if (showingNightScreen == true) Palette.DarkPalette else Palette.current

    // Live motion tier evaluated on demand from system animator toggle, RAM class, and battery saver
    private fun currentMotionTier(): MotionTier {
        if (!ValueAnimator.areAnimatorsEnabled()) return MotionTier.OFF
        val powerSave = powerManager?.isPowerSaveMode == true
        if (isLowRamDevice || powerSave) return MotionTier.LITE
        return MotionTier.FULL
    }

    private fun stopHeroBreathing() {
        heroBreathAnimator?.cancel()
        heroBreathAnimator = null
        heroCardView?.apply {
            scaleX = 1f
            scaleY = 1f
        }
        heroMoonView?.alpha = 1f
    }

    private fun stopAllMotion() {
        stopHeroBreathing()
        dayShell?.let { shell ->
            shell.animate().cancel()
            shell.alpha = 1f
        }
        if (::root.isInitialized) {
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i)
                child.animate().cancel()
                child.alpha = 1f
                child.translationY = 0f
                child.scaleX = 1f
                child.scaleY = 1f
            }
        }
        for (cell in navCells) {
            cell.animate().cancel()
            cell.scaleX = 1f
            cell.scaleY = 1f
        }
    }

    // Subtle native haptic confirmation without requiring VIBRATE permission
    private fun performSubtleHaptic(confirm: Boolean = true) {
        val target = window?.decorView ?: return
        val code = if (confirm && Build.VERSION.SDK_INT >= 30) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.KEYBOARD_TAP
        }
        runCatching { target.performHapticFeedback(code) }
    }

    private val refreshTick = Runnable {
        if (!isUiActive()) return@Runnable
        val snap = controller.snapshot(persistClock = false)
        val testExpired = snap.testLockEndSeconds > 0L && snap.nowSeconds >= snap.testLockEndSeconds
        val kioskChanged = (showingNightScreen == true) != controller.isKioskActive(snap)
        if (testExpired || kioskChanged) {
            GuardRuntime.policyExecutor.execute {
                val reconciled = runCatching { controller.reconcile("ui-refresh") }
                    .getOrNull() ?: return@execute
                GuardRuntime.mainHandler.post {
                    if (!isUiActive()) return@post
                    render(reconciled)
                    applyLockTaskState(reconciled)
                    scheduleForegroundRefresh(reconciled)
                }
            }
        } else {
            render(snap)
            applyLockTaskState(snap)
            scheduleForegroundRefresh(snap)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        density = resources.displayMetrics.density
        isLowRamDevice = getSystemService(ActivityManager::class.java)?.isLowRamDevice == true
        powerManager = getSystemService(PowerManager::class.java)
        controller = GuardRuntime.coordinator(this)
        Palette.current = if (controller.store.themeMode == GuardStore.THEME_LIGHT) {
            Palette.LightPalette
        } else {
            Palette.DarkPalette
        }

        if (savedInstanceState != null) {
            page = savedInstanceState.getInt(STATE_PAGE, 0).coerceIn(0, 3)
            subState = savedInstanceState.getInt(STATE_SUB_STATE, 0)
            onboardingStep = savedInstanceState.getInt(STATE_ONBOARDING_STEP, 0)
            lastAnimatedPageKey = PageTransitionKey.deserialize(
                savedInstanceState.getString(STATE_PAGE_GUARD_KEY)
            )
        }

        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        window.decorView.isForceDarkAllowed = false
        window.isNavigationBarContrastEnforced = false
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        }
        applyWindowBackdrop(Palette.current)

        createNotificationChannel()
        render()
        if (savedInstanceState == null && showingNightScreen != true) {
            requestNotificationPermissionIfNeeded()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_PAGE, page)
        outState.putInt(STATE_SUB_STATE, subState)
        outState.putInt(STATE_ONBOARDING_STEP, onboardingStep)
        lastAnimatedPageKey?.let {
            outState.putString(STATE_PAGE_GUARD_KEY, it.serialize())
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::controller.isInitialized) return
        val fastSnapshot = controller.snapshot(persistClock = false)
        render(fastSnapshot)
        applyLockTaskState(fastSnapshot)
        scheduleForegroundRefresh(fastSnapshot)

        GuardRuntime.policyExecutor.execute {
            val reconciled = runCatching { controller.reconcile("activity-resume") }
                .getOrNull() ?: return@execute
            GuardRuntime.mainHandler.post {
                if (!isUiActive()) return@post
                render(reconciled)
                applyLockTaskState(reconciled)
                scheduleForegroundRefresh(reconciled)
            }
        }

        if (GuardRuntime.isUserUnlocked(this)) {
            GuardRuntime.networkExecutor.execute {
                val updated = runCatching { PrayerClock.refreshOnline(controller.store) }
                    .getOrDefault(false)
                if (updated) {
                    GuardRuntime.mainHandler.post {
                        if (isUiActive()) {
                            render()
                            scheduleForegroundRefresh()
                        }
                    }
                }
            }
        }
    }

    override fun onPause() {
        stopAllMotion()
        super.onPause()
        GuardRuntime.mainHandler.removeCallbacks(refreshTick)
    }

    override fun onDestroy() {
        stopAllMotion()
        GuardRuntime.mainHandler.removeCallbacks(refreshTick)
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if ((requestCode == REQ_SEND_SMS || requestCode == REQ_POST_NOTIFICATIONS) && isUiActive()) {
            render()
        }
    }

    // Registers the notification channel before any runtime permission request or notification post
    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "وضعیت محافظ خواب شب",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "اعلان فعال بودن قفل شبانه و وضعیت سرویس پس‌زمینه"
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun isNotificationPermissionGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !isNotificationPermissionGranted() &&
            GuardRuntime.isUserUnlocked(this)
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_POST_NOTIFICATIONS
            )
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_POST_NOTIFICATIONS
            )
        }
    }

    private fun isUiActive(): Boolean = !isFinishing && !isDestroyed

    private fun applyLockTaskState(snapshot: GuardSnapshot) {
        if (controller.isDeviceOwner && controller.isKioskActive(snapshot)) {
            runCatching { startLockTask() }
        } else {
            runCatching { stopLockTask() }
        }
    }

    private fun scheduleForegroundRefresh(snapshot: GuardSnapshot = controller.snapshot(persistClock = false)) {
        GuardRuntime.mainHandler.removeCallbacks(refreshTick)
        var delayMs = PolicyScheduler.nextUiRefreshDelayMillis(snapshot, controller.store)
        // Minute-by-minute foreground refresh on Home tab in day mode for countdown bar & dusk tint
        if (!controller.isKioskActive(snapshot) && page == 0) {
            val nowMs = System.currentTimeMillis()
            val toNextMinute = (60_000L - (nowMs % 60_000L)) + 250L
            delayMs = minOf(delayMs, toNextMinute.coerceIn(1_000L, 60_250L))
        }
        GuardRuntime.mainHandler.postDelayed(refreshTick, delayMs)
    }

    private fun configureSystemBars(lightIcons: Boolean, statusColor: Int, navColor: Int) {
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (lightIcons) mask else 0, mask)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (lightIcons) {
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            } else {
                0
            }
        }
        if (Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            window.statusBarColor = statusColor
            @Suppress("DEPRECATION")
            window.navigationBarColor = navColor
        }
    }

    private fun attachInsets(target: View, onUpdate: () -> Unit) {
        target.setOnApplyWindowInsetsListener { _, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                top = bars.top
                bottom = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            if (top != topInset || bottom != bottomInset) {
                topInset = top
                bottomInset = bottom
                onUpdate()
            }
            insets
        }
        target.requestApplyInsets()
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private fun dpf(value: Float): Float = value * density

    private fun strokePx(dpVal: Float = 0.75f): Int = maxOf(1, (dpVal * density).roundToInt())

    private fun appBackdrop(palette: Palette, tehranHour: Int = PrayerClock.nowInTehran().hour): AppBackdropDrawable =
        AppBackdropDrawable(palette, tehranHour)

    private fun applyWindowBackdrop(palette: Palette) {
        val drawable = appBackdrop(palette, PrayerClock.nowInTehran().hour)
        backdropDrawable = drawable
        window.setBackgroundDrawable(drawable)
    }

    private fun syncBackdropAmbient() {
        val hour = PrayerClock.nowInTehran().hour
        val current = backdropDrawable
        if (current == null || current.palette != p) {
            applyWindowBackdrop(p)
        } else {
            current.updateHour(hour)
        }
    }

    // Builds a Liquid Glass surface: translucent fill, 0.75dp hairline stroke, and optional 40dp top sheen
    private fun glass(
        radiusDp: Int = R_CARD,
        fill: Int = p.glassFill,
        stroke: Int = p.hairline,
        sheen: Boolean = true,
        sheenColor: Int = p.sheen,
        strokeDp: Float = 0.75f
    ): Drawable {
        val strokeWidth = strokePx(strokeDp)
        val radiusPx = dpf(radiusDp.toFloat())
        val base = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusPx
            if (stroke != Color.TRANSPARENT) {
                setStroke(strokeWidth, stroke)
            }
        }
        if (!sheen || sheenColor == Color.TRANSPARENT) return base

        val innerRadius = (radiusPx - strokeWidth).coerceAtLeast(0f)
        val sheenLayer = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(sheenColor, sheenColor and 0x00FFFFFF)
        ).apply {
            cornerRadii = floatArrayOf(
                innerRadius, innerRadius,
                innerRadius, innerRadius,
                0f, 0f,
                0f, 0f
            )
        }
        return LayerDrawable(arrayOf(base, sheenLayer)).apply {
            setLayerHeight(1, dp(SHEEN_HEIGHT_DP))
            setLayerGravity(1, Gravity.TOP or Gravity.FILL_HORIZONTAL)
            setLayerInset(1, strokeWidth, strokeWidth, strokeWidth, 0)
        }
    }

    // Neutral Liquid Glass gradient surface for the hero card
    private fun glassGradient(
        radiusDp: Int,
        startColor: Int,
        endColor: Int,
        stroke: Int = p.hairline,
        sheen: Boolean = true
    ): Drawable {
        val strokeWidth = strokePx(0.75f)
        val radiusPx = dpf(radiusDp.toFloat())
        val base = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(startColor, endColor)
        ).apply {
            cornerRadius = radiusPx
            setStroke(strokeWidth, stroke)
        }
        if (!sheen) return base

        val innerRadius = (radiusPx - strokeWidth).coerceAtLeast(0f)
        val sheenLayer = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(p.sheen, p.sheen and 0x00FFFFFF)
        ).apply {
            cornerRadii = floatArrayOf(
                innerRadius, innerRadius,
                innerRadius, innerRadius,
                0f, 0f,
                0f, 0f
            )
        }
        return LayerDrawable(arrayOf(base, sheenLayer)).apply {
            setLayerHeight(1, dp(SHEEN_HEIGHT_DP))
            setLayerGravity(1, Gravity.TOP or Gravity.FILL_HORIZONTAL)
            setLayerInset(1, strokeWidth, strokeWidth, strokeWidth, 0)
        }
    }

    // Tiered press feedback sized to element class; OFF skips scale, LITE omits overshoot, FULL uses spring
    private fun pressable(target: View, pressScale: Float = SCALE_ROW): View {
        target.setOnTouchListener { v, event ->
            val tier = currentMotionTier()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (tier != MotionTier.OFF) {
                        v.animate().cancel()
                        v.animate()
                            .scaleX(pressScale)
                            .scaleY(pressScale)
                            .setDuration(90L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    when (tier) {
                        MotionTier.FULL -> {
                            v.animate()
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(260L)
                                .setInterpolator(springInterpolator)
                                .start()
                        }
                        MotionTier.LITE -> {
                            v.animate()
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(150L)
                                .setInterpolator(easeOutInterpolator)
                                .start()
                        }
                        MotionTier.OFF -> {
                            v.scaleX = 1f
                            v.scaleY = 1f
                        }
                    }
                }
            }
            false
        }
        return target
    }

    private fun text(label: String, size: Float, color: Int = p.ink, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = label
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
            includeFontPadding = true
            setLineSpacing(dp(3).toFloat(), 1.02f)
            typeface = if (bold) boldTypeface else regularTypeface
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

    private fun vertical(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
    }

    private fun row(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun card(
        parent: LinearLayout = root,
        fill: Int = p.dialogSolid,
        stroke: Int = Color.TRANSPARENT,
        radius: Int = R_CARD,
        padding: Int = 20,
        block: LinearLayout.() -> Unit
    ) {
        val panel = vertical().apply {
            background = glass(radiusDp = radius, fill = fill, stroke = stroke, sheen = false)
            setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
            elevation = 0f
        }
        parent.addView(panel, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        panel.block()
    }

    private fun space(target: LinearLayout, amount: Int) {
        target.addView(View(this), LinearLayout.LayoutParams(1, dp(amount)))
    }

    private fun pill(label: String, good: Boolean = true): TextView =
        text(label, 12f, if (good) p.green else p.amber, true).apply {
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = glass(
                radiusDp = R_PILL,
                fill = if (good) p.greenBg else p.amberBg,
                stroke = p.hairline,
                sheen = false
            )
            elevation = 0f
        }

    private fun item(
        parent: LinearLayout,
        symbol: String,
        heading: String,
        detail: String,
        actionText: String,
        enabled: Boolean = true,
        callback: () -> Unit
    ) {
        val wrap = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(68)
        }
        val icon = text(symbol, 22f, p.blueText, true).apply {
            gravity = Gravity.CENTER
            background = glass(
                radiusDp = R_INNER,
                fill = p.blueGlow,
                stroke = p.blueRim,
                sheen = false
            )
            elevation = 0f
        }
        wrap.addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) })
        val label = vertical()
        label.addView(text(heading, 16f, p.ink, true))
        label.addView(text(detail, 13f, p.muted))
        wrap.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
        val act = text(actionText, 12f, if (enabled) p.blueText else p.muted, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = glass(
                radiusDp = R_PILL,
                fill = if (enabled) p.blueGlow else p.disabled,
                stroke = if (enabled) p.blueRim else p.hairline,
                sheen = false
            )
            elevation = 0f
        }
        wrap.addView(act, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        wrap.isEnabled = enabled
        if (enabled) {
            wrap.setOnClickListener { callback() }
            pressable(wrap, SCALE_ROW)
        }
        parent.addView(wrap)
    }

    private fun divider(parent: LinearLayout) {
        parent.addView(
            View(this).apply { setBackgroundColor(p.line) },
            LinearLayout.LayoutParams(-1, strokePx(0.75f)).apply {
                marginStart = dp(52)
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
        )
    }

    private fun section(title: String, subtitle: String? = null) {
        root.addView(
            text(title, 18f, p.ink, true),
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(16)
                bottomMargin = dp(4)
            }
        )
        if (subtitle != null) {
            root.addView(
                text(subtitle, 12f, p.muted),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
            )
        }
    }

    private fun readPermissionStatus(): PermissionStatus {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        val receiver = ComponentName(this, GuardAdminReceiver::class.java)
        val admin = dpm?.isAdminActive(receiver) == true
        val owner = dpm?.isDeviceOwnerApp(packageName) == true
        val exact = Build.VERSION.SDK_INT < 31 ||
            getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
        val battery = powerManager?.isIgnoringBatteryOptimizations(packageName) == true
        val sms = checkSelfPermission(Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED
        val notifications = isNotificationPermissionGranted()
        return PermissionStatus(admin, owner, exact, battery, sms, notifications)
    }

    private fun render(snapshot: GuardSnapshot = controller.snapshot(persistClock = false)) {
        if (controller.isKioskActive(snapshot)) {
            renderNight(snapshot)
            return
        }
        ensureDayShell()
        syncBackdropAmbient()
        configureSystemBars(
            lightIcons = !p.isDark,
            statusColor = Color.TRANSPARENT,
            navColor = Color.TRANSPARENT
        )
        if (page != 0) {
            stopHeroBreathing()
            heroCardView = null
            heroMoonView = null
        }

        val currentKey = PageTransitionKey(page, subState, onboardingStep)
        val pageChanged = currentKey != lastAnimatedPageKey

        root.removeAllViews()
        header()
        when (page) {
            0 -> home(snapshot)
            1 -> protection(snapshot)
            2 -> permissions()
            3 -> progress()
        }
        updateNavSelection(animated = pageChanged)

        if (pageChanged) {
            lastAnimatedPageKey = currentKey
            animatePageEntrance(root)
            if (page == 0) {
                startHeroBreathing()
            }
        }
    }

    // Staggered card entrance executed strictly on page root and strictly when PageTransitionKey changes
    private fun animatePageEntrance(container: LinearLayout) {
        val tier = currentMotionTier()
        if (tier == MotionTier.OFF) return
        val startIndex = 1 // Keep top brand header anchored across tab switches
        if (container.childCount <= startIndex) return

        if (tier == MotionTier.LITE) {
            for (i in startIndex until container.childCount) {
                val child = container.getChildAt(i)
                child.animate().cancel()
                child.alpha = 0.72f
                child.translationY = 0f
                child.animate()
                    .alpha(1f)
                    .setDuration(150L)
                    .setInterpolator(easeOutInterpolator)
                    .start()
            }
            return
        }

        val slidePx = dp(12).toFloat()
        val maxStaggered = minOf(container.childCount, startIndex + 7)
        for (i in startIndex until container.childCount) {
            val child = container.getChildAt(i)
            child.animate().cancel()
            val slot = (i - startIndex).coerceAtMost(maxStaggered - startIndex)
            child.alpha = 0f
            child.translationY = slidePx
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(slot * 36L)
                .setDuration(260L)
                .setInterpolator(easeOutInterpolator)
                .start()
        }
    }

    // Gentle 3-cycle breathing on Home hero card; FULL tier only, stopped on pause/night/low-RAM/power-save
    private fun startHeroBreathing() {
        stopHeroBreathing()
        if (currentMotionTier() != MotionTier.FULL) return
        if (showingNightScreen == true || page != 0) return
        if (heroCardView == null) return

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = HERO_BREATH_HALF_CYCLE_MS
            repeatMode = ValueAnimator.REVERSE
            repeatCount = HERO_BREATH_REPEAT_COUNT // 6 half-cycles = exactly 3 full breath cycles
            interpolator = easeOutInterpolator
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                val scale = 1f + (0.011f * v)
                heroCardView?.scaleX = scale
                heroCardView?.scaleY = scale
                heroMoonView?.alpha = 0.88f + (0.12f * v)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (heroBreathAnimator === animation) {
                        heroBreathAnimator = null
                    }
                    heroCardView?.scaleX = 1f
                    heroCardView?.scaleY = 1f
                    heroMoonView?.alpha = 1f
                }

                override fun onAnimationCancel(animation: Animator) {
                    heroCardView?.scaleX = 1f
                    heroCardView?.scaleY = 1f
                    heroMoonView?.alpha = 1f
                }
            })
        }
        heroBreathAnimator = animator
        animator.start()
    }

    private fun animateThemeTransition() {
        val tier = currentMotionTier()
        if (tier == MotionTier.OFF) return
        val shell = dayShell ?: return
        shell.animate().cancel()
        shell.alpha = if (tier == MotionTier.FULL) 0.62f else 0.80f
        shell.animate()
            .alpha(1f)
            .setDuration(if (tier == MotionTier.FULL) 240L else 140L)
            .setInterpolator(easeOutInterpolator)
            .start()
    }

    private fun ensureDayShell() {
        if (showingNightScreen == false && dayShell != null) return
        // Leave outer transparent so window appBackdrop() radial glows remain visible
        val outer = vertical()
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        root = vertical()
        scroll.addView(root)
        outer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val bar = buildBottomNav()
        outer.addView(
            bar,
            LinearLayout.LayoutParams(-1, -2).apply {
                marginStart = dp(20)
                marginEnd = dp(20)
                topMargin = dp(8)
                bottomMargin = bottomInset + dp(NAV_BAR_BOTTOM_MARGIN_DP)
            }
        )

        dayShell = outer
        dayScroll = scroll
        dayNavBar = bar
        showingNightScreen = false
        nightScreenMode = NIGHT_MODE_NONE
        nightCountdownView = null
        applyDayPadding()
        attachInsets(outer) { applyDayPadding() }
        setContentView(outer)
    }

    private fun applyDayPadding() {
        if (::root.isInitialized) {
            root.setPadding(
                dp(20),
                topInset + dp(16),
                dp(20),
                dp(NAV_BAR_HEIGHT_DP + NAV_BAR_BOTTOM_MARGIN_DP)
            )
        }
        dayNavBar?.let { bar ->
            val lp = bar.layoutParams as? LinearLayout.LayoutParams ?: return@let
            val desiredBottom = bottomInset + dp(NAV_BAR_BOTTOM_MARGIN_DP)
            if (lp.bottomMargin != desiredBottom) {
                lp.bottomMargin = desiredBottom
                bar.layoutParams = lp
            }
        }
    }

    private fun buildBottomNav(): LinearLayout {
        val bar = row().apply {
            background = glass(
                radiusDp = R_BAR,
                fill = p.glassBar,
                stroke = p.hairline,
                sheen = true
            )
            minimumHeight = dp(NAV_BAR_HEIGHT_DP)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            elevation = 0f
        }
        val labels = listOf("خانه", "محافظت", "دسترسی‌ها", "پیشرفت")
        val symbols = listOf("⌂", "♢", "⚙", "◉")
        val cells = ArrayList<LinearLayout>(4)
        val icons = ArrayList<TextView>(4)
        val texts = ArrayList<TextView>(4)

        for (i in labels.indices) {
            val cell = vertical().apply {
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(4), dp(4), dp(4))
                elevation = 0f
            }
            val iconView = text(symbols[i], 20f, p.muted, true).apply { gravity = Gravity.CENTER }
            val labelView = text(labels[i], 12f, p.muted, false).apply { gravity = Gravity.CENTER }
            cell.addView(iconView)
            cell.addView(labelView)
            cell.setOnClickListener {
                if (page != i) {
                    page = i
                    dayScroll?.scrollTo(0, 0)
                    render()
                    scheduleForegroundRefresh()
                }
            }
            pressable(cell, SCALE_PILL)
            // Add spacing strictly between cells to keep capsule symmetry
            bar.addView(
                cell,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (i < labels.lastIndex) marginEnd = dp(4)
                }
            )
            cells.add(cell)
            icons.add(iconView)
            texts.add(labelView)
        }
        navCells = cells
        navIcons = icons
        navLabels = texts
        return bar
    }

    private fun updateNavSelection(animated: Boolean = false) {
        for (i in navCells.indices) {
            val selected = i == page
            navCells[i].isSelected = selected
            navCells[i].background = if (selected) {
                glass(
                    radiusDp = R_NAV_PILL,
                    fill = p.blueGlow,
                    stroke = p.blueRim,
                    sheen = false
                )
            } else {
                null
            }
            if (!selected) {
                navCells[i].setBackgroundColor(Color.TRANSPARENT)
            }
            navIcons[i].setTextColor(if (selected) p.blueText else p.muted)
            navLabels[i].setTextColor(if (selected) p.blueText else p.muted)
            navLabels[i].typeface = if (selected) boldTypeface else regularTypeface
        }
        if (animated && page in navCells.indices && currentMotionTier() == MotionTier.FULL) {
            val activeCell = navCells[page]
            activeCell.animate().cancel()
            activeCell.scaleX = 0.88f
            activeCell.scaleY = 0.88f
            activeCell.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(300L)
                .setInterpolator(springInterpolator)
                .start()
        }
    }

    private fun header() {
        val head = row()
        val title = when (page) {
            1 -> "محافظت"
            2 -> "دسترسی‌ها"
            3 -> "پیشرفت"
            else -> "محافظ خواب شب"
        }
        head.addView(text(title, 32f, p.ink, true), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(pill(if (controller.store.armed) "فعال" else "آزمایشی", controller.store.armed))
        root.addView(head, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(20) })
    }

    private fun home(s: GuardSnapshot) {
        val phaseFraction = computeMoonPhaseFraction(s.nowSeconds)
        val phaseLabel = moonPhasePersianLabel(phaseFraction)
        val tehranNow = PrayerClock.nowInTehran()
        val minuteOfDay = tehranNow.hour * 60 + tehranNow.minute

        // Neutral Liquid Glass hero card with real moon phase and thin minute-by-minute countdown bar
        val hero = vertical().apply {
            background = glassGradient(
                radiusDp = R_CARD,
                startColor = p.heroA,
                endColor = p.heroB,
                stroke = p.hairline,
                sheen = true
            )
            setPadding(dp(24), dp(24), dp(24), dp(24))
            elevation = 0f
        }
        val heroTop = row()
        val heroTitleCol = vertical()
        heroTitleCol.addView(text("☾  برنامه خواب", 16f, p.blueText, true))
        heroTitleCol.addView(text("فاز امشب: $phaseLabel", 12f, p.muted))
        heroTop.addView(heroTitleCol, LinearLayout.LayoutParams(0, -2, 1f))

        val moonView = MoonPhaseView(
            context = this,
            phase = phaseFraction,
            litColor = if (p.isDark) Color.rgb(226, 236, 255) else p.blue,
            unlitColor = if (p.isDark) Color.rgb(18, 26, 46) else Color.rgb(214, 224, 245),
            rimColor = p.blueRim
        )
        heroTop.addView(moonView, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(12) })
        hero.addView(heroTop, LinearLayout.LayoutParams(-1, -2))

        space(hero, 12)
        hero.addView(text("۲۳:۰۰   —   ۰۵:۰۰", 32f, p.ink, true))
        space(hero, 8)
        hero.addView(
            text(
                if (controller.store.armed) "قفل شب هر شب به‌صورت خودکار اجرا می‌شود."
                else "برای فعال‌کردن محافظ، ابتدا دسترسی‌ها را بررسی کن.",
                14f,
                p.heroSub
            )
        )

        // Thin minute-by-minute countdown bar to 23:00 (day mode only, never seconds)
        space(hero, 14)
        val countdownInfo = formatSleepCountdown(minuteOfDay, s.has(NativePolicy.GRACE_ACTIVE))
        hero.addView(text(countdownInfo.first, 12f, p.muted))
        space(hero, 6)
        val barTrack = row().apply {
            background = glass(
                radiusDp = 6,
                fill = p.glassInner,
                stroke = Color.TRANSPARENT,
                sheen = false
            )
            clipToOutline = true
        }
        val fillWeight = countdownInfo.second.coerceIn(0.02f, 1f)
        val barColor = if (tehranNow.hour >= 19) p.amber else p.blue
        val barFill = View(this).apply {
            background = GradientDrawable().apply {
                setColor(barColor)
                cornerRadius = dpf(6f)
            }
        }
        barTrack.addView(barFill, LinearLayout.LayoutParams(0, dp(4), fillWeight))
        if (fillWeight < 1f) {
            barTrack.addView(View(this), LinearLayout.LayoutParams(0, dp(4), 1f - fillWeight))
        }
        hero.addView(barTrack, LinearLayout.LayoutParams(-1, dp(4)))

        space(hero, 16)
        val ownerReady = controller.isDeviceOwner
        val state = text(
            if (ownerReady) "حالت مدیریتی کامل: آماده"
            else "فعال‌سازی اولیه لازم است",
            12f,
            if (ownerReady) p.green else p.blueText,
            true
        ).apply {
            background = glass(
                radiusDp = R_PILL,
                fill = if (ownerReady) p.greenBg else p.heroStateFill,
                stroke = if (ownerReady) p.hairline else p.blueRim,
                sheen = false
            )
            setPadding(dp(12), dp(8), dp(12), dp(8))
            elevation = 0f
        }
        hero.addView(state, LinearLayout.LayoutParams(-2, -2))
        heroCardView = hero
        heroMoonView = moonView
        root.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })

        if (s.clockSuspect) {
            card(fill = p.warnFill, stroke = p.hairline) {
                addView(text("ساعت گوشی نیاز به بررسی دارد", 16f, p.warnTitle, true))
                space(this, 4)
                addView(text("ممکن است زمان قفل درست محاسبه نشود.", 13f, p.muted))
                if (s.has(NativePolicy.PRAYER_WINDOW)) {
                    space(this, 8)
                    item(this, "!", "تأیید ساعت", "با رمز فرد مورد اعتماد", "بررسی") {
                        reviewClockAlert()
                    }
                }
            }
        }
        section("دسترسی سریع", "کارهای ضروری، همیشه در دسترس")
        card {
            item(this, "☎", "تماس تلفنی", "با هر شماره‌ای تماس بگیر", "تماس") { dial() }
            divider(this)
            item(this, "✉", "ارسال پیامک", "ارسال مستقیم از داخل برنامه", "پیامک") { sms() }
            divider(this)
            item(this, "◷", "ساعت و آلارم", "تنظیم زنگ هشدار", "بازکردن") {
                safeStart(Intent(AlarmClock.ACTION_SET_ALARM))
            }
        }
        section("وضعیت امروز")
        card {
            val sourceLabel = if (controller.store.prayerSource == PrayerClock.SOURCE_ONLINE) {
                "اذان ظهر یزد (آنلاین)"
            } else {
                "اذان ظهر یزد (برآورد آفلاین)"
            }
            item(this, "◉", sourceLabel, timestamp(s.noonSeconds), "جزئیات") {
                alert("تنظیمات از ۳۰ دقیقه پیش از اذان ظهر تا ۳۰ دقیقه بعد از آن قابل تغییر هستند.")
            }
            divider(this)
            item(
                this,
                "▣",
                "برنامه‌های محدودشده",
                "${controller.store.selectedPackages.size} برنامه انتخاب شده",
                "مدیریت"
            ) {
                page = 1
                render()
                scheduleForegroundRefresh()
            }
        }
        val permStatus = readPermissionStatus()
        card(fill = p.pale, stroke = p.blueRim) {
            val headRow = row()
            val ring = ReadinessRingView(
                context = this@MainActivity,
                ratio = permStatus.ratio,
                label = "${permStatus.readyCount}/${permStatus.totalCount}",
                trackColor = p.glassInner,
                fillColor = if (permStatus.readyCount == permStatus.totalCount) p.green else p.blueText,
                textColor = p.ink,
                labelTypeface = boldTypeface
            )
            headRow.addView(ring, LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginEnd = dp(12) })
            val copy = vertical()
            copy.addView(text("دسترسی‌های لازم", 16f, p.ink, true))
            space(copy, 2)
            copy.addView(
                text(
                    if (permStatus.readyCount == permStatus.totalCount) {
                        "همه ${permStatus.totalCount} دسترسی آماده است."
                    } else {
                        "${permStatus.readyCount} از ${permStatus.totalCount} مورد آماده؛ با یک لمس به تنظیمات برو."
                    },
                    13f,
                    p.muted
                )
            )
            headRow.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
            addView(headRow, LinearLayout.LayoutParams(-1, -2))
            space(this, 12)
            buttonIn(this, "بررسی دسترسی‌ها", true) {
                page = 2
                render()
                scheduleForegroundRefresh()
            }
        }
    }

    private fun formatSleepCountdown(minuteOfDay: Int, graceActive: Boolean): Pair<String, Float> {
        val dayStart = NativePolicy.NIGHT_END_MINUTE // 05:00 = 300
        val dayEnd = NativePolicy.NIGHT_START_MINUTE // 23:00 = 1380
        val awakeSpan = (dayEnd - dayStart).toFloat() // 1080 minutes
        if (minuteOfDay in dayStart until dayEnd) {
            val elapsed = minuteOfDay - dayStart
            val remaining = dayEnd - minuteOfDay
            val hours = remaining / 60
            val mins = remaining % 60
            val label = when {
                hours > 0 && mins > 0 -> "تا قفل ۲۳:۰۰: $hours ساعت و $mins دقیقه"
                hours > 0 -> "تا قفل ۲۳:۰۰: $hours ساعت"
                else -> "تا قفل ۲۳:۰۰: $mins دقیقه"
            }
            return label to (elapsed / awakeSpan).coerceIn(0f, 1f)
        }
        val label = if (graceActive) {
            "بازه شبانه — آزادی ۴۸ ساعته فعال است"
        } else {
            "در بازه شبانه ۲۳:۰۰ تا ۰۵:۰۰"
        }
        return label to 1f
    }

    private fun computeMoonPhaseFraction(nowSeconds: Long): Float {
        val raw = ((nowSeconds - REF_NEW_MOON_SECONDS) / SYNODIC_MONTH_SECONDS) % 1.0
        return (if (raw < 0.0) raw + 1.0 else raw).toFloat()
    }

    private fun moonPhasePersianLabel(phase: Float): String = when {
        phase < 0.03f || phase >= 0.97f -> "ماه نو"
        phase < 0.22f -> "هلال افزاینده"
        phase < 0.28f -> "تربیع اول"
        phase < 0.47f -> "محدب افزاینده"
        phase < 0.53f -> "ماه کامل"
        phase < 0.72f -> "محدب کاهنده"
        phase < 0.78f -> "تربیع آخر"
        else -> "هلال کاهنده"
    }

    private fun protection(s: GuardSnapshot) {
        section("قوانین محافظ", "این قوانین فقط در زمان مجاز قابل تغییر هستند")
        card {
            item(this, "☾", "قفل خواب", "هر شب ساعت ۲۳ تا ۰۵", "ثابت") {
                alert("قفل خواب از ساعت ۲۳ تا ۰۵ فعال می‌شود. تغییر قوانین فقط در پنجره ظهر امکان‌پذیر است.")
            }
            divider(this)
            item(this, "☀", "پنجره تنظیمات", "نیم ساعت قبل و بعد از اذان ظهر یزد", "اطلاعات") {
                alert("در این یک ساعت، قوانین قابل تغییرند؛ قفل‌ها خودکار خاموش نمی‌شوند.")
            }
            divider(this)
            item(
                this,
                "⌛",
                "آزادی اضطراری",
                if (s.has(NativePolicy.GRACE_ACTIVE)) {
                    "فعال تا ${timestamp(controller.store.graceEndSeconds)}"
                } else {
                    "۴۸ ساعت با رمز فرد مورد اعتماد"
                },
                "رمز"
            ) {
                askRecovery()
            }
        }
        // Test timer card available outside real night without requiring noon edit window
        card {
            val testDetail = if (controller.isDeviceOwner) {
                "قفل فوری برنامه‌ها برای مدت دلخواه (۱ تا ۱۲۰ دقیقه)"
            } else {
                "شبیه‌سازی — بدون Device Owner"
            }
            item(this, "⏱", "آزمایش قفل (تایمر تست)", testDetail, "شروع") {
                showTestTimerDialog()
            }
        }
        section("برنامه‌ها و سایت‌ها")
        card {
            val selected = controller.store.selectedPackages
            val detail = if (controller.store.armed && s.has(NativePolicy.BLOCK_SELECTED)) {
                val confirmed = selected.intersect(controller.store.suspendedPackages).size
                "اعمال محدودیت برای $confirmed از ${selected.size} انتخاب ثبت شده"
            } else "${selected.size} مورد انتخاب شده"
            item(
                this,
                "▦",
                "برنامه‌های منتخب",
                detail,
                "انتخاب"
            ) {
                chooseApps()
            }
            divider(this)
            item(
                this,
                "◎",
                "فیلتر سایت‌های بزرگسالان",
                if (controller.store.adultSiteFilter) "درخواست فیلتر روشن است" else "خاموش",
                "تنظیم"
            ) {
                changeSiteFilter()
            }
            divider(this)
            item(this, "✧", "رمز فرد مورد اعتماد", "تعریف یا تغییر رمز ثابت", "تنظیم") {
                configureTrustedCode()
            }
        }
        // Visual theme preference switch: always accessible in day mode without canEdit() restriction
        section("ظاهر برنامه", "تغییر تم روزانه؛ صفحه قفل شب همیشه مشکی خالص می‌ماند")
        card {
            val switchContainer = row().apply {
                background = glass(
                    radiusDp = R_INNER,
                    fill = p.glassInner,
                    stroke = p.hairline,
                    sheen = false
                )
                setPadding(dp(4), dp(4), dp(4), dp(4))
                elevation = 0f
            }
            val darkSelected = p.isDark
            val darkBtn = text("☾  تیره", 14f, if (darkSelected) Color.WHITE else p.muted, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = if (darkSelected) {
                    glass(radiusDp = R_PILL, fill = p.blue, stroke = p.blueRim, sheen = true)
                } else {
                    null
                }
                if (!darkSelected) setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { applyThemeMode(GuardStore.THEME_DARK) }
            }
            val lightBtn = text("☀  روشن", 14f, if (!darkSelected) Color.WHITE else p.muted, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = if (!darkSelected) {
                    glass(radiusDp = R_PILL, fill = p.blue, stroke = p.blueRim, sheen = true)
                } else {
                    null
                }
                if (darkSelected) setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { applyThemeMode(GuardStore.THEME_LIGHT) }
            }
            pressable(darkBtn, SCALE_PILL)
            pressable(lightBtn, SCALE_PILL)
            switchContainer.addView(darkBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
            switchContainer.addView(lightBtn, LinearLayout.LayoutParams(0, -2, 1f))
            addView(switchContainer, LinearLayout.LayoutParams(-1, -2))
        }
        if (!controller.store.armed) {
            card(fill = p.pale, stroke = p.blueRim) {
                addView(text("شروع محافظت", 18f, p.ink, true))
                space(this, 4)
                addView(text("قبل از شروع، مجوزها و تماس اضطراری را آزمایش کن.", 13f, p.muted))
                space(this, 12)
                buttonIn(this, "شروع حالت سخت‌گیرانه", true) { confirmArm() }
            }
        } else {
            card {
                val status = if (s.has(NativePolicy.SETTINGS_ALLOWED)) "درخواست خروج" else "مشاهده زمان"
                item(this, "↩", "خروج از حالت سخت‌گیرانه", noonWindowToday(s), status) {
                    confirmRemoval()
                }
            }
        }
        if (!controller.canEdit(s) && controller.store.armed) {
            card(fill = p.lockWarnFill, stroke = p.hairline) {
                addView(text("تغییر تنظیمات فعلاً بسته است", 14f, p.amber, true))
                space(this, 4)
                addView(
                    text(
                        "از نیم ساعت قبل تا نیم ساعت بعد از اذان ظهر می‌توانی قوانین را تغییر بدهی.",
                        13f,
                        p.muted
                    )
                )
            }
        }
    }

    // Persists selected theme, updates backdrop, and rebuilds day shell with smooth cross-fade
    private fun applyThemeMode(mode: String) {
        if (controller.store.themeMode == mode) return
        stopAllMotion()
        controller.store.themeMode = mode
        Palette.current = if (mode == GuardStore.THEME_LIGHT) {
            Palette.LightPalette
        } else {
            Palette.DarkPalette
        }
        applyWindowBackdrop(Palette.current)
        dayShell = null
        showingNightScreen = null
        render()
        animateThemeTransition()
    }

    private fun permissions() {
        val status = readPermissionStatus()
        val admin = status.admin
        val owner = status.owner
        val exact = status.exact
        val battery = status.battery
        val smsPermission = status.sms
        val notifPermission = status.notifications

        section("دسترسی‌های برنامه", "روی هر مورد بزن تا صفحه مربوط در گوشی باز شود")
        card(fill = p.pale, stroke = p.blueRim) {
            val summary = row()
            val ring = ReadinessRingView(
                context = this@MainActivity,
                ratio = status.ratio,
                label = "${status.readyCount}/${status.totalCount}",
                trackColor = p.glassInner,
                fillColor = if (status.readyCount == status.totalCount) p.green else p.blueText,
                textColor = p.ink,
                labelTypeface = boldTypeface
            )
            summary.addView(ring, LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginEnd = dp(16) })
            val info = vertical()
            info.addView(text("آمادگی دسترسی‌ها", 16f, p.ink, true))
            space(info, 4)
            val readyDesc = when {
                status.readyCount == status.totalCount -> "همه دسترسی‌های کلیدی فعال و آماده هستند."
                owner -> "${status.readyCount} از ${status.totalCount} مورد آماده است؛ Device Owner فعال است."
                else -> "${status.readyCount} از ${status.totalCount} مورد آماده است؛ موارد باقی‌مانده را تکمیل کن."
            }
            info.addView(text(readyDesc, 13f, p.muted))
            summary.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            addView(summary, LinearLayout.LayoutParams(-1, -2))
        }
        card {
            item(
                this,
                "♢",
                "مدیر دستگاه (Device Admin)",
                if (admin) "فعال شده" else "برای دسترسی پایه مدیریتی",
                if (admin) "فعال ✓" else "فعال‌کردن"
            ) {
                if (admin) {
                    alert("مدیر دستگاه فعال است. برای حالت سخت‌گیرانه‌تر، Device Owner جداگانه لازم است.")
                } else {
                    requestDeviceAdmin()
                }
            }
            divider(this)
            item(
                this,
                "▣",
                "مدیریت کامل (Device Owner)",
                if (owner) "روی این دستگاه فعال است" else "به راه‌اندازی ویژه نیاز دارد",
                if (owner) "فعال ✓" else "راهنما"
            ) { explainOwner() }
            divider(this)
            item(
                this,
                "◷",
                "زمان‌بندی دقیق",
                if (exact) "مجوز فعال است" else "برای شروع دقیق قفل ساعت ۲۳",
                if (exact) "فعال ✓" else "اجازه"
            ) {
                if (exact) {
                    alert("مجوز زمان‌بندی دقیق فعال است.")
                } else {
                    safeStart(
                        Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:$packageName")
                        )
                    )
                }
            }
            divider(this)
            item(
                this,
                "⚡",
                "تنظیمات باتری",
                if (battery) "محدودیت پس‌زمینه برداشته شده" else "برای جلوگیری از بسته‌شدن برنامه",
                "بازکردن"
            ) { batterySettings() }
            divider(this)
            item(
                this,
                "✉",
                "اجازه ارسال پیامک",
                if (smsPermission) "فعال است" else "برای ارسال مستقیم پیامک",
                if (smsPermission) "فعال ✓" else "اجازه"
            ) {
                if (smsPermission) {
                    alert("اجازه ارسال پیامک فعال است.")
                } else {
                    requestPermissions(arrayOf(Manifest.permission.SEND_SMS), REQ_SEND_SMS)
                }
            }
            divider(this)
            item(
                this,
                "◈",
                "اجازه اعلان‌ها",
                if (notifPermission) "فعال است" else "برای نمایش وضعیت قفل شبانه و سرویس پس‌زمینه",
                if (notifPermission) "فعال ✓" else "اجازه"
            ) {
                if (notifPermission) {
                    alert("اجازه اعلان‌ها فعال است.")
                } else {
                    requestNotificationPermission()
                }
            }
            divider(this)
            item(this, "⚙", "صفحه اطلاعات برنامه", "مجوزها، باتری و تنظیمات پیشرفته", "تنظیمات") {
                appInfo()
            }
        }
        card(fill = p.pale, stroke = p.blueRim) {
            addView(text("تفاوت دو حالت", 16f, p.ink, true))
            space(this, 8)
            addView(
                text(
                    "Device Admin با یک دکمه فعال می‌شود، اما جلوی همه روش‌های حذف را نمی‌گیرد. برای محافظت قوی‌تر باید گوشی جداگانه در حالت Device Owner راه‌اندازی شود.",
                    14f,
                    p.muted
                )
            )
            if (owner && !controller.store.armed) {
                space(this, 12)
                buttonIn(this, "لغو راه‌اندازی مدیریت کامل", false) { confirmSetupExit() }
            }
        }
    }

    private fun pathTitleForDays(days: Long): String = when {
        days == 0L -> "آغاز مسیر"
        days <= 2L -> "قدم‌های نخست"
        days <= 6L -> "ساختن ریتم"
        days <= 13L -> "همراه هفته"
        days <= 29L -> "ریشه‌دار"
        days <= 59L -> "نگهبان آرامش"
        days <= 89L -> "استوار"
        else -> "هم‌مسیر پایدار"
    }

    private fun progress() {
        section("پیشرفت من", "هر روز، یک قدم رو به جلو")
        val unlocked = GuardRuntime.isUserUnlocked(this)
        val pPrefs = if (unlocked) getSharedPreferences("habit", MODE_PRIVATE) else null
        val start = pPrefs?.getLong("start", System.currentTimeMillis()) ?: System.currentTimeMillis()
        if (pPrefs != null && !pPrefs.contains("start")) pPrefs.edit().putLong("start", start).apply()
        val days = Duration.ofMillis(System.currentTimeMillis() - start).toDays().coerceAtLeast(0)
        val pathTitle = pathTitleForDays(days)
        val weekNumber = (days / 7L) + 1L
        val filledInCycle = if (days == 0L) 0 else ((days - 1L) % 7L + 1L).toInt()
        val fullWeek = filledInCycle == 7

        card(fill = p.pale, stroke = p.blueRim) {
            addView(text("$days", 44f, p.blueText, true).apply { gravity = Gravity.CENTER })
            addView(text("روز از شروع مسیر", 18f, p.ink, true).apply { gravity = Gravity.CENTER })
            space(this, 10)
            val badge = text("✦  $pathTitle", 12f, p.blueText, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(6), dp(14), dp(6))
                background = glass(
                    radiusDp = R_PILL,
                    fill = p.blueGlow,
                    stroke = p.blueRim,
                    sheen = false
                )
                elevation = 0f
            }
            addView(badge, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
            space(this, 16)

            // 7-day rhythm dots derived purely from existing day count (no new persistence)
            val dotsRow = row().apply { gravity = Gravity.CENTER }
            for (dayIdx in 1..7) {
                val completed = dayIdx <= filledInCycle
                val current = !fullWeek && dayIdx == filledInCycle + 1
                val dotFill = when {
                    completed && fullWeek -> p.green
                    completed -> p.blue
                    current -> p.blueGlow
                    else -> p.glassInner
                }
                val dotStroke = when {
                    completed && fullWeek -> p.hairline
                    completed || current -> p.blueRim
                    else -> p.hairline
                }
                val dotTextColor = when {
                    completed -> Color.WHITE
                    current -> p.blueText
                    else -> p.muted
                }
                val dot = text("$dayIdx", 12f, dotTextColor, completed || current).apply {
                    gravity = Gravity.CENTER
                    background = glass(
                        radiusDp = R_PILL,
                        fill = dotFill,
                        stroke = dotStroke,
                        sheen = completed
                    )
                    elevation = 0f
                }
                dotsRow.addView(
                    dot,
                    LinearLayout.LayoutParams(dp(30), dp(30)).apply {
                        if (dayIdx < 7) marginEnd = dp(6)
                    }
                )
            }
            addView(dotsRow, LinearLayout.LayoutParams(-1, -2))
            space(this, 10)
            val rhythmLabel = if (days == 0L) {
                "هفته ۱ — روز نخست در جریان است"
            } else {
                "هفته $weekNumber — $filledInCycle از ۷ روز این چرخه"
            }
            addView(text(rhythmLabel, 12f, p.muted).apply { gravity = Gravity.CENTER })
            space(this, 12)
            addView(text("این عدد برای کمک به پیگیری عادته، نه قضاوت‌کردن درباره خودت.", 13f, p.muted))
        }
        if (pPrefs != null) {
            card {
                item(this, "↻", "شروع دوباره شمارنده", "با تأیید خودت", "شروع") {
                    showDialog(
                        dialogBuilder()
                            .setTitle("شروع دوباره")
                            .setMessage("شمارنده از امروز دوباره شروع شود؟")
                            .setNegativeButton("انصراف", null)
                            .setPositiveButton("بله") { _, _ ->
                                pPrefs.edit().putLong("start", System.currentTimeMillis()).apply()
                                render()
                            }
                    )
                }
            }
        }
        card {
            item(this, "+", "کمک فوری", "آزادی ۴۸ ساعته با رمز ثابت", "ورود رمز") { askRecovery() }
        }
    }

    private fun renderNight(snapshot: GuardSnapshot) {
        stopAllMotion()
        // Always pure OLED black regardless of selected day theme; no blobs, no animations, no blur
        configureSystemBars(lightIcons = false, statusColor = Color.BLACK, navColor = Color.BLACK)
        val realNight = controller.isRealNightActive(snapshot)
        val testOnly = snapshot.has(NativePolicy.TEST_LOCK) && !realNight
        val simulated = testOnly && !controller.isDeviceOwner
        val targetMode = when {
            realNight -> NIGHT_MODE_REAL
            simulated -> NIGHT_MODE_TEST_SIMULATED
            else -> NIGHT_MODE_TEST_OWNER
        }

        if (showingNightScreen == true && nightScreenMode == targetMode) {
            if (testOnly) {
                nightCountdownView?.text = formatTestCountdown(snapshot)
            }
            return
        }

        val outer = vertical().apply { setBackgroundColor(Color.BLACK) }
        fun applyNightPadding() {
            outer.setPadding(dp(24), topInset + dp(32), dp(24), bottomInset + dp(32))
        }
        applyNightPadding()
        attachInsets(outer) { applyNightPadding() }

        if (simulated) {
            val simBadge = text(
                "شبیه‌سازی — بدون Device Owner",
                12f,
                Color.rgb(255, 209, 138),
                true
            ).apply {
                gravity = Gravity.CENTER
                background = glass(
                    radiusDp = R_PILL,
                    fill = Color.argb(0x33, 245, 181, 92),
                    stroke = Color.argb(0x38, 255, 209, 138),
                    sheen = false
                )
                setPadding(dp(12), dp(8), dp(12), dp(8))
                elevation = 0f
            }
            outer.addView(simBadge, LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            })
        }

        val top = text("☾", 72f, Color.rgb(124, 155, 255), true).apply { gravity = Gravity.CENTER }
        outer.addView(top, LinearLayout.LayoutParams(-1, 0, 1.2f))

        val titleLabel = if (testOnly) "تایمر تست قفل" else "وقت استراحت است"
        outer.addView(
            text(titleLabel, 32f, Color.rgb(236, 241, 250), true).apply { gravity = Gravity.CENTER }
        )
        space(outer, 12)

        val subtitleView = text(
            if (testOnly) formatTestCountdown(snapshot) else "گوشی تا ساعت ۰۵:۰۰ محدود می‌ماند.",
            15f,
            Color.rgb(143, 157, 177)
        ).apply {
            gravity = Gravity.CENTER
        }
        outer.addView(subtitleView)
        nightCountdownView = if (testOnly) subtitleView else null

        space(outer, 20)
        nightButton(outer, "☎   تماس ضروری") { dial() }
        nightButton(outer, "✉   ارسال پیامک") { sms() }
        nightButton(outer, "◷   آلارم") { safeStart(Intent(AlarmClock.ACTION_SET_ALARM)) }
        if (realNight) {
            nightButton(outer, "⌁   رمز فرد مورد اعتماد") { askRecovery() }
        }
        // Show early exit button ONLY when TEST_LOCK is active and real night kiosk is NOT active
        if (testOnly) {
            val exitLabel = if (simulated) "✕   پایان پیش‌نمایش" else "✕   پایان تست"
            nightButton(
                outer,
                exitLabel,
                fillColor = Color.argb(0x36, 190, 56, 82),
                strokeColor = Color.argb(0x40, 240, 120, 140)
            ) { confirmEarlyExitTest() }
        }
        space(outer, 28)
        outer.addView(
            text("تماس اضطراری اندروید همیشه باید در دسترس بماند.", 12f, Color.rgb(143, 157, 177))
                .apply { gravity = Gravity.CENTER }
        )
        outer.addView(View(this), LinearLayout.LayoutParams(1, 0, 0.6f))
        dayShell = null
        showingNightScreen = true
        nightScreenMode = targetMode
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.BLACK)
            addView(outer)
        })
    }

    private fun formatTestCountdown(snapshot: GuardSnapshot): String {
        val remaining = (snapshot.testLockEndSeconds - snapshot.nowSeconds).coerceAtLeast(0L)
        val remainingText = when {
            remaining <= 0L -> "در حال آزادسازی..."
            remaining < 60L -> "$remaining ثانیه باقی‌مانده"
            else -> "${(remaining + 59L) / 60L} دقیقه باقی‌مانده"
        }
        return "آزادسازی خودکار در ${clockTime(snapshot.testLockEndSeconds)} — $remainingText"
    }

    private fun showTestTimerDialog() {
        val current = controller.snapshot(persistClock = false)
        if (controller.isRealNightActive(current)) {
            alert("در زمان قفل واقعی شب (۲۳ تا ۰۵) امکان شروع تایمر تست وجود ندارد.")
            return
        }
        if (current.has(NativePolicy.TEST_LOCK)) {
            alert("یک تایمر تست هم‌اکنون فعال است.")
            return
        }

        val dpPal = dialogPalette()
        val owner = controller.isDeviceOwner
        val container = vertical().apply {
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }

        // Status banner distinguishing real Device Owner lock from simulation preview
        val bannerText = if (owner) {
            "حالت تست واقعی (Device Owner) — برنامه‌ها معلق می‌شوند و تا پایان تایمر در صفحه شب می‌مانید."
        } else {
            "شبیه‌سازی — بدون Device Owner: فقط صفحه شب و تایمر نمایش داده می‌شوند و برنامه‌های دیگر قفل نمی‌شوند."
        }
        val banner = text(bannerText, 13f, if (owner) dpPal.green else dpPal.amber, true).apply {
            background = glass(
                radiusDp = R_INNER,
                fill = if (owner) dpPal.greenBg else dpPal.amberBg,
                stroke = dpPal.hairline,
                sheen = false
            )
            setPadding(dp(12), dp(12), dp(12), dp(12))
            elevation = 0f
        }
        container.addView(banner, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })

        val input = textInput("یا مدت دلخواه (۱ تا ۱۲۰ دقیقه)").apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("15")
            setSelection(text.length)
        }

        val presets = listOf(5L, 15L, 30L, 60L)
        val chipRow = row()
        val chips = ArrayList<TextView>(presets.size)

        fun updateChipSelection(selectedMinutes: Long?) {
            for (i in presets.indices) {
                val active = presets[i] == selectedMinutes
                chips[i].background = glass(
                    radiusDp = R_PILL,
                    fill = if (active) dpPal.blue else dpPal.glassInner,
                    stroke = if (active) dpPal.blueRim else dpPal.hairline,
                    sheen = active,
                    sheenColor = dpPal.sheen
                )
                chips[i].setTextColor(if (active) Color.WHITE else dpPal.blueText)
            }
        }

        for (i in presets.indices) {
            val minutes = presets[i]
            val chip = text("$minutes دقیقه", 12f, dpPal.blueText, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(10))
                elevation = 0f
                setOnClickListener {
                    input.setText(minutes.toString())
                    input.setSelection(input.text.length)
                    updateChipSelection(minutes)
                }
            }
            pressable(chip, SCALE_PILL)
            chipRow.addView(
                chip,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (i < presets.lastIndex) marginEnd = dp(8)
                }
            )
            chips.add(chip)
        }
        updateChipSelection(15L)

        container.addView(chipRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        container.addView(input, LinearLayout.LayoutParams(-1, -2))

        showDialog(
            dialogBuilder()
                .setTitle("تایمر تست قفل")
                .setView(container)
                .setNegativeButton("انصراف", null)
                .setPositiveButton("شروع تست") { _, _ ->
                    val raw = normalizeDigits(input.text.toString().trim())
                    val minutes = raw.toLongOrNull()
                    if (minutes == null ||
                        minutes !in NativePolicy.MIN_TEST_DURATION_MINUTES..NativePolicy.MAX_TEST_DURATION_MINUTES
                    ) {
                        alert("لطفاً عددی بین ۱ تا ۱۲۰ دقیقه وارد کن.")
                        return@setPositiveButton
                    }
                    runPolicyTask(
                        work = { controller.startTestLock(minutes) },
                        onDone = { latest ->
                            performSubtleHaptic()
                            render(latest)
                            applyLockTaskState(latest)
                            scheduleForegroundRefresh(latest)
                        }
                    )
                }
        )
    }

    // Tiered early exit policy: free in simulation, confirmation if unarmed DO, password if armed DO
    private fun confirmEarlyExitTest() {
        val current = controller.snapshot(persistClock = false)
        if (controller.isRealNightActive(current) || !current.has(NativePolicy.TEST_LOCK)) {
            render(current)
            applyLockTaskState(current)
            scheduleForegroundRefresh(current)
            return
        }

        if (!controller.isDeviceOwner) {
            executeStopTestLock()
            return
        }

        if (!controller.store.armed) {
            showDialog(
                dialogBuilder()
                    .setTitle("پایان زودهنگام تست")
                    .setMessage("تایمر تست متوقف شود و قفل آزمایشی برداشته شود؟")
                    .setNegativeButton("انصراف", null)
                    .setPositiveButton("بله، پایان تست") { _, _ ->
                        executeStopTestLock()
                    }
            )
            return
        }

        if (!GuardRuntime.isUserUnlocked(this)) {
            alert("ابتدا قفل اولیه اندروید را باز کن.")
            return
        }
        val code = textInput("رمز فرد مورد اعتماد", password = true)
        showDialog(
            dialogBuilder()
                .setTitle("پایان زودهنگام تست")
                .setMessage("چون حالت سخت‌گیرانه فعال است، خروج زودهنگام فقط با رمز فرد مورد اعتماد (بدون مصرف سهمیه آزادی ۴۸ ساعته) یا انتظار تا پایان تایمر ممکن است.")
                .setView(dialogInputWrap(code))
                .setNegativeButton("انصراف", null)
                .setPositiveButton("تأیید و پایان تست") { _, _ ->
                    val pw = code.text.toString().toCharArray()
                    code.text.clear()
                    runPolicyTask(
                        work = {
                            try {
                                val store = SecretStore(applicationContext)
                                when {
                                    !store.isConfigured() ->
                                        "رمز فرد مورد اعتماد تنظیم نشده است." to null
                                    store.isLockedOut() ->
                                        "تلاش‌های ناموفق زیاد بوده است؛ یک ساعت دیگر امتحان کن." to null
                                    store.verify(pw) ->
                                        null to controller.stopTestLock()
                                    else ->
                                        "رمز اشتباه است." to null
                                }
                            } finally {
                                pw.fill('\u0000')
                            }
                        },
                        onDone = { (errorMsg, latest) ->
                            if (errorMsg == null) performSubtleHaptic()
                            val resolved = latest ?: controller.snapshot(persistClock = false)
                            render(resolved)
                            applyLockTaskState(resolved)
                            scheduleForegroundRefresh(resolved)
                            if (errorMsg != null) alert(errorMsg)
                        }
                    )
                }
        )
    }

    private fun executeStopTestLock() {
        runPolicyTask(
            work = { controller.stopTestLock() },
            onDone = { latest ->
                render(latest)
                applyLockTaskState(latest)
                scheduleForegroundRefresh(latest)
            }
        )
    }

    private fun normalizeDigits(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                in '۰'..'۹' -> append(('0'.code + (ch.code - '۰'.code)).toChar())
                in '٠'..'٩' -> append(('0'.code + (ch.code - '٠'.code)).toChar())
                else -> append(ch)
            }
        }
    }

    // Dim glass buttons for pure-black night screen: intentionally NO pressable() animation
    private fun nightButton(
        parent: LinearLayout,
        label: String,
        fillColor: Int = Color.argb(0x18, 255, 255, 255),
        strokeColor: Int = Color.argb(0x22, 255, 255, 255),
        callback: () -> Unit
    ) {
        val b = text(label, 15f, Color.rgb(236, 241, 250), true).apply {
            gravity = Gravity.CENTER
            background = glass(
                radiusDp = R_INNER,
                fill = fillColor,
                stroke = strokeColor,
                sheen = false
            )
            setPadding(dp(16), dp(16), dp(16), dp(16))
            elevation = 0f
            setOnClickListener { callback() }
        }
        parent.addView(b, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
    }

    private fun buttonIn(parent: LinearLayout, label: String, primary: Boolean, callback: () -> Unit) {
        val b = text(label, 14f, if (primary) Color.WHITE else p.blueText, true).apply {
            gravity = Gravity.CENTER
            background = if (primary) {
                glass(radiusDp = R_PILL, fill = p.blue, stroke = p.blueRim, sheen = true)
            } else {
                glass(radiusDp = R_PILL, fill = p.blueGlow, stroke = p.blueRim, sheen = false)
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            elevation = 0f
            setOnClickListener { callback() }
        }
        pressable(b, SCALE_ROW)
        parent.addView(b, LinearLayout.LayoutParams(-1, -2))
    }

    private fun requestDeviceAdmin() {
        val admin = ComponentName(this, GuardAdminReceiver::class.java)
        safeStart(
            Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
                putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "برای قفل‌کردن صفحه و استفاده از امکانات مدیریتی، این دسترسی را فعال کن. این مجوز با Device Owner فرق دارد."
                )
            }
        )
    }

    private fun explainOwner() {
        alert("حالت Device Owner را نمی‌شود مثل یک مجوز معمولی از داخل تنظیمات فعال کرد. این حالت هنگام راه‌اندازی ویژه یا پس از بازنشانی دستگاه تنظیم می‌شود. قبل از بازنشانی، از اطلاعات گوشی بکاپ بگیر و تماس اضطراری و بازیابی را آزمایش کن.")
    }

    private fun confirmSetupExit() {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        if (dpm?.isDeviceOwnerApp(packageName) != true) {
            alert("این برنامه در حالت Device Owner نیست.")
            return
        }
        if (!GuardRuntime.isUserUnlocked(this)) {
            alert("ابتدا قفل اولیه اندروید را باز کن.")
            return
        }
        val secretStore = SecretStore(applicationContext)
        if (secretStore.isConfigured()) {
            val code = textInput("رمز فرد مورد اعتماد", password = true)
            showDialog(
                dialogBuilder()
                    .setTitle("لغو راه‌اندازی مدیریت کامل")
                    .setMessage("این اقدام بدون نیاز به فکتوری‌ریست، وضعیت Device Owner را مستقیماً لغو می‌کند. رمز فرد مورد اعتماد را وارد کن.")
                    .setView(dialogInputWrap(code))
                    .setNegativeButton("انصراف", null)
                    .setPositiveButton("لغو Device Owner") { _, _ ->
                        val pw = code.text.toString().toCharArray()
                        code.text.clear()
                        runPolicyTask(
                            work = {
                                try {
                                    val store = SecretStore(applicationContext)
                                    when {
                                        store.isLockedOut() ->
                                            false to "تلاش‌های ناموفق زیاد بوده است؛ یک ساعت دیگر امتحان کن."
                                        store.verify(pw) ->
                                            true to cancelOwnerSetup()
                                        else ->
                                            false to "رمز اشتباه است."
                                    }
                                } finally {
                                    pw.fill('\u0000')
                                }
                            },
                            onDone = { (verified, msg) ->
                                if (verified) performSubtleHaptic()
                                val latest = controller.snapshot(persistClock = false)
                                render(latest)
                                applyLockTaskState(latest)
                                scheduleForegroundRefresh(latest)
                                alert(msg)
                            }
                        )
                    }
            )
        } else if (!controller.store.armed) {
            // Fallback confirmation when Device Owner was provisioned before setting a trusted password
            val confirmInput = textInput("عبارت «خروج» را وارد کن")
            showDialog(
                dialogBuilder()
                    .setTitle("لغو راه‌اندازی مدیریت کامل")
                    .setMessage("هنوز رمز فرد مورد اعتماد تعریف نشده است. برای لغو مستقیم Device Owner بدون فکتوری‌ریست، عبارت «خروج» را بنویس.")
                    .setView(dialogInputWrap(confirmInput))
                    .setNegativeButton("انصراف", null)
                    .setPositiveButton("لغو Device Owner") { _, _ ->
                        val typed = confirmInput.text.toString().trim()
                        confirmInput.text.clear()
                        if (typed != "خروج") {
                            alert("عبارت تأیید نادرست است.")
                            return@setPositiveButton
                        }
                        runPolicyTask(
                            work = {
                                check(!SecretStore(applicationContext).isConfigured()) {
                                    "رمز فرد مورد اعتماد تنظیم شده است. درخواست خروج را دوباره باز کن."
                                }
                                cancelOwnerSetup()
                            },
                            onDone = { msg ->
                                val latest = controller.snapshot(persistClock = false)
                                render(latest)
                                applyLockTaskState(latest)
                                scheduleForegroundRefresh(latest)
                                alert(msg)
                            }
                        )
                    }
            )
        } else {
            alert("رمز فرد مورد اعتماد تنظیم نشده است.")
        }
    }

    private fun cancelOwnerSetup(): String {
        return if (controller.releaseOwnership(NativePolicy.OwnerExit.CANCEL_SETUP)) {
            "مدیریت کامل لغو شد."
        } else {
            "لغو مدیریت کامل تأیید نشد. وضعیت دستگاه را بررسی کن."
        }
    }

    private fun batterySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }.onFailure { appInfo() }
    }

    private fun appInfo() {
        safeStart(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
        )
    }

    private fun textInput(hint: String, password: Boolean = false): EditText {
        val dpPal = dialogPalette()
        return EditText(this).apply {
            this.hint = hint
            inputType = if (password) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            isSingleLine = true
            setTextColor(dpPal.ink)
            setHintTextColor(dpPal.muted)
            textSize = 14f
            typeface = regularTypeface
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
            background = glass(
                radiusDp = R_INNER,
                fill = dpPal.glassInner,
                stroke = dpPal.hairline,
                sheen = false
            )
            setPadding(dp(16), dp(12), dp(16), dp(12))
            elevation = 0f
        }
    }

    private fun dialogInputWrap(field: View): LinearLayout = vertical().apply {
        setPadding(dp(20), dp(12), dp(20), dp(4))
        addView(field, LinearLayout.LayoutParams(-1, -2))
    }

    private fun <T> runPolicyTask(work: () -> T, onDone: (T) -> Unit) {
        if (busy) return
        busy = true
        GuardRuntime.policyExecutor.execute {
            val outcome = runCatching(work)
            GuardRuntime.mainHandler.post {
                busy = false
                if (!isUiActive()) return@post
                outcome.onSuccess(onDone)
                    .onFailure { alert(it.message ?: "خطا در اجرای عملیات") }
            }
        }
    }

    private fun reviewClockAlert() {
        val s = controller.snapshot(persistClock = false)
        if (!s.has(NativePolicy.PRAYER_WINDOW) || s.has(NativePolicy.NIGHT)) {
            alert("بررسی ساعت فقط در پنجره ظهر انجام می‌شود.")
            return
        }
        val code = textInput("رمز فرد مورد اعتماد", password = true)
        showDialog(
            dialogBuilder()
                .setTitle("بررسی هشدار زمان")
                .setMessage("اول مطمئن شو تاریخ و ساعت خودکار دستگاه صحیح است. این اقدام با رمز فرد مورد اعتماد انجام می‌شود.")
                .setView(dialogInputWrap(code))
                .setNegativeButton("انصراف", null)
                .setPositiveButton("تأیید") { _, _ ->
                    val pw = code.text.toString().toCharArray()
                    code.text.clear()
                    runPolicyTask(
                        work = {
                            try {
                                val store = SecretStore(applicationContext)
                                when {
                                    store.isLockedOut() -> "تلاش‌های ناموفق زیاد بوده است؛ یک ساعت دیگر امتحان کن."
                                    store.verify(pw) -> {
                                        val live = controller.snapshot()
                                        check(live.has(NativePolicy.PRAYER_WINDOW) && !live.has(NativePolicy.NIGHT)) {
                                            "زمان مجاز بررسی ساعت پایان یافته است."
                                        }
                                        controller.store.clearClockAlert()
                                        controller.reconcile("clock-reverified", forceApply = true)
                                        null
                                    }
                                    else -> "رمز اشتباه است."
                                }
                            } finally {
                                pw.fill('\u0000')
                            }
                        },
                        onDone = { errorMsg ->
                            if (errorMsg == null) performSubtleHaptic()
                            render()
                            if (errorMsg != null) alert(errorMsg)
                        }
                    )
                }
        )
    }

    private fun askRecovery() {
        if (!GuardRuntime.isUserUnlocked(this)) {
            alert("ابتدا قفل اولیه اندروید را باز کن. تماس اضطراری همچنان در دسترس است.")
            return
        }
        val code = textInput("رمز ثابت فرد مورد اعتماد", password = true)
        showDialog(
            dialogBuilder()
                .setTitle("فعال‌سازی آزادی ۴۸ ساعته")
                .setMessage("رمز را فقط یک بار برای این دوره می‌توان استفاده کرد. حذف برنامه آزاد نمی‌شود.")
                .setView(dialogInputWrap(code))
                .setNegativeButton("انصراف", null)
                .setPositiveButton("تأیید") { _, _ ->
                    val pwd = code.text.toString().toCharArray()
                    code.text.clear()
                    val hadGraceBefore = controller.snapshot(persistClock = false).has(NativePolicy.GRACE_ACTIVE)
                    runPolicyTask(
                        work = {
                            try {
                                controller.redeemTrustedCode(pwd)
                            } finally {
                                pwd.fill('\u0000')
                            }
                        },
                        onDone = { message ->
                            val latest = controller.snapshot(persistClock = false)
                            if (!hadGraceBefore && latest.has(NativePolicy.GRACE_ACTIVE)) {
                                performSubtleHaptic()
                            }
                            render(latest)
                            applyLockTaskState(latest)
                            scheduleForegroundRefresh(latest)
                            alert(message)
                        }
                    )
                }
        )
    }

    private fun configureTrustedCode() {
        if (!controller.canEdit()) {
            alert("تغییر رمز فقط در پنجره ظهر مجاز است.")
            return
        }
        if (!GuardRuntime.isUserUnlocked(this)) {
            alert("بعد از بازکردن قفل اولیه دستگاه تلاش کن.")
            return
        }
        val existing = SecretStore(applicationContext).isConfigured()
        val current = if (existing) textInput("رمز فعلی فرد مورد اعتماد", password = true) else null
        val input = textInput("رمز جدید (حداقل ۱۲ کاراکتر)", password = true)
        val fields = dialogInputWrap(current ?: input)
        if (current != null) {
            space(fields, 8)
            fields.addView(input)
        }
        showDialog(
            dialogBuilder()
                .setTitle("تعریف رمز فرد مورد اعتماد")
                .setMessage("رمز را با یک کانال امن به فرد مورد اعتماد بسپار. رمز خام ذخیره نمی‌شود.")
                .setView(fields)
                .setNegativeButton("انصراف", null)
                .setPositiveButton("ثبت") { _, _ ->
                    val old = current?.text?.toString()?.toCharArray()
                    current?.text?.clear()
                    val data = input.text.toString().toCharArray()
                    input.text.clear()
                    runPolicyTask(
                        work = {
                            try {
                                controller.requireEditable()
                                SecretStore(applicationContext).configure(data, old)
                                "رمز به‌صورت هش مشتق‌شده ذخیره شد؛ متن اصلی رمز ذخیره نشده است."
                            } finally {
                                old?.fill('\u0000')
                                data.fill('\u0000')
                            }
                        },
                        onDone = { msg ->
                            performSubtleHaptic()
                            alert(msg)
                        }
                    )
                }
        )
    }

    private fun chooseApps() {
        if (!controller.canEdit()) {
            alert("این تنظیم فقط در ظهر قابل تغییر است.")
            return
        }
        runPolicyTask(
            work = { controller.listUserLaunchableApps() },
            onDone = { found ->
                if (found.isEmpty()) {
                    alert("برنامه شخص ثالثی پیدا نشد.")
                    return@runPolicyTask
                }
                val selectedNow = controller.store.selectedPackages
                val labels = found.map { "${it.label} (${it.packageName})" }.toTypedArray()
                val choices = BooleanArray(found.size) { found[it].packageName in selectedNow }
                showDialog(
                    dialogBuilder()
                        .setTitle("برنامه‌های محدودشده در روز")
                        .setMultiChoiceItems(labels, choices) { _, index, checked ->
                            choices[index] = checked
                        }
                        .setNegativeButton("انصراف", null)
                        .setPositiveButton("ذخیره") { _, _ ->
                            val picked = found.filterIndexed { i, _ -> choices[i] }
                                .map { it.packageName }
                                .toSet()
                            runPolicyTask(
                                work = {
                                    controller.requireEditable()
                                    controller.store.selectedPackages = picked
                                    controller.reconcile("selected-apps")
                                },
                                onDone = { latest -> render(latest) }
                            )
                        }
                )
            }
        )
    }

    private fun changeSiteFilter() {
        if (!controller.canEdit()) {
            alert("فقط در پنجره ظهر قابل تغییر است.")
            return
        }
        showDialog(
            dialogBuilder()
                .setTitle("فیلتر سایت‌ها با Private DNS")
                .setMessage("این گزینه از Cloudflare Families استفاده می‌کند، نه فهرست سفارشی سایت‌ها. ممکن است روی بعضی شبکه‌ها DNS کار نکند و اتصال اینترنت مختل شود. فیلتر کامل و غیرقابل دورزدن نیست.")
                .setNegativeButton("انصراف", null)
                .setPositiveButton(if (controller.store.adultSiteFilter) "خاموش کن" else "روشن کن") { _, _ ->
                    if (!controller.isDeviceOwner) {
                        alert("این فیلتر در نسخه اولیه به Device Owner نیاز دارد.")
                    } else {
                        runPolicyTask(
                            work = {
                                controller.requireEditable()
                                controller.store.adultSiteFilter = !controller.store.adultSiteFilter
                                controller.reconcile("dns-setting")
                            },
                            onDone = { latest ->
                                render(latest)
                                alert("درخواست تغییر DNS ثبت شد. وضعیت اعمال را بعد از اتصال شبکه بررسی کن.")
                            }
                        )
                    }
                }
        )
    }

    private fun confirmArm() {
        if (!controller.isDeviceOwner) {
            explainOwner()
            return
        }
        if (!GuardRuntime.isUserUnlocked(this) || !SecretStore(applicationContext).isConfigured()) {
            alert("ابتدا رمز فرد مورد اعتماد را تعریف کن.")
            return
        }
        val alarm = getSystemService(AlarmManager::class.java)
        if (Build.VERSION.SDK_INT >= 31 && alarm?.canScheduleExactAlarms() != true) {
            alert("برای اجرای دقیق ساعت ۲۳، مجوز زمان‌بندی دقیق لازم است.")
            return
        }
        showDialog(
            dialogBuilder()
                .setTitle("تأیید فعال‌سازی حالت سخت‌گیرانه")
                .setMessage("پس از فعال‌سازی، خروج فقط از ۳۰ دقیقه پیش تا ۳۰ دقیقه پس از اذان ظهر یزد باز است. رمز فرد مورد اعتماد برای ۴۸ ساعت استفاده آزاد است. پیش از شروع از اطلاعاتت بکاپ بگیر و شماره‌گیر و بازیابی را امتحان کن.")
                .setNegativeButton("انصراف", null)
                .setPositiveButton("فعال کن") { _, _ ->
                    runPolicyTask(
                        work = {
                            controller.store.armed = true
                            controller.reconcile("manual-arm", forceApply = true)
                        },
                        onDone = { latest ->
                            performSubtleHaptic()
                            render(latest)
                            applyLockTaskState(latest)
                            scheduleForegroundRefresh(latest)
                        }
                    )
                }
        )
    }

    private fun noonWindowToday(s: GuardSnapshot): String {
        val half = NativePolicy.PRAYER_WINDOW_HALF_SECONDS
        return "بازه امروز یزد از ${clockTime(s.noonSeconds - half)} تا ${clockTime(s.noonSeconds + half)}"
    }

    private fun confirmRemoval() {
        val snapshot = controller.snapshot()
        if (!NativePolicy.OwnerExit.END_PROTECTION.permitted(controller.store.armed, snapshot.flags)) {
            val detail = if (snapshot.clockSuspect) "ساعت گوشی باید در بخش خانه بررسی شود."
                else "در لحظه پایان بازه، امکان خروج بسته می‌شود. آزادی ۴۸ ساعته فقط محدودیت استفاده را موقتاً برمی‌دارد."
            showDialog(dialogBuilder()
                .setTitle("خروج از حالت سخت‌گیرانه بسته است")
                .setMessage("${noonWindowToday(snapshot)}\n\n$detail")
                .setPositiveButton("متوجه شدم", null))
            return
        }
        showDialog(
            dialogBuilder()
                .setTitle("پایان حالت سخت‌گیرانه")
                .setMessage("با تأیید، محافظت و مدیریت کامل دستگاه پایان می‌یابد. می‌توانی برنامه را نگه داری یا وارد صفحه حذف اندروید شوی. برای فعال‌سازی دوباره، راه‌اندازی Device Owner لازم است.")
                .setNegativeButton("انصراف", null)
                .setPositiveButton("غیرفعال کن") { _, _ -> endProtection(openUninstaller = false) }
                .setNeutralButton("غیرفعال و حذف کن") { _, _ -> endProtection(openUninstaller = true) }
        )
    }

    private fun endProtection(openUninstaller: Boolean) {
        runPolicyTask(
            work = { controller.releaseOwnership(NativePolicy.OwnerExit.END_PROTECTION) },
            onDone = { released ->
                val latest = controller.snapshot()
                render(latest)
                applyLockTaskState(latest)
                scheduleForegroundRefresh(latest)
                if (!released) {
                    alert("خروج از مدیریت تأیید نشد. وضعیت و زمان مجاز را بررسی کن.")
                } else if (openUninstaller) {
                    safeStart(Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")))
                } else {
                    alert("حالت سخت‌گیرانه غیرفعال شد.")
                }
            }
        )
    }

    private fun dial() {
        val input = textInput("شماره تماس (یا خالی برای شماره‌گیر)")
        input.inputType = InputType.TYPE_CLASS_PHONE
        showDialog(
            dialogBuilder()
                .setTitle("تماس")
                .setView(dialogInputWrap(input))
                .setNegativeButton("انصراف", null)
                .setNeutralButton("شماره‌گیر سیستم") { _, _ ->
                    safeStart(Intent(Intent.ACTION_DIAL))
                }
                .setPositiveButton("باز کردن شماره‌گیر") { _, _ ->
                    val number = input.text.toString().trim()
                    // Always use system dialer for calls and emergency numbers. Never intercept emergency calls.
                    val intent = if (number.isBlank()) {
                        Intent(Intent.ACTION_DIAL)
                    } else {
                        Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))
                    }
                    safeStart(intent)
                }
        )
    }

    private fun sms() {
        val panel = vertical().apply {
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val number = textInput("شماره گیرنده").apply {
            inputType = InputType.TYPE_CLASS_PHONE
        }
        val message = textInput("متن پیامک").apply {
            isSingleLine = false
            minLines = 3
            gravity = Gravity.TOP or Gravity.RIGHT
        }
        panel.addView(number, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        panel.addView(message, LinearLayout.LayoutParams(-1, -2))
        showDialog(
            dialogBuilder()
                .setTitle("ارسال پیامک")
                .setView(panel)
                .setNegativeButton("انصراف", null)
                .setPositiveButton("ارسال") { _, _ ->
                    val to = number.text.toString().trim()
                    val body = message.text.toString()
                    if (to.isBlank() || body.isBlank()) {
                        alert("شماره و متن را کامل کن.")
                        return@setPositiveButton
                    }
                    if (checkSelfPermission(Manifest.permission.SEND_SMS) !=
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        requestPermissions(arrayOf(Manifest.permission.SEND_SMS), REQ_SEND_SMS)
                        alert("مجوز پیامک را بده و دوباره ارسال را انتخاب کن.")
                        return@setPositiveButton
                    }
                    try {
                        val manager = if (Build.VERSION.SDK_INT >= 31) {
                            getSystemService(SmsManager::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            SmsManager.getDefault()
                        } ?: error("سرویس پیامک در دسترس نیست")
                        val parts = manager.divideMessage(body)
                        if (parts.size > 1) {
                            manager.sendMultipartTextMessage(to, null, parts, null, null)
                        } else {
                            manager.sendTextMessage(to, null, body, null, null)
                        }
                        alert("درخواست ارسال به سرویس پیامک تحویل داده شد؛ رسید تحویل تأیید نشده است.")
                    } catch (e: Exception) {
                        alert("ارسال مستقیم ناموفق: ${e.message}")
                    }
                }
        )
    }

    private fun timestamp(seconds: Long): String {
        if (seconds <= 0L) return "نامشخص"
        return TIMESTAMP_FORMATTER.format(Instant.ofEpochSecond(seconds))
    }

    private fun clockTime(seconds: Long): String {
        if (seconds <= 0L) return "نامشخص"
        return CLOCK_FORMATTER.format(Instant.ofEpochSecond(seconds))
    }

    private fun safeStart(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: Exception) {
            alert("بازکردن این قابلیت در حالت فعلی مجاز یا ممکن نیست: ${e.message}")
        }
    }

    private fun dialogBuilder(): AlertDialog.Builder =
        AlertDialog.Builder(this, dialogPalette().dialogThemeRes)

    private fun showDialog(builder: AlertDialog.Builder) {
        if (!isUiActive()) return
        activeDialog?.dismiss()
        val dialog = builder.create()
        activeDialog = dialog
        dialog.show()
        styleDialog(dialog)
    }

    // Applies Liquid Glass inset background, conditional API 31+ window blur with opaque fallback, and button styling
    // Dialogs intentionally preserve system default entrance/exit animations
    private fun styleDialog(dialog: AlertDialog) {
        val dpPal = dialogPalette()
        val isNight = showingNightScreen == true
        val win = dialog.window
        if (win != null) {
            win.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
            val supportsBlur = !isNight &&
                Build.VERSION.SDK_INT >= 31 &&
                windowManager.isCrossWindowBlurEnabled &&
                !isLowRamDevice
            val bgFill = if (supportsBlur) dpPal.dialogBlur else dpPal.dialogSolid
            val glassBg = glass(
                radiusDp = R_DIALOG,
                fill = bgFill,
                stroke = dpPal.hairline,
                sheen = !isNight,
                sheenColor = dpPal.sheen
            )
            win.setBackgroundDrawable(InsetDrawable(glassBg, dp(16)))
            if (supportsBlur && Build.VERSION.SDK_INT >= 31) {
                runCatching { win.setBackgroundBlurRadius(dp(28)) }
            }
        }

        val titleId = resources.getIdentifier("alertTitle", "id", "android")
        if (titleId != 0) {
            dialog.findViewById<TextView>(titleId)?.apply {
                setTextColor(dpPal.ink)
                typeface = boldTypeface
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
        }
        dialog.findViewById<TextView>(android.R.id.message)?.apply {
            setTextColor(dpPal.muted)
            typeface = regularTypeface
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            setTextColor(dpPal.blueText)
            typeface = boldTypeface
            isAllCaps = false
            if (!isNight) pressable(this, SCALE_PILL)
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
            setTextColor(dpPal.muted)
            typeface = regularTypeface
            isAllCaps = false
            if (!isNight) pressable(this, SCALE_PILL)
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.apply {
            setTextColor(dpPal.blueText)
            typeface = boldTypeface
            isAllCaps = false
            if (!isNight) pressable(this, SCALE_PILL)
        }
    }

    private fun alert(message: String) {
        showDialog(dialogBuilder().setMessage(message).setPositiveButton("باشه", null))
    }

    companion object {
        private const val REQ_SEND_SMS = 21
        private const val REQ_POST_NOTIFICATIONS = 22
        private const val NOTIFICATION_CHANNEL_ID = "night_sleep_guard_channel"

        private const val STATE_PAGE = "ui_page"
        private const val STATE_SUB_STATE = "ui_sub_state"
        private const val STATE_ONBOARDING_STEP = "ui_onboarding_step"
        private const val STATE_PAGE_GUARD_KEY = "ui_page_guard_key"

        private const val NIGHT_MODE_NONE = 0
        private const val NIGHT_MODE_REAL = 1
        private const val NIGHT_MODE_TEST_OWNER = 2
        private const val NIGHT_MODE_TEST_SIMULATED = 3

        private const val SCALE_PILL = 0.94f
        private const val SCALE_ROW = 0.97f
        @Suppress("unused")
        private const val SCALE_CARD = 0.985f

        private const val HERO_BREATH_HALF_CYCLE_MS = 2200L
        private const val HERO_BREATH_REPEAT_COUNT = 5 // 6 half-cycles = max 3 full cycles

        // Reference New Moon: 2024-01-11 11:57 UTC; synodic month = 29.53058867 days
        private const val REF_NEW_MOON_SECONDS = 1_704_974_220L
        private const val SYNODIC_MONTH_SECONDS = 2_551_442.861088

        private const val R_CARD = 20
        private const val R_INNER = 18
        private const val R_PILL = 24
        private const val R_BAR = 32
        private const val R_NAV_PILL = 24
        private const val R_DIALOG = 32
        private const val SHEEN_HEIGHT_DP = 40
        private const val NAV_BAR_HEIGHT_DP = 64
        private const val NAV_BAR_BOTTOM_MARGIN_DP = 12

        private val TIMESTAMP_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm", Locale.forLanguageTag("fa-IR"))
                .withZone(PrayerClock.zone)

        private val CLOCK_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm", Locale.forLanguageTag("fa-IR"))
                .withZone(PrayerClock.zone)
    }
}

/** Analytic underdamped spring interpolator with zero external dependencies. */
private class SpringInterpolator(
    private val damping: Float = 0.62f,
    private val omega: Float = 14f
) : TimeInterpolator {
    private val wd = omega * sqrt((1f - damping * damping).coerceAtLeast(0.001f))
    private val ratio = damping / sqrt((1f - damping * damping).coerceAtLeast(0.001f))

    override fun getInterpolation(t: Float): Float {
        if (t <= 0f) return 0f
        if (t >= 1f) return 1f
        val decay = exp((-damping * omega * t).toDouble()).toFloat()
        val angle = (wd * t).toDouble()
        return 1f - decay * (cos(angle).toFloat() + ratio * sin(angle).toFloat())
    }
}

/** One-shot astronomical moon phase disc drawn on Canvas without any ongoing animation. */
private class MoonPhaseView(
    context: Context,
    private val phase: Float,
    private val litColor: Int,
    private val unlitColor: Int,
    private val rimColor: Int
) : View(context) {
    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1f
        color = rimColor
    }
    private val clipPath = Path()
    private val ovalRect = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultPx = (40f * resources.displayMetrics.density).roundToInt()
        setMeasuredDimension(
            resolveSize(defaultPx, widthMeasureSpec),
            resolveSize(defaultPx, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val radius = (minOf(w, h) * 0.5f) - rimPaint.strokeWidth
        if (radius <= 0f) return
        val cx = w * 0.5f
        val cy = h * 0.5f

        clipPath.reset()
        clipPath.addCircle(cx, cy, radius, Path.Direction.CW)

        val save = canvas.save()
        canvas.clipPath(clipPath)

        // Base unlit disc
        discPaint.color = unlitColor
        canvas.drawCircle(cx, cy, radius, discPaint)

        val waxing = phase < 0.5f
        val rx = abs(cos(2.0 * PI * phase.toDouble())).toFloat() * radius
        ovalRect.set(cx - radius, cy - radius, cx + radius, cy + radius)

        // Illuminated hemisphere
        discPaint.color = litColor
        canvas.drawArc(ovalRect, if (waxing) -90f else 90f, 180f, true, discPaint)

        // Terminator ellipse: lit for gibbous phases, unlit for crescent phases
        val gibbous = phase in 0.25f..0.75f
        discPaint.color = if (gibbous) litColor else unlitColor
        ovalRect.set(cx - rx, cy - radius, cx + rx, cy + radius)
        canvas.drawOval(ovalRect, discPaint)

        canvas.restoreToCount(save)
        canvas.drawCircle(cx, cy, radius, rimPaint)
    }
}

/** One-shot circular readiness gauge for permissions overview. */
private class ReadinessRingView(
    context: Context,
    private val ratio: Float,
    private val label: String,
    trackColor: Int,
    fillColor: Int,
    textColor: Int,
    labelTypeface: Typeface
) : View(context) {
    private val strokePx = resources.displayMetrics.density * 5f
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        color = trackColor
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
        color = fillColor
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textColor
        textAlign = Paint.Align.CENTER
        textSize = resources.displayMetrics.scaledDensity * 12f
        typeface = labelTypeface
    }
    private val arcRect = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultPx = (56f * resources.displayMetrics.density).roundToInt()
        setMeasuredDimension(
            resolveSize(defaultPx, widthMeasureSpec),
            resolveSize(defaultPx, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = strokePx * 0.65f
        val size = minOf(w, h) - (pad * 2f)
        if (size <= 0f) return
        val left = (w - size) * 0.5f
        val top = (h - size) * 0.5f
        arcRect.set(left, top, left + size, top + size)

        canvas.drawArc(arcRect, 0f, 360f, false, trackPaint)
        val sweep = (ratio.coerceIn(0f, 1f) * 360f)
        if (sweep > 0f) {
            canvas.drawArc(arcRect, -90f, sweep, false, progressPaint)
        }
        val baseline = (h * 0.5f) - ((textPaint.descent() + textPaint.ascent()) * 0.5f)
        canvas.drawText(label, w * 0.5f, baseline, textPaint)
    }
}

/** Theme color tokens for Darker Liquid Glass (default) and classic Light palettes. */
internal data class Palette(
    val isDark: Boolean,
    val bg: Int,
    val bgTop: Int,
    val bgBottom: Int,
    val blobBlue: Int,
    val blobIndigo: Int,
    val ink: Int,
    val muted: Int,
    val blue: Int,
    val blueText: Int,
    val blueGlow: Int,
    val blueRim: Int,
    val pale: Int,
    val line: Int,
    val green: Int,
    val greenBg: Int,
    val amber: Int,
    val amberBg: Int,
    val warnFill: Int,
    val warnTitle: Int,
    val lockWarnFill: Int,
    val glassFill: Int,
    val glassInner: Int,
    val glassBar: Int,
    val hairline: Int,
    val sheen: Int,
    val dialogSolid: Int,
    val dialogBlur: Int,
    val disabled: Int,
    val heroA: Int,
    val heroB: Int,
    val heroStateFill: Int,
    val heroSub: Int,
    val dialogThemeRes: Int,
    val danger: Int = Color.rgb(235, 98, 114)
) {
    companion object {
        val DarkPalette = Palette(
            isDark = true,
            bg = Color.rgb(3, 5, 11),
            bgTop = Color.rgb(6, 10, 20),
            bgBottom = Color.rgb(1, 2, 5),
            blobBlue = Color.argb(0x26, 52, 92, 235),
            blobIndigo = Color.argb(0x1E, 76, 60, 204),
            ink = Color.rgb(232, 238, 248),
            muted = Color.rgb(142, 156, 178),
            blue = Color.rgb(61, 101, 237),
            blueText = Color.rgb(138, 168, 255),
            blueGlow = Color.argb(0x2E, 61, 101, 237),
            blueRim = Color.argb(0x47, 134, 164, 255),
            pale = Color.argb(0x20, 61, 101, 237),
            line = Color.argb(0x12, 210, 224, 255),
            green = Color.rgb(52, 201, 152),
            greenBg = Color.argb(0x2B, 52, 201, 152),
            amber = Color.rgb(245, 181, 92),
            amberBg = Color.argb(0x2E, 245, 181, 92),
            warnFill = Color.argb(0x1E, 245, 130, 80),
            warnTitle = Color.rgb(255, 171, 122),
            lockWarnFill = Color.argb(0x1C, 245, 181, 92),
            glassFill = Color.argb(0x14, 195, 214, 255),
            glassInner = Color.argb(0x0E, 200, 218, 255),
            glassBar = Color.argb(0xE8, 11, 15, 26),
            hairline = Color.argb(0x20, 205, 220, 255),
            sheen = Color.argb(0x13, 215, 228, 255),
            dialogSolid = Color.rgb(12, 16, 28),
            dialogBlur = Color.argb(0xD8, 12, 16, 28),
            disabled = Color.argb(0x0E, 200, 218, 255),
            heroA = Color.argb(0x1A, 185, 208, 255),
            heroB = Color.argb(0x10, 90, 125, 240),
            heroStateFill = Color.argb(0x22, 61, 101, 237),
            heroSub = Color.rgb(168, 184, 210),
            dialogThemeRes = android.R.style.Theme_Material_Dialog_Alert
        )

        // Preserves the exact prior light palette tokens with crisp frosted surfaces
        val LightPalette = Palette(
            isDark = false,
            bg = Color.rgb(246, 248, 253),
            bgTop = Color.rgb(246, 248, 253),
            bgBottom = Color.rgb(238, 242, 252),
            blobBlue = Color.argb(0x16, 61, 101, 237),
            blobIndigo = Color.argb(0x12, 99, 102, 241),
            ink = Color.rgb(25, 36, 56),
            muted = Color.rgb(86, 98, 119),
            blue = Color.rgb(61, 101, 237),
            blueText = Color.rgb(61, 101, 237),
            blueGlow = Color.rgb(234, 240, 255),
            blueRim = Color.argb(0x3D, 61, 101, 237),
            pale = Color.rgb(234, 240, 255),
            line = Color.rgb(234, 238, 245),
            green = Color.rgb(22, 158, 119),
            greenBg = Color.rgb(230, 249, 241),
            amber = Color.rgb(167, 106, 40),
            amberBg = Color.rgb(255, 244, 227),
            warnFill = Color.rgb(255, 241, 233),
            warnTitle = Color.rgb(164, 76, 30),
            lockWarnFill = Color.rgb(255, 247, 234),
            glassFill = Color.argb(0xE0, 255, 255, 255),
            glassInner = Color.argb(0xB8, 241, 245, 252),
            glassBar = Color.argb(0xEB, 255, 255, 255),
            hairline = Color.argb(0x1E, 25, 36, 56),
            sheen = Color.argb(0x55, 255, 255, 255),
            dialogSolid = Color.WHITE,
            dialogBlur = Color.argb(0xDC, 255, 255, 255),
            disabled = Color.rgb(246, 248, 253),
            heroA = Color.argb(0xEB, 255, 255, 255),
            heroB = Color.argb(0xD4, 234, 240, 255),
            heroStateFill = Color.rgb(234, 240, 255),
            heroSub = Color.rgb(86, 98, 119),
            dialogThemeRes = android.R.style.Theme_Material_Light_Dialog_Alert
        )

        var current: Palette = DarkPalette
    }
}

/**
 * Responsive window backdrop rendering dithered vertical gradient plus two ambient radial glows.
 * After 19:00 Tehran time, blob 2 shifts gently toward warm dusk amber while brand blue softens
 * without ever disappearing.
 */
private class AppBackdropDrawable(
    val palette: Palette,
    private var tehranHour: Int
) : Drawable() {
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val topLeftPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val bottomRightPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)

    fun updateHour(hour: Int) {
        if (tehranHour == hour) return
        tehranHour = hour
        rebuildShaders(bounds)
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rebuildShaders(bounds)
    }

    private fun rebuildShaders(bounds: Rect) {
        val w = bounds.width().toFloat().coerceAtLeast(1f)
        val h = bounds.height().toFloat().coerceAtLeast(1f)
        val maxDim = maxOf(w, h)

        val (blueColor, secondColor) = ambientBlobColors()

        basePaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            palette.bgTop,
            palette.bgBottom,
            Shader.TileMode.CLAMP
        )
        topLeftPaint.shader = RadialGradient(
            w * 0.16f,
            h * 0.12f,
            maxDim * 0.58f,
            blueColor,
            blueColor and 0x00FFFFFF,
            Shader.TileMode.CLAMP
        )
        bottomRightPaint.shader = RadialGradient(
            w * 0.86f,
            h * 0.82f,
            maxDim * 0.62f,
            secondColor,
            secondColor and 0x00FFFFFF,
            Shader.TileMode.CLAMP
        )
    }

    private fun ambientBlobColors(): Pair<Int, Int> {
        val warmFactor = when {
            tehranHour >= 21 || tehranHour < 5 -> 0.78f
            tehranHour >= 19 -> 0.65f
            tehranHour >= 17 -> 0.22f
            else -> 0f
        }
        if (warmFactor <= 0f) {
            return palette.blobBlue to palette.blobIndigo
        }
        // Soften brand blue after dusk without ever removing it
        val blueAlphaScale = 1f - (0.32f * warmFactor)
        val softenedBlue = Color.argb(
            (Color.alpha(palette.blobBlue) * blueAlphaScale).roundToInt().coerceAtLeast(1),
            Color.red(palette.blobBlue),
            Color.green(palette.blobBlue),
            Color.blue(palette.blobBlue)
        )
        val warmAmberTarget = if (palette.isDark) {
            Color.argb(Color.alpha(palette.blobIndigo), 236, 152, 74)
        } else {
            Color.argb(Color.alpha(palette.blobIndigo), 228, 144, 66)
        }
        val blendedSecond = blendArgb(palette.blobIndigo, warmAmberTarget, warmFactor)
        return softenedBlue to blendedSecond
    }

    private fun blendArgb(from: Int, to: Int, fraction: Float): Int {
        val inv = 1f - fraction
        return Color.argb(
            (Color.alpha(from) * inv + Color.alpha(to) * fraction).roundToInt(),
            (Color.red(from) * inv + Color.red(to) * fraction).roundToInt(),
            (Color.green(from) * inv + Color.green(to) * fraction).roundToInt(),
            (Color.blue(from) * inv + Color.blue(to) * fraction).roundToInt()
        )
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        canvas.drawRect(b, basePaint)
        canvas.drawRect(b, topLeftPaint)
        canvas.drawRect(b, bottomRightPaint)
    }

    override fun setAlpha(alpha: Int) {
        basePaint.alpha = alpha
        topLeftPaint.alpha = alpha
        bottomRightPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        basePaint.colorFilter = colorFilter
        topLeftPaint.colorFilter = colorFilter
        bottomRightPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}