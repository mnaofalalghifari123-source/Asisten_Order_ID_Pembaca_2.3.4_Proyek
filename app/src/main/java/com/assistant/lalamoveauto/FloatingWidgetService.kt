package com.assistant.lalamoveauto

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import com.assistant.lalamoveauto.databinding.LayoutFloatingWidgetBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.roundToInt

class FloatingWidgetService : Service() {
    companion object {
        internal const val START_AUTO = "com.assistant.lalamoveauto.START_AUTO"
        private const val CLOSE = "com.assistant.lalamoveauto.CLOSE"
        private const val CHANNEL = "driver_widget"
        private const val NOTICE = 101
        private var overlayView: WeakReference<View>? = null

        internal fun covers(area: Box): Boolean {
            val overlay = overlayView?.get() ?: return false
            if (!overlay.isAttachedToWindow || !overlay.isShown) return false
            val xy = IntArray(2)
            overlay.getLocationOnScreen(xy)
            return area.intersects(Box(xy[0], xy[1], xy[0] + overlay.width, xy[1] + overlay.height))
        }
    }

    private lateinit var windowContext: Context
    private lateinit var wm: WindowManager
    private lateinit var prefs: PrefsManager
    private lateinit var params: WindowManager.LayoutParams
    private var ui: LayoutFloatingWidgetBinding? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private var watchingOverlay = false
    private var request = 0L
    private val hideResult = Runnable {
        ui?.readResult?.visibility = View.GONE
        ui?.readScreen?.isEnabled = !LalamoveAccessibilityService.automation.value.running
    }
    private var atRight = false
    private var dragging = false
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        request++
        hideResult.run()
        render()
    }
    private val overlayWatch = AppOpsManager.OnOpChangedListener { _, pkg ->
        if (pkg == packageName) main.post { if (!Settings.canDrawOverlays(this)) stopSelf() }
    }

    override fun onCreate() {
        super.onCreate()
        val baseDisplay = getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        windowContext = if (Build.VERSION.SDK_INT >= 30 && baseDisplay != null) {
            createDisplayContext(baseDisplay).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else this
        wm = requireNotNull(windowContext.getSystemService(WindowManager::class.java))
        prefs = PrefsManager(this)
        prefs.store.registerOnSharedPreferenceChangeListener(listener)
        scope.launch { LalamoveAccessibilityService.automation.collect { render() } }
        scope.launch { LalamoveAccessibilityService.connected.collect { render() } }
        val ops = getSystemService(AppOpsManager::class.java)
        if (ops != null) {
            try {
                ops.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, overlayWatch)
                watchingOverlay = true
            } catch (_: SecurityException) {
                // onStartCommand and each scan also check the current overlay permission.
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CLOSE) {
            LalamoveAccessibilityService.stopAutomation()
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val note = notification()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTICE, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else startForeground(NOTICE, note)
            if (!Settings.canDrawOverlays(this)) { stopSelf(); return START_NOT_STICKY }
            if (ui == null) attachWidget()
            if (intent?.action == START_AUTO && !LalamoveAccessibilityService.startAutomation()) {
                showResult(getString(R.string.reader_offline))
            }
        } catch (_: SecurityException) { stopSelf() }
        catch (_: IllegalStateException) { stopSelf() }
        catch (_: WindowManager.BadTokenException) { stopSelf() }
        catch (_: WindowManager.InvalidDisplayException) { stopSelf() }
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val manager = requireNotNull(getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW))
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
        val close = PendingIntent.getService(this, 1,
            Intent(this, FloatingWidgetService::class.java).setAction(CLOSE), flags)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_monitor).setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.mode_hint)).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(R.string.close), close).build())
            .setOnlyAlertOnce(true).setOngoing(true).build()
    }

    private fun attachWidget() {
        val themed = ContextThemeWrapper(windowContext, R.style.Theme_Asisten)
        val view = LayoutFloatingWidgetBinding.inflate(LayoutInflater.from(themed))
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            // Window offsets and MotionEvent.rawX use the physical screen origin.
            gravity = Gravity.TOP or Gravity.getAbsoluteGravity(Gravity.START, View.LAYOUT_DIRECTION_LTR)
            x = 0
            y = resources.displayMetrics.heightPixels / 4
        }
        view.toggle.setOnClickListener {
            val open = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            try {
                startActivity(open)
            } catch (_: SecurityException) {
                showResult(getString(R.string.retry))
            } catch (_: android.content.ActivityNotFoundException) {
                stopSelf()
            }
        }
        view.autoToggle.setOnClickListener {
            if (LalamoveAccessibilityService.automation.value.running) {
                LalamoveAccessibilityService.stopAutomation()
            } else if (!LalamoveAccessibilityService.startAutomation()) {
                showResult(getString(R.string.reader_offline))
            }
        }
        view.readScreen.setOnClickListener {
            val token = ++request
            view.readScreen.isEnabled = false
            showResult(getString(R.string.reading))
            val available = LalamoveAccessibilityService.readFromWidget(prefs.options()) { message ->
                if (ui === view && request == token) {
                    view.readScreen.isEnabled = true
                    showResult(message)
                }
            }
            if (!available) {
                view.readScreen.isEnabled = true
                showResult(getString(R.string.reader_offline))
            }
        }
        attachDrag(view.handle)
        view.root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (!dragging) snap()
        }
        wm.addView(view.root, params)
        ui = view
        overlayView = WeakReference(view.root)
        WidgetStatus.update(true)
        render()
    }

    @Suppress("DEPRECATION")
    private fun available(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = wm.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            return (metrics.bounds.width() - insets.left - insets.right) to
                (metrics.bounds.height() - insets.top - insets.bottom)
        }
        val area = Rect()
        wm.defaultDisplay.getRectSize(area)
        return area.width() to area.height()
    }

    private fun place(x: Int, y: Int) {
        val v = ui?.root ?: return
        if (!v.isAttachedToWindow) return
        val (w, h) = available()
        val newX = x.coerceIn(0, (w - v.width).coerceAtLeast(0))
        val newY = y.coerceIn(0, (h - v.height).coerceAtLeast(0))
        if (params.x == newX && params.y == newY) return
        params.x = newX
        params.y = newY
        try {
            wm.updateViewLayout(v, params)
        } catch (_: IllegalArgumentException) { stopSelf() }
        catch (_: WindowManager.BadTokenException) { stopSelf() }
        catch (_: WindowManager.InvalidDisplayException) { stopSelf() }
        catch (_: SecurityException) { stopSelf() }
    }

    private fun snap() { place(if (atRight) Int.MAX_VALUE else 0, params.y) }

    private fun attachDrag(handle: View) {
        var startX = 0f
        var startY = 0f
        var baseX = 0
        var baseY = 0
        val slop = ViewConfiguration.get(windowContext).scaledTouchSlop
        handle.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    baseX = params.x
                    baseY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    if (abs(dx) > slop || abs(dy) > slop) dragging = true
                    if (dragging) place(baseX + dx.roundToInt(), baseY + dy.roundToInt())
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        atRight = params.x + (ui?.root?.width ?: 0) / 2 > available().first / 2
                        dragging = false
                        snap()
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                    true
                }
                else -> false
            }
        }
    }

    private fun showResult(message: String) {
        val view = ui ?: return
        view.readResult.text = message
        view.readResult.visibility = View.VISIBLE
        main.removeCallbacks(hideResult)
        main.postDelayed(hideResult, 8000)
    }

    private fun render() {
        val view = ui ?: return
        val state = LalamoveAccessibilityService.automation.value
        view.autoToggle.setText(if (state.running) R.string.stop_short else R.string.start_short)
        view.autoStatus.text = if (LalamoveAccessibilityService.connected.value) state.message
            else getString(R.string.reader_offline)
        view.handle.text = prefs.options().label
        if (state.running) {
            request++
            main.removeCallbacks(hideResult)
            view.readResult.visibility = View.GONE
        }
        view.readScreen.isEnabled = !state.running
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ui?.root?.post { snap() }
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        LalamoveAccessibilityService.stopAutomation()
        scope.cancel()
        overlayView = null
        if (watchingOverlay) {
            try { getSystemService(AppOpsManager::class.java)?.stopWatchingMode(overlayWatch) }
            catch (_: SecurityException) { /* The vendor already removed this watcher. */ }
        }
        prefs.store.unregisterOnSharedPreferenceChangeListener(listener)
        main.removeCallbacksAndMessages(null)
        val view = ui?.root
        ui = null
        if (view?.isAttachedToWindow == true) {
            try { wm.removeViewImmediate(view) } catch (_: IllegalArgumentException) { }
        }
        WidgetStatus.update(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
