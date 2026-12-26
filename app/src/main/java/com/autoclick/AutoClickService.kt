package com.autoclick

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Path
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class AutoClickService : AccessibilityService() {

    private lateinit var prefs: Prefs
    private lateinit var serviceScope: CoroutineScope
    private lateinit var runner: ClickRunner
    private lateinit var overlay: OverlayController
    private var screenOffRegistered = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF && runner.isRunning) {
                stopClicking()
            }
        }
    }

    val isOverlayVisible: Boolean
        get() = ::overlay.isInitialized && overlay.isVisible

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = Prefs(this)
        serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        runner = ClickRunner(
            scope = serviceScope,
            dispatchTap = ::performTap,
            onRunningChanged = { running -> overlay.setRunning(running) },
            onAutoStopped = {
                Toast.makeText(this, R.string.toast_auto_stopped, Toast.LENGTH_SHORT).show()
            },
            onTargetTapped = { index -> overlay.pulseTarget(index) },
            clockMs = SystemClock::elapsedRealtime
        )
        overlay = OverlayController(
            serviceContext = this,
            prefs = prefs,
            onPlayPause = ::toggleClicking,
            onClose = ::hideOverlay,
            onConfigChanged = { onStateChanged?.invoke() }
        )

        ContextCompat.registerReceiver(
            this,
            screenOffReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        screenOffRegistered = true

        instance = this
        onStateChanged?.invoke()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        stopClicking()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::overlay.isInitialized) {
            overlay.reclampToScreen()
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (::runner.isInitialized &&
            runner.isRunning &&
            event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN &&
            event.action == KeyEvent.ACTION_DOWN
        ) {
            stopClicking()
            Toast.makeText(this, R.string.toast_emergency_stopped, Toast.LENGTH_SHORT).show()
            return true
        }
        return false
    }

    override fun onDestroy() {
        stopClicking()
        if (::overlay.isInitialized) overlay.hide()
        if (screenOffRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            screenOffRegistered = false
        }
        if (::serviceScope.isInitialized) serviceScope.cancel()
        if (instance === this) instance = null
        onStateChanged?.invoke()
        super.onDestroy()
    }

    fun showOverlay() {
        if (!::overlay.isInitialized) return
        overlay.show()
        onStateChanged?.invoke()
    }

    fun hideOverlay() {
        stopClicking()
        if (::overlay.isInitialized) overlay.hide()
        onStateChanged?.invoke()
    }

    fun syncConfigFromMain() {
        if (!::overlay.isInitialized || !overlay.isVisible) return
        overlay.refreshSpeedBadge()
        if (!runner.isRunning) {
            overlay.syncTargetCount(prefs.targetCount, notifyChange = false)
        }
    }

    fun reloadActiveProfile() {
        if (!::overlay.isInitialized || !overlay.isVisible) return
        stopClicking()
        overlay.reloadActiveProfile()
    }

    fun applyTheme() {
        if (!::overlay.isInitialized) return
        stopClicking()
        overlay.refreshTheme()
    }

    fun resetPositions() {
        if (!::overlay.isInitialized) return
        stopClicking()
        overlay.resetPositions()
    }

    private fun toggleClicking() {
        if (runner.isRunning) {
            stopClicking()
        } else {
            runner.start(
                targetsProvider = { overlay.currentTapPoints() },
                intervalProvider = { prefs.intervalMs },
                stopConditionProvider = { prefs.stopCondition },
                phaseProvider = { overlay.activeRunPhase },
                // Let WindowManager apply FLAG_NOT_TOUCHABLE (~2 frames) before tap #1.
                initialDelayMs = 35L
            )
        }
    }

    private fun stopClicking() {
        if (::runner.isInitialized) runner.stop()
    }

    private suspend fun performTap(point: ClickPoint): Boolean {
        val tapDurationMs = ClickRunner.clampTapDuration(prefs.tapDurationMs)
        return withTimeoutOrNull(tapDurationMs + 1_500L) {
            suspendCancellableCoroutine { cont ->
                val path = Path().apply { moveTo(point.x.toFloat(), point.y.toFloat()) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, tapDurationMs)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()

                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    null
                )
                if (!dispatched && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false
    }

    companion object {
        @Volatile
        var instance: AutoClickService? = null
            private set

        var onStateChanged: (() -> Unit)? = null
    }
}
