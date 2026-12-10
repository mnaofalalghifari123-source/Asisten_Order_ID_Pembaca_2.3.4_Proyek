package com.assistant.lalamoveauto

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityManager
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import com.assistant.lalamoveauto.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var ui: ActivityMainBinding
    private lateinit var prefs: PrefsManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val accessibility by lazy { requireNotNull(getSystemService(AccessibilityManager::class.java)) }
    private val accessListener = AccessibilityManager.AccessibilityStateChangeListener { updateAccessibility() }
    private val settingsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = updateAccessibility()
    }
    private var observing = false
    private var rendering = false
    private val distanceIds = listOf(R.id.distance1, R.id.distance2, R.id.distance3, R.id.distance4, R.id.distance5)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ui = ActivityMainBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { view, insets ->
            val pad = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(pad.left, pad.top, pad.right, pad.bottom)
            insets
        }
        prefs = PrefsManager(this)
        ShizukuBridge.init(this)

        ui.shizukuGrant.setOnClickListener {
            ShizukuBridge.refreshStatusOnly()
            when (ShizukuBridge.state.value) {
                ShizukuState.NOT_INSTALLED -> {
                    openSettings(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/")))
                }
                ShizukuState.STOPPED -> openShizukuApp()
                ShizukuState.NO_PERMISSION, ShizukuState.BINDING -> ShizukuBridge.requestPermissionOrBind()
                ShizukuState.SHELL_CONNECTED, ShizukuState.CONNECTED -> {
                    toast(R.string.shizuku_ready_toast)
                    updateShizuku()
                }
            }
        }
        ui.shizukuOpenApp.setOnClickListener { openShizukuApp() }
        scope.launch { ShizukuBridge.state.collect { updateShizuku() } }

        ui.accessSettings.setOnClickListener { openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        ui.checkService.setOnClickListener {
            ShizukuBridge.refreshAndBind()
            if (ShizukuBridge.state.value == ShizukuState.BINDING) {
                ShizukuBridge.activateShellFallbackNow()
            }
            updateAccessibility()
            updateShizuku()
        }
        scope.launch { LalamoveAccessibilityService.connected.collect { updateAccessibility() } }

        ui.destinations.setText(prefs.destinations)
        ui.minFare.setText(prefs.minimumFare.takeIf { it > 0 }?.toString().orEmpty())
        ui.fleet.setText(prefs.fleet)
        ui.minFare.doAfterTextChanged { value ->
            prefs.minimumFare = value?.toString()?.toLongOrNull() ?: 0L
            render()
        }
        ui.fleet.doAfterTextChanged { value -> prefs.fleet = value?.toString().orEmpty(); render() }
        ui.orderFare.doAfterTextChanged { render() }
        ui.orderFleet.doAfterTextChanged { render() }
        ui.autoToggle.setOnClickListener {
            when {
                LalamoveAccessibilityService.automation.value.running -> LalamoveAccessibilityService.stopAutomation()
                !LalamoveAccessibilityService.connected.value -> ui.accessSettings.performClick()
                !WidgetStatus.flow.value -> launchWidget(startAuto = true)
                else -> LalamoveAccessibilityService.startAutomation()
            }
        }
        scope.launch { LalamoveAccessibilityService.automation.collect { render() } }
        ui.overlaySettings.setOnClickListener {
            openSettings(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        ui.widget.setOnClickListener {
            if (WidgetStatus.flow.value) {
                LalamoveAccessibilityService.stopAutomation()
                stopService(Intent(this, FloatingWidgetService::class.java))
            } else launchWidget()
        }
        ui.driver.setOnClickListener { openDriver() }

        ui.time.setOnCheckedChangeListener { _, _ -> render() }
        ui.orderType.setOnCheckedChangeListener { _, _ -> render() }
        ui.orderPayment.setOnCheckedChangeListener { _, _ -> render() }
        ui.km.doAfterTextChanged { render() }
        ui.deliveryKmInput.doAfterTextChanged { render() }
        ui.dropoff.doAfterTextChanged { render() }
        ui.clear.setOnClickListener {
            ui.time.clearCheck()
            ui.orderType.clearCheck()
            ui.orderPayment.clearCheck()
            ui.km.text?.clear()
            ui.deliveryKmInput.text?.clear()
            ui.dropoff.text?.clear()
            ui.orderFare.text?.clear()
            ui.orderFleet.text?.clear()
        }

        ui.types.setOnCheckedChangeListener { _, id ->
            if (rendering) return@setOnCheckedChangeListener
            prefs.mode = when (id) {
                R.id.prior -> OrderMode.PRIORITAS_ONLY
                R.id.regular -> OrderMode.REGULAR_ONLY
                R.id.pooling -> OrderMode.POOLING_ONLY
                else -> OrderMode.ALL_TYPES
            }
            render()
        }

        ui.paymentFilterGroup.setOnCheckedChangeListener { _, id ->
            if (rendering) return@setOnCheckedChangeListener
            prefs.paymentFilter = when (id) {
                R.id.payCash -> PaymentFilter.CASH_ONLY
                R.id.payNonCash -> PaymentFilter.NON_CASH_ONLY
                else -> PaymentFilter.ALL
            }
            render()
        }

        ui.distanceOn.setOnCheckedChangeListener { _, on ->
            if (!rendering) { prefs.distanceOn = on; render() }
        }
        ui.distances.setOnCheckedChangeListener { _, id ->
            val value = distanceIds.indexOf(id) + 1
            if (!rendering && value > 0) { prefs.distance = value; render() }
        }

        ui.deliveryDistanceOn.setOnCheckedChangeListener { _, on ->
            if (!rendering) { prefs.deliveryDistanceOn = on; render() }
        }
        ui.deliverySeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!rendering && fromUser) {
                    prefs.deliveryDistance = (progress + 1).coerceIn(1, 40)
                    render()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        ui.deliveryMinus.setOnClickListener {
            prefs.deliveryDistance = (prefs.deliveryDistance - 1).coerceIn(1, 40)
            render()
        }
        ui.deliveryPlus.setOnClickListener {
            prefs.deliveryDistance = (prefs.deliveryDistance + 1).coerceIn(1, 40)
            render()
        }

        ui.directional.setOnCheckedChangeListener { _, on ->
            if (!rendering) { prefs.directional = on; render() }
        }
        ui.directionLimits.setOnCheckedChangeListener { _, id ->
            if (!rendering) { prefs.directionDistance = if (id == R.id.dirFour) 4 else 3; render() }
        }
        ui.destinations.doAfterTextChanged { value -> prefs.destinations = value?.toString().orEmpty(); render() }
        scope.launch { WidgetStatus.flow.collect { render() } }
    }

    private fun openShizukuApp() {
        val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (launch == null) {
            toast(R.string.shizuku_not_installed)
            return
        }
        try { startActivity(launch) }
        catch (_: ActivityNotFoundException) { toast(R.string.no_settings) }
        catch (_: SecurityException) { toast(R.string.no_settings) }
    }

    private fun openDriver() {
        val target = getString(R.string.driver_package)
        val launch = packageManager.getLaunchIntentForPackage(target)
        if (launch == null) {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setMessage(R.string.driver_missing)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.open_store) { _, _ ->
                    openSettings(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=" + target)))
                }.show()
            return
        }
        try { startActivity(launch) }
        catch (_: ActivityNotFoundException) { toast(R.string.driver_missing) }
        catch (_: SecurityException) { toast(R.string.driver_missing) }
    }

    private fun launchWidget(startAuto: Boolean = false) {
        if (!Settings.canDrawOverlays(this)) { ui.overlaySettings.performClick(); return }
        val intent = Intent(this, FloatingWidgetService::class.java)
        if (startAuto) intent.action = FloatingWidgetService.START_AUTO
        try {
            ContextCompat.startForegroundService(this, intent)
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !prefs.store.getBoolean("notification_asked", false)
            ) {
                prefs.store.edit().putBoolean("notification_asked", true).apply()
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 11)
            }
        } catch (_: IllegalStateException) { toast(R.string.retry) }
        catch (_: SecurityException) { toast(R.string.retry) }
    }

    private fun openSettings(intent: Intent) {
        try { startActivity(intent) }
        catch (_: ActivityNotFoundException) { toast(R.string.no_settings) }
        catch (_: SecurityException) { toast(R.string.no_settings) }
    }

    private fun mark(view: TextView, active: Boolean, on: Int, off: Int) {
        view.setText(if (active) on else off)
        view.setTextColor(Color.parseColor(if (active) "#A8E7BA" else "#FFAAA5"))
    }

    private fun enableRadios(group: RadioGroup, enabled: Boolean) {
        for (i in 0 until group.childCount) group.getChildAt(i).isEnabled = enabled
    }

    private fun render() {
        rendering = true
        val automation = LalamoveAccessibilityService.automation.value
        ui.autoToggle.setText(if (automation.running) R.string.auto_stop else R.string.auto_start)
        ui.autoStatus.text = automation.message
        val visible = WidgetStatus.flow.value
        val overlay = Settings.canDrawOverlays(this)
        mark(ui.overlayState, overlay, R.string.overlay_live, R.string.overlay_off)
        ui.widget.setText(if (visible) R.string.widget_hide else R.string.widget_show)

        val immediate = when (ui.time.checkedRadioButtonId) {
            R.id.now -> true
            R.id.later -> false
            else -> null
        }
        val kind = when (ui.orderType.checkedRadioButtonId) {
            R.id.badgePriority -> OrderMode.PRIORITAS_ONLY
            R.id.badgeRegular -> OrderMode.REGULAR_ONLY
            R.id.badgePooling -> OrderMode.POOLING_ONLY
            else -> null
        }
        val manualPay = when (ui.orderPayment.checkedRadioButtonId) {
            R.id.manualCash -> PaymentMethod.CASH
            R.id.manualNonCash -> PaymentMethod.NON_CASH
            else -> null
        }
        val result = ManualCheck.evaluate(
            options = prefs.options(),
            immediate = immediate,
            kind = kind,
            distance = ui.km.text?.toString().orEmpty(),
            destination = ui.dropoff.text?.toString().orEmpty(),
            fare = ui.orderFare.text?.toString().orEmpty(),
            fleet = ui.orderFleet.text?.toString().orEmpty(),
            deliveryDistance = ui.deliveryKmInput.text?.toString().orEmpty(),
            paymentMethod = manualPay
        )
        ui.status.text = result.message
        ui.status.setTextColor(Color.parseColor(when (result) {
            CheckResult.MATCH -> "#A8E7BA"
            CheckResult.SCHEDULED, CheckResult.TYPE, CheckResult.DISTANCE, CheckResult.DELIVERY_DISTANCE,
            CheckResult.PAYMENT, CheckResult.DESTINATION, CheckResult.FARE, CheckResult.FLEET -> "#FFAAA5"
            else -> "#E8D9A8"
        }))

        ui.types.check(when (prefs.mode) {
            OrderMode.PRIORITAS_ONLY -> R.id.prior
            OrderMode.REGULAR_ONLY -> R.id.regular
            OrderMode.POOLING_ONLY -> R.id.pooling
            OrderMode.ALL_TYPES -> R.id.allTypes
        })
        ui.paymentFilterGroup.check(when (prefs.paymentFilter) {
            PaymentFilter.ALL -> R.id.payAll
            PaymentFilter.CASH_ONLY -> R.id.payCash
            PaymentFilter.NON_CASH_ONLY -> R.id.payNonCash
        })

        ui.directional.isChecked = prefs.directional
        ui.distanceOn.isChecked = prefs.distanceOn
        ui.distanceOn.isEnabled = !prefs.directional
        ui.distances.check(distanceIds[prefs.distance - 1])

        val delOn = prefs.deliveryDistanceOn
        val delKm = prefs.deliveryDistance
        ui.deliveryDistanceOn.isChecked = delOn
        ui.deliverySeekBar.progress = delKm - 1
        ui.deliverySeekBar.isEnabled = delOn
        ui.deliveryMinus.isEnabled = delOn && delKm > 1
        ui.deliveryPlus.isEnabled = delOn && delKm < 40
        ui.deliveryValueText.text = getString(R.string.delivery_km_value, delKm)

        ui.directionLimits.check(if (prefs.directionDistance == 4) R.id.dirFour else R.id.dirThree)
        enableRadios(ui.types, !prefs.directional)
        enableRadios(ui.distances, !prefs.directional && prefs.distanceOn)
        enableRadios(ui.directionLimits, prefs.directional)
        ui.destinationBox.isEnabled = prefs.directional
        rendering = false
    }

    private fun toast(resource: Int) = Toast.makeText(this, resource, Toast.LENGTH_SHORT).show()

    private fun updateShizuku() {
        val state = ShizukuBridge.state.value
        val (label, color) = when (state) {
            ShizukuState.CONNECTED -> R.string.shizuku_yes to "#A8E7BA"
            ShizukuState.SHELL_CONNECTED -> R.string.shizuku_shell_yes to "#A8E7BA"
            ShizukuState.BINDING -> R.string.shizuku_binding to "#E8D9A8"
            ShizukuState.NO_PERMISSION -> R.string.shizuku_no_perm to "#E8D9A8"
            ShizukuState.STOPPED -> R.string.shizuku_stopped to "#FFAAA5"
            ShizukuState.NOT_INSTALLED -> R.string.shizuku_not_installed to "#FFAAA5"
        }
        ui.shizukuState.setText(label)
        ui.shizukuState.setTextColor(Color.parseColor(color))
        if (state == ShizukuState.BINDING) {
            ui.shizukuState.postDelayed({ ShizukuBridge.checkBindingTimeout() }, ShizukuBridge.BIND_TIMEOUT_MS + 150L)
        }
    }

    private fun updateAccessibility() {
        val own = ComponentName(this, LalamoveAccessibilityService::class.java)
        fun sameService(info: AccessibilityServiceInfo): Boolean {
            val component = info.resolveInfo?.serviceInfo ?: return false
            return ComponentName(component.packageName, component.name) == own
        }
        val enabled = accessibility.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any(::sameService)
        val connected = LalamoveAccessibilityService.connected.value
        val (label, color) = when {
            enabled && connected -> R.string.access_yes to "#A8E7BA"
            enabled || connected -> R.string.access_pending to "#E8D9A8"
            accessibility.installedAccessibilityServiceList.any(::sameService) -> R.string.access_off to "#FFAAA5"
            else -> R.string.access_unknown to "#FFAAA5"
        }
        ui.accessState.setText(label)
        ui.accessState.setTextColor(Color.parseColor(color))
    }

    override fun onStart() {
        super.onStart()
        ShizukuBridge.refreshAndBind()
        accessibility.addAccessibilityStateChangeListener(accessListener)
        try {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, settingsObserver
            )
            observing = true
        } catch (_: SecurityException) {
        }
        updateShizuku()
        updateAccessibility()
    }

    override fun onStop() {
        accessibility.removeAccessibilityStateChangeListener(accessListener)
        if (observing) {
            contentResolver.unregisterContentObserver(settingsObserver)
            observing = false
        }
        super.onStop()
    }
    override fun onResume() {
        super.onResume()
        ShizukuBridge.refreshAndBind()
        render()
        updateShizuku()
        updateAccessibility()
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
