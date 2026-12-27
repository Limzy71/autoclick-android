package com.autoclick

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.text.InputFilter
import android.text.TextUtils
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.widget.TextViewCompat
import androidx.core.widget.doAfterTextChanged
import kotlin.math.abs

/**
 * Manages the floating Control Bar, 1..N target markers (with optional per-target delay),
 * and the reusable speed editor popup via TYPE_ACCESSIBILITY_OVERLAY.
 */
class OverlayController(
    private val serviceContext: Context,
    private val prefs: Prefs,
    private val onPlayPause: () -> Unit,
    private val onClose: () -> Unit,
    private val onConfigChanged: () -> Unit = {}
) {
    private var themedContext: Context = buildThemedContext()
    private var inflater: LayoutInflater = LayoutInflater.from(themedContext)
    private val windowManager = serviceContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val inputMethodManager =
        serviceContext.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    private val touchSlop = ViewConfiguration.get(themedContext).scaledTouchSlop
    private val targetSizePx = themedContext.resources.getDimensionPixelSize(R.dimen.target_size)

    private var controlBarView: View? = null
    private var controlBarParams: WindowManager.LayoutParams? = null
    private var speedDialogView: View? = null
    private var activeToast: Toast? = null
    private val targetEntries = mutableListOf<TargetEntry>()
    private val pulseInterpolator = DecelerateInterpolator(1.8f)
    private var isRunning = false
    private var userMinimized = false
    private var startWithOnlyFirst = false

    @Volatile
    var activeRunPhase: RunPhase = RunPhase.ALL
        private set

    val isVisible: Boolean
        get() = controlBarView != null

    fun show() {
        if (isVisible) return
        themedContext = buildThemedContext()
        inflater = LayoutInflater.from(themedContext)

        val bounds = safeScreenBounds()
        val bar = inflater.inflate(R.layout.overlay_control_bar, null)
        val barParams = baseLayoutParams(
            x = bounds.left + dpToPx(8),
            y = bounds.top + bounds.height() / 4
        )
        windowManager.addView(bar, barParams)
        controlBarView = bar
        controlBarParams = barParams

        bindControlBar(bar, barParams)
        startWithOnlyFirst = prefs.startWithOnlyFirst
        syncTargetCount(prefs.targetCount, useSavedPoints = true)
        setRunning(false)
    }

    fun hide() {
        hideSpeedEditor()
        removeViewSafe(controlBarView)
        controlBarView = null
        controlBarParams = null
        targetEntries.forEach {
            resetTargetPulse(it)
            removeViewSafe(it.view)
        }
        targetEntries.clear()
        isRunning = false
        userMinimized = false
        activeRunPhase = RunPhase.ALL
    }

    fun refreshTheme() {
        val wasVisible = isVisible
        if (wasVisible) {
            hide()
            show()
        } else {
            themedContext = buildThemedContext()
            inflater = LayoutInflater.from(themedContext)
        }
    }

    fun setRunning(running: Boolean) {
        isRunning = running
        if (running) {
            hideSpeedEditor()
            activeRunPhase = if (startWithOnlyFirst && targetEntries.size >= 2) {
                RunPhase.ONLY_FIRST
            } else {
                RunPhase.ALL
            }
        } else {
            activeRunPhase = if (startWithOnlyFirst && targetEntries.size >= 2) {
                RunPhase.ONLY_FIRST
            } else {
                RunPhase.ALL
            }
        }
        val bar = controlBarView ?: return

        val btnPlayPause = bar.findViewById<ImageButton>(R.id.btnPlayPause)
        btnPlayPause.setImageResource(if (running) R.drawable.ic_pause else R.drawable.ic_play)
        btnPlayPause.setBackgroundResource(if (running) R.drawable.bg_btn_danger else R.drawable.bg_btn_start)
        btnPlayPause.contentDescription = themedContext.getString(
            if (running) R.string.cd_pause else R.string.cd_play
        )

        updateControlBarActionStates()
        applyCompactState(compact = running || userMinimized)
        updateTargetVisualStates()
    }

    private fun updateTargetVisualStates() {
        targetEntries.forEachIndexed { idx, entry ->
            entry.params.flags = if (isRunning) {
                BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                BASE_FLAGS
            }
            val activeNow = when {
                !isRunning -> false
                activeRunPhase == RunPhase.ALL -> true
                activeRunPhase == RunPhase.ONLY_FIRST -> idx == 0
                else -> idx > 0
            }
            val bgRes = when {
                activeNow -> R.drawable.bg_target_marker_active
                entry.customDelayMs != null -> R.drawable.bg_target_marker_custom
                else -> R.drawable.bg_target_marker
            }
            entry.body.setBackgroundResource(bgRes)
            entry.view.alpha = if (!isRunning || activeNow) 1f else 0.45f
            if (!isRunning || !activeNow) resetTargetPulse(entry)
            updateLayoutSafe(entry.view, entry.params)
        }
    }

    /** GPU-only press + inner ripple on the tapped target; root view stays fixed so coords never drift. */
    fun pulseTarget(index: Int) {
        if (!isRunning || !areAnimationsEnabled()) return
        val entry = targetEntries.getOrNull(index) ?: return
        if (!entry.view.isAttachedToWindow) return

        val duration = prefs.tapDurationMs.coerceIn(PULSE_DURATION_MS, PULSE_MAX_DURATION_MS)
        entry.body.animate().cancel()
        entry.body.scaleX = PULSE_PRESS_SCALE
        entry.body.scaleY = PULSE_PRESS_SCALE
        entry.body.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(duration)
            .setInterpolator(pulseInterpolator)
            .start()

        entry.pulse.animate().cancel()
        entry.pulse.scaleX = PULSE_RING_START_SCALE
        entry.pulse.scaleY = PULSE_RING_START_SCALE
        entry.pulse.alpha = PULSE_RING_START_ALPHA
        entry.pulse.animate()
            .scaleX(PULSE_RING_END_SCALE)
            .scaleY(PULSE_RING_END_SCALE)
            .alpha(0f)
            .setDuration(duration)
            .setInterpolator(pulseInterpolator)
            .start()
    }

    private fun resetTargetPulse(entry: TargetEntry) {
        entry.body.animate().cancel()
        entry.body.scaleX = 1f
        entry.body.scaleY = 1f
        entry.pulse.animate().cancel()
        entry.pulse.scaleX = 1f
        entry.pulse.scaleY = 1f
        entry.pulse.alpha = 0f
    }

    private fun areAnimationsEnabled(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ValueAnimator.areAnimatorsEnabled()
        } else {
            true
        }

    fun syncTargetCount(
        desiredCount: Int,
        useSavedPoints: Boolean = false,
        notifyChange: Boolean = true
    ) {
        if (!isVisible) return
        val clamped = ClickRunner.clampTargetCount(desiredCount)

        val bounds = safeScreenBounds()
        val canonicalPoints = ClickRunner.builtInTemplateById(prefs.activeProfile().id)?.points
        if (useSavedPoints) {
            val saved = prefs.loadPoints()
            targetEntries.forEach {
                resetTargetPulse(it)
                removeViewSafe(it.view)
            }
            targetEntries.clear()
            for (i in 0 until clamped) {
                val savedPoint = saved.getOrNull(i)
                val point = when {
                    savedPoint == null -> defaultPointForIndex(i, bounds).copy(
                        delayMs = canonicalPoints?.getOrNull(i)?.delayMs
                    )
                    savedPoint.x < 0 || savedPoint.y < 0 ->
                        defaultPointForIndex(i, bounds).copy(delayMs = savedPoint.delayMs)
                    else -> savedPoint
                }
                addTargetAt(point)
            }
        } else {
            while (targetEntries.size < clamped) {
                val idx = targetEntries.size
                val canonicalDelay = canonicalPoints?.getOrNull(idx)?.delayMs
                addTargetAt(defaultPointForIndex(idx, bounds).copy(delayMs = canonicalDelay))
            }
            while (targetEntries.size > clamped) {
                val removed = targetEntries.removeAt(targetEntries.lastIndex)
                resetTargetPulse(removed)
                removeViewSafe(removed.view)
            }
            persistTargetCenters(changedDelay = false)
            if (notifyChange) onConfigChanged()
        }

        updateControlBarActionStates()
    }

    fun reloadActiveProfile() {
        if (!isVisible) return
        hideSpeedEditor()
        startWithOnlyFirst = prefs.startWithOnlyFirst
        activeRunPhase = if (startWithOnlyFirst && prefs.targetCount >= 2) {
            RunPhase.ONLY_FIRST
        } else {
            RunPhase.ALL
        }
        refreshSpeedBadge()
        syncTargetCount(prefs.targetCount, useSavedPoints = true)
    }

    /** Keeps control bar and target markers inside visible bounds and adapts bar orientation in landscape. */
    fun reclampToScreen() {
        if (!isVisible) return
        applyCompactState(compact = isRunning || userMinimized)
        val bounds = safeScreenBounds()
        val bar = controlBarView
        val barParams = controlBarParams
        if (bar != null && barParams != null) {
            // Post so bar.width/height reflect the new horizontal/vertical layout after rotation.
            bar.post {
                if (!bar.isAttachedToWindow) return@post
                val latestBounds = safeScreenBounds()
                val maxX = (latestBounds.right - bar.width).coerceAtLeast(latestBounds.left)
                val maxY = (latestBounds.bottom - bar.height).coerceAtLeast(latestBounds.top)
                barParams.x = barParams.x.coerceIn(latestBounds.left, maxX)
                barParams.y = barParams.y.coerceIn(latestBounds.top, maxY)
                updateLayoutSafe(bar, barParams)
            }
        }
        val maxTargetX = (bounds.right - targetSizePx).coerceAtLeast(bounds.left)
        val maxTargetY = (bounds.bottom - targetSizePx).coerceAtLeast(bounds.top)
        targetEntries.forEach { entry ->
            entry.params.x = entry.params.x.coerceIn(bounds.left, maxTargetX)
            entry.params.y = entry.params.y.coerceIn(bounds.top, maxTargetY)
            updateLayoutSafe(entry.view, entry.params)
        }
    }

    fun resetPositions() {
        prefs.clearPoints()
        if (isVisible) {
            hideSpeedEditor()
            syncTargetCount(prefs.targetCount, useSavedPoints = true)
        }
    }

    fun refreshSpeedBadge() {
        controlBarView?.findViewById<TextView>(R.id.tvOverlaySpeed)?.text =
            themedContext.formatCompactBadge(prefs.intervalMs)
    }

    /**
     * Reads exact center screen coordinates directly from each attached view so taps stay
     * pixel-accurate across notches, punch-hole cameras, and navigation bars.
     */
    fun currentTapPoints(): List<ClickPoint> {
        val loc = IntArray(2)
        return targetEntries.map { entry ->
            entry.view.getLocationOnScreen(loc)
            val halfW = (if (entry.view.width > 0) entry.view.width else targetSizePx) / 2
            val halfH = (if (entry.view.height > 0) entry.view.height else targetSizePx) / 2
            ClickPoint(loc[0] + halfW, loc[1] + halfH, entry.customDelayMs)
        }
    }

    private fun buildThemedContext(): Context {
        val config = Configuration(serviceContext.resources.configuration)
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
            if (prefs.isDarkTheme) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        return ContextThemeWrapper(serviceContext.createConfigurationContext(config), R.style.Theme_AutoClick)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindControlBar(bar: View, barParams: WindowManager.LayoutParams) {
        val dragHandle = bar.findViewById<View>(R.id.ivDragHandle)
        attachDrag(handle = dragHandle, windowView = bar, params = barParams)

        val btnPlayPause = bar.findViewById<ImageButton>(R.id.btnPlayPause)
        // Stop immediately on finger touch while running; otherwise rapid dispatchGesture()
        // injections send ACTION_CANCEL to the user's finger before ACTION_UP completes.
        var playPauseConsumed = false
        btnPlayPause.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (isRunning) {
                        playPauseConsumed = true
                        onPlayPause()
                        true
                    } else {
                        false
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (playPauseConsumed) {
                        true
                    } else if (isRunning) {
                        playPauseConsumed = true
                        onPlayPause()
                        true
                    } else {
                        false
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (playPauseConsumed) {
                        playPauseConsumed = false
                        true
                    } else {
                        false
                    }
                }

                else -> playPauseConsumed
            }
        }
        btnPlayPause.setOnClickListener {
            onPlayPause()
        }

        val btnPhase = bar.findViewById<TextView>(R.id.btnPhaseSwitch)
        // Instant ACTION_DOWN response while running so switching from Target 1 -> 2..N never misses or double-toggles.
        var phaseConsumed = false
        btnPhase.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (isRunning) {
                        phaseConsumed = true
                        handlePhaseSwitchTap()
                        true
                    } else {
                        false
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (phaseConsumed) {
                        phaseConsumed = false
                        true
                    } else {
                        false
                    }
                }

                else -> phaseConsumed
            }
        }
        btnPhase.setOnClickListener {
            handlePhaseSwitchTap()
        }

        bar.findViewById<ImageButton>(R.id.btnOverlayAdd).setOnClickListener {
            if (!isRunning && targetEntries.size < ClickRunner.MAX_TARGETS) {
                syncTargetCount(targetEntries.size + 1)
            }
        }

        bar.findViewById<ImageButton>(R.id.btnOverlayRemove).setOnClickListener {
            if (!isRunning && targetEntries.size > ClickRunner.MIN_TARGETS) {
                syncTargetCount(targetEntries.size - 1)
            }
        }

        val tvSpeed = bar.findViewById<TextView>(R.id.tvOverlaySpeed)
        tvSpeed.text = themedContext.formatCompactBadge(prefs.intervalMs)
        tvSpeed.setOnClickListener {
            if (isRunning) return@setOnClickListener
            if (prefs.isActiveBuiltIn()) {
                activeToast?.cancel()
                activeToast = Toast.makeText(
                    themedContext,
                    R.string.toast_template_locked,
                    Toast.LENGTH_SHORT
                ).also { it.show() }
            } else {
                showSpeedEditor(targetIndex = null)
            }
        }

        bar.findViewById<ImageButton>(R.id.btnOverlayTemplates).setOnClickListener {
            if (!isRunning) showTemplatePicker()
        }

        bar.findViewById<ImageButton>(R.id.btnOverlayClose).setOnClickListener {
            onClose()
        }

        val btnCompact = bar.findViewById<ImageButton>(R.id.btnToggleCompact)
        attachDrag(handle = btnCompact, windowView = bar, params = barParams)
        btnCompact.setOnClickListener {
            userMinimized = !isCompactVisible()
            applyCompactState(compact = userMinimized)
        }
    }

    /**
     * Reuses one dialog layout for both global click interval (targetIndex == null)
     * and per-target custom delay (targetIndex != null).
     */
    private fun showSpeedEditor(targetIndex: Int?) {
        if (speedDialogView != null || !isVisible) return
        val targetEntry = targetIndex?.let { targetEntries.getOrNull(it) }
        if (targetIndex != null && targetEntry == null) return

        val scrim = createDialogScrim()

        val card = inflater.inflate(R.layout.overlay_speed_dialog, scrim, false)
        card.isClickable = true
        val maxCardWidth = (safeScreenBounds().width() - dpToPx(24)).coerceAtLeast(dpToPx(240))
        val cardParams = FrameLayout.LayoutParams(
            dpToPx(328).coerceAtMost(maxCardWidth),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ).apply {
            topMargin = dpToPx(16)
            bottomMargin = dpToPx(16)
        }
        scrim.addView(card, cardParams)

        val tvTitle = card.findViewById<TextView>(R.id.tvOverlaySpeedTitle)
        val tvRate = card.findViewById<TextView>(R.id.tvOverlaySpeedRate)
        val etSpeed = card.findViewById<EditText>(R.id.etOverlaySpeedMs)
        val btnResetOrGlobal = card.findViewById<Button>(R.id.btnOverlayResetSpeed)
        val tvError = card.findViewById<TextView>(R.id.tvOverlaySpeedError)
        val tvAdvice = card.findViewById<TextView>(R.id.tvOverlaySpeedAdvice)
        val groupTapDuration = card.findViewById<View>(R.id.groupOverlayTapDuration)
        val tvTapValue = card.findViewById<TextView>(R.id.tvOverlayTapDurationValue)
        val etTapDuration = card.findViewById<EditText>(R.id.etOverlayTapDurationMs)
        val btnResetTap = card.findViewById<Button>(R.id.btnOverlayResetTapDuration)
        val tvTapError = card.findViewById<TextView>(R.id.tvOverlayTapDurationError)

        val unitButtons = listOf(
            card.findViewById<Button>(R.id.btnOvUnitMs) to TimeUnitOption.MS,
            card.findViewById<Button>(R.id.btnOvUnitSec) to TimeUnitOption.SECONDS,
            card.findViewById<Button>(R.id.btnOvUnitMin) to TimeUnitOption.MINUTES
        )
        val presetButtons = listOf(
            card.findViewById<Button>(R.id.btnOvPreset20),
            card.findViewById<Button>(R.id.btnOvPreset25),
            card.findViewById<Button>(R.id.btnOvPreset50),
            card.findViewById<Button>(R.id.btnOvPreset75),
            card.findViewById<Button>(R.id.btnOvPreset100),
            card.findViewById<Button>(R.id.btnOvPreset150),
            card.findViewById<Button>(R.id.btnOvPreset300),
            card.findViewById<Button>(R.id.btnOvPreset500)
        )
        val tapChips = listOf(
            card.findViewById<Button>(R.id.btnOvTap20) to ClickRunner.TAP_DURATION_PRESETS_MS[0],
            card.findViewById<Button>(R.id.btnOvTap40) to ClickRunner.TAP_DURATION_PRESETS_MS[1],
            card.findViewById<Button>(R.id.btnOvTap60) to ClickRunner.TAP_DURATION_PRESETS_MS[2],
            card.findViewById<Button>(R.id.btnOvTap100) to ClickRunner.TAP_DURATION_PRESETS_MS[3]
        )
        tapChips.forEach { (btn, _) ->
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                btn,
                10,
                12,
                1,
                TypedValue.COMPLEX_UNIT_SP
            )
        }

        val editingGlobal = targetIndex == null
        if (targetIndex != null) {
            tvTitle.text = themedContext.getString(R.string.overlay_target_delay_title, targetIndex + 1)
            btnResetOrGlobal.setText(R.string.btn_follow_global)
            groupTapDuration.visibility = View.GONE
        } else {
            tvTitle.setText(R.string.overlay_speed_title)
            btnResetOrGlobal.setText(R.string.btn_reset_speed)
            groupTapDuration.visibility = View.VISIBLE
        }

        val initialMs = targetEntry?.customDelayMs ?: prefs.intervalMs
        var currentUnit = ClickRunner.preferredUnitAndValue(initialMs).second
        var currentTapMs = prefs.tapDurationMs
        var lastNotifiedMs: Long? = null
        var updatingInput = false

        fun showToast(msg: String) {
            activeToast?.cancel()
            activeToast = Toast.makeText(themedContext, msg, Toast.LENGTH_SHORT).also { it.show() }
        }

        fun showNoticeToast(ms: Long) {
            if (lastNotifiedMs == ms) return
            val msg = themedContext.speedNoticeMessage(ms) ?: return
            lastNotifiedMs = ms
            showToast(msg)
        }

        fun renderUnitPresets(selectedMs: Long) {
            val values = ClickRunner.presetValuesForUnit(currentUnit)
            presetButtons.mapIndexed { idx, btn ->
                val value = values[idx]
                btn.text = value.toString()
                btn to (value * currentUnit.factorMs)
            }.highlightOption(selectedMs)
        }

        fun previewMs(ms: Long) {
            tvError.visibility = View.GONE
            tvRate.text = themedContext.formatSpeedRate(ms, currentTapMs)
            tvAdvice.bindSpeedAdvice(ms)
            unitButtons.highlightOption(currentUnit)
            renderUnitPresets(ms)
        }

        fun setInputForMs(ms: Long, unit: TimeUnitOption) {
            currentUnit = unit
            updatingInput = true
            try {
                val shown = (ms / unit.factorMs).coerceAtLeast(1L).toString()
                etSpeed.setText(shown)
                etSpeed.setSelection(shown.length)
                previewMs(ms)
            } finally {
                updatingInput = false
            }
        }

        fun setTapDurationInput(ms: Long, updateEditText: Boolean = true) {
            currentTapMs = ClickRunner.clampTapDuration(ms)
            tvTapError.visibility = View.GONE
            tvTapValue.text = themedContext.getString(R.string.speed_ms_fmt, currentTapMs)
            tapChips.highlightOption(currentTapMs)
            if (updateEditText) {
                updatingInput = true
                try {
                    val shown = currentTapMs.toString()
                    etTapDuration.setText(shown)
                    etTapDuration.setSelection(shown.length)
                } finally {
                    updatingInput = false
                }
            }
            val parsedSpeed = ClickRunner.parseManualInterval(etSpeed.text.toString(), currentUnit)
            if (parsedSpeed != null) {
                tvRate.text = themedContext.formatSpeedRate(parsedSpeed, currentTapMs)
            }
        }

        fun commitAndClose() {
            val parsed = ClickRunner.parseManualInterval(etSpeed.text.toString(), currentUnit)
            if (parsed == null) {
                tvError.visibility = View.VISIBLE
                return
            }
            if (targetEntry != null) {
                targetEntry.customDelayMs = parsed
                updateTargetLabel(targetEntry, targetIndex + 1)
                persistTargetCenters(changedDelay = true)
            } else {
                val parsedTap = ClickRunner.parseTapDuration(etTapDuration.text.toString())
                if (parsedTap == null) {
                    tvTapError.visibility = View.VISIBLE
                    return
                }
                prefs.intervalMs = parsed
                prefs.tapDurationMs = parsedTap
                refreshSpeedBadge()
            }
            onConfigChanged()
            hideSpeedEditor()
            showNoticeToast(parsed)
        }

        setInputForMs(initialMs, currentUnit)
        if (editingGlobal) setTapDurationInput(prefs.tapDurationMs)

        etTapDuration.doAfterTextChanged { editable ->
            if (updatingInput || !editingGlobal) return@doAfterTextChanged
            val raw = editable?.toString().orEmpty()
            val parsed = ClickRunner.parseTapDuration(raw)
            if (parsed != null) {
                setTapDurationInput(parsed, updateEditText = false)
            } else {
                tvTapError.visibility = if (raw.isBlank()) View.GONE else View.VISIBLE
                tapChips.highlightOption(-1L)
            }
        }

        etTapDuration.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitAndClose()
                true
            } else {
                false
            }
        }

        btnResetTap.setOnClickListener {
            setTapDurationInput(ClickRunner.DEFAULT_TAP_DURATION_MS)
        }

        tapChips.forEach { (btn, tapMs) ->
            btn.setOnClickListener { setTapDurationInput(tapMs) }
        }

        unitButtons.forEach { (btn, unit) ->
            btn.setOnClickListener {
                if (currentUnit == unit) return@setOnClickListener
                val currentValid = ClickRunner.parseManualInterval(etSpeed.text.toString(), currentUnit)
                    ?: initialMs
                val converted = when (unit) {
                    TimeUnitOption.MS -> currentValid.coerceIn(ClickRunner.MIN_INTERVAL_MS, 500L)
                    TimeUnitOption.SECONDS -> (currentValid / 1_000L).coerceIn(1L, 59L)
                    TimeUnitOption.MINUTES -> (currentValid / 60_000L).coerceIn(1L, 60L)
                }
                val validMs = ClickRunner.toMillis(converted, unit) ?: ClickRunner.DEFAULT_INTERVAL_MS
                setInputForMs(validMs, unit)
                showNoticeToast(validMs)
            }
        }

        etSpeed.doAfterTextChanged { editable ->
            if (updatingInput) return@doAfterTextChanged
            val raw = editable?.toString().orEmpty()
            val parsed = ClickRunner.parseManualInterval(raw, currentUnit)
            if (parsed != null) {
                previewMs(parsed)
            } else {
                tvError.visibility = if (raw.isBlank()) View.GONE else View.VISIBLE
                renderUnitPresets(-1L)
            }
        }

        etSpeed.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitAndClose()
                true
            } else {
                false
            }
        }

        presetButtons.forEachIndexed { idx, btn ->
            btn.setOnClickListener {
                val values = ClickRunner.presetValuesForUnit(currentUnit)
                val unitVal = values.getOrNull(idx) ?: return@setOnClickListener
                val ms = ClickRunner.toMillis(unitVal, currentUnit) ?: return@setOnClickListener
                setInputForMs(ms, currentUnit)
                showNoticeToast(ms)
            }
        }

        btnResetOrGlobal.setOnClickListener {
            if (targetEntry != null) {
                targetEntry.customDelayMs = null
                updateTargetLabel(targetEntry, targetIndex + 1)
                persistTargetCenters(changedDelay = true)
                onConfigChanged()
                hideSpeedEditor()
                showToast(themedContext.getString(R.string.toast_target_delay_global, targetIndex + 1))
            } else {
                setInputForMs(ClickRunner.DEFAULT_INTERVAL_MS, TimeUnitOption.MS)
            }
        }

        card.findViewById<Button>(R.id.btnOverlaySpeedCancel).setOnClickListener {
            hideSpeedEditor()
        }
        card.findViewById<Button>(R.id.btnOverlaySpeedSave).setOnClickListener {
            commitAndClose()
        }

        showOverlayDialog(scrim, softInputVisible = true)
        etSpeed.post {
            etSpeed.requestFocus()
            inputMethodManager.showSoftInput(etSpeed, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /** Lets users switch between built-in and custom templates directly from the floating overlay. */
    private fun showTemplatePicker() {
        if (speedDialogView != null || !isVisible || isRunning) return

        val scrim = createDialogScrim()
        val card = inflater.inflate(R.layout.overlay_template_dialog, scrim, false)
        card.isClickable = true

        val bounds = safeScreenBounds()
        val maxCardWidth = (bounds.width() - dpToPx(24)).coerceAtLeast(dpToPx(240))
        val cardParams = FrameLayout.LayoutParams(
            dpToPx(328).coerceAtMost(maxCardWidth),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ).apply {
            topMargin = dpToPx(16)
            bottomMargin = dpToPx(16)
        }
        scrim.addView(card, cardParams)

        val listContainer = card.findViewById<LinearLayout>(R.id.containerOverlayTemplates)
        val templates = prefs.loadSelectableTemplates()
        val activeId = prefs.activeProfile().id
        val gap = themedContext.resources.getDimensionPixelSize(R.dimen.space_sm)
        val padH = dpToPx(14)
        val padV = dpToPx(10)

        templates.forEachIndexed { idx, profile ->
            val selected = profile.id == activeId
            val item = LinearLayout(themedContext).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padH, padV, padH, padV)
                minimumHeight = dpToPx(56)
                setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_btn_secondary)
                isClickable = true
                isFocusable = true
            }

            val headerRow = LinearLayout(themedContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tvName = TextView(themedContext).apply {
                text = profile.name
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(
                    ContextCompat.getColor(
                        themedContext,
                        if (selected) R.color.accent_start else R.color.text_primary
                    )
                )
            }
            headerRow.addView(
                tvName,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (selected) {
                val tvBadge = TextView(themedContext).apply {
                    setText(R.string.overlay_template_active_badge)
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(ContextCompat.getColor(themedContext, R.color.accent_start))
                }
                val badgeLp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = gap }
                headerRow.addView(tvBadge, badgeLp)
            }
            item.addView(
                headerRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val tvSummary = TextView(themedContext).apply {
                val baseSummary = themedContext.getString(
                    R.string.overlay_template_summary_fmt,
                    themedContext.formatIntervalLabel(profile.intervalMs),
                    profile.tapDurationMs,
                    profile.targetCount
                )
                text = if (profile.targetCount >= 2 && profile.startWithOnlyFirst) {
                    themedContext.getString(R.string.overlay_template_summary_only_first_fmt, baseSummary)
                } else {
                    baseSummary
                }
                textSize = 12f
                fontFeatureSettings = "tnum"
                setTextColor(ContextCompat.getColor(themedContext, R.color.text_muted))
            }
            val summaryLp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dpToPx(2) }
            item.addView(tvSummary, summaryLp)

            item.setOnClickListener {
                prefs.selectTemplate(profile.id)
                hideSpeedEditor()
                reloadActiveProfile()
                onConfigChanged()
                activeToast?.cancel()
                activeToast = Toast.makeText(
                    themedContext,
                    themedContext.getString(R.string.toast_template_switched, profile.name),
                    Toast.LENGTH_SHORT
                ).also { it.show() }
            }

            val itemLp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (idx > 0) topMargin = gap
            }
            listContainer.addView(item, itemLp)
        }

        val groupSaveLayout = card.findViewById<View>(R.id.groupOverlaySaveLayout)
        val etLayoutName = card.findViewById<EditText>(R.id.etOverlayLayoutName)
        val tvLayoutCounter = card.findViewById<TextView>(R.id.tvOverlayLayoutCounter)
        val tvLayoutError = card.findViewById<TextView>(R.id.tvOverlayLayoutError)
        val btnSaveLayout = card.findViewById<Button>(R.id.btnOverlaySaveLayout)
        val btnLayoutCancel = card.findViewById<Button>(R.id.btnOverlayLayoutCancel)
        val btnLayoutConfirm = card.findViewById<Button>(R.id.btnOverlayLayoutConfirm)

        val maxLen = ClickRunner.MAX_PRESET_NAME_LEN
        etLayoutName.filters = arrayOf(InputFilter.LengthFilter(maxLen))
        tvLayoutCounter.text = themedContext.getString(R.string.preset_name_counter_fmt, 0, maxLen)
        etLayoutName.doAfterTextChanged { text ->
            tvLayoutCounter.text = themedContext.getString(R.string.preset_name_counter_fmt, text?.length ?: 0, maxLen)
            tvLayoutError.visibility = View.GONE
        }

        val customCount = prefs.customTemplateCount()
        val canSaveNew = customCount < ClickRunner.MAX_CUSTOM_TEMPLATES
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
            btnSaveLayout,
            11,
            14,
            1,
            TypedValue.COMPLEX_UNIT_SP
        )
        btnSaveLayout.isEnabled = canSaveNew
        btnSaveLayout.alpha = if (canSaveNew) 1f else 0.45f
        btnSaveLayout.text = if (canSaveNew) {
            themedContext.getString(R.string.btn_save_current_layout_count_fmt, customCount, ClickRunner.MAX_CUSTOM_TEMPLATES)
        } else {
            themedContext.getString(R.string.btn_create_template_full, ClickRunner.MAX_CUSTOM_TEMPLATES)
        }

        fun commitSaveLayout() {
            val cleanName = ClickRunner.sanitizePresetName(etLayoutName.text.toString())
            if (cleanName.isEmpty()) {
                tvLayoutError.setText(R.string.toast_preset_name_empty)
                tvLayoutError.visibility = View.VISIBLE
                return
            }
            val half = targetSizePx / 2
            val currentLayoutPoints = targetEntries.map { entry ->
                ClickPoint(entry.params.x + half, entry.params.y + half, entry.customDelayMs)
            }
            val created = prefs.saveCurrentLayoutAsTemplate(
                name = cleanName,
                points = currentLayoutPoints,
                startWithOnlyFirst = startWithOnlyFirst
            )
            if (created == null) {
                tvLayoutError.text = themedContext.getString(
                    R.string.toast_template_limit_reached,
                    ClickRunner.MAX_CUSTOM_TEMPLATES
                )
                tvLayoutError.visibility = View.VISIBLE
                return
            }
            hideSpeedEditor()
            reloadActiveProfile()
            onConfigChanged()
            activeToast?.cancel()
            activeToast = Toast.makeText(
                themedContext,
                themedContext.getString(R.string.toast_layout_saved, created.name),
                Toast.LENGTH_SHORT
            ).also { it.show() }
        }

        btnSaveLayout.setOnClickListener {
            if (!canSaveNew) return@setOnClickListener
            groupSaveLayout.visibility = View.VISIBLE
            btnSaveLayout.visibility = View.GONE
            etLayoutName.post {
                etLayoutName.requestFocus()
                inputMethodManager.showSoftInput(etLayoutName, InputMethodManager.SHOW_IMPLICIT)
            }
        }

        btnLayoutCancel.setOnClickListener {
            runCatching { inputMethodManager.hideSoftInputFromWindow(etLayoutName.windowToken, 0) }
            etLayoutName.setText("")
            tvLayoutError.visibility = View.GONE
            groupSaveLayout.visibility = View.GONE
            btnSaveLayout.visibility = View.VISIBLE
        }

        btnLayoutConfirm.setOnClickListener { commitSaveLayout() }
        etLayoutName.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitSaveLayout()
                true
            } else {
                false
            }
        }

        card.findViewById<Button>(R.id.btnOverlayTemplateClose).setOnClickListener {
            hideSpeedEditor()
        }

        showOverlayDialog(scrim, softInputVisible = false)
    }

    private fun createDialogScrim(): FrameLayout = object : FrameLayout(themedContext) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                hideSpeedEditor()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
    }.apply {
        setBackgroundColor(ContextCompat.getColor(themedContext, R.color.bg_scrim))
        setOnClickListener { hideSpeedEditor() }
    }

    private fun showOverlayDialog(scrim: View, softInputVisible: Boolean) {
        val dialogParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            softInputMode = if (softInputVisible) {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        windowManager.addView(scrim, dialogParams)
        speedDialogView = scrim
    }

    private fun hideSpeedEditor() {
        val dialog = speedDialogView ?: return
        dialog.windowToken?.let { token ->
            runCatching { inputMethodManager.hideSoftInputFromWindow(token, 0) }
        }
        removeViewSafe(dialog)
        speedDialogView = null
    }

    private fun isCompactVisible(): Boolean {
        val bar = controlBarView ?: return false
        return bar.findViewById<View>(R.id.groupExtraControls).visibility == View.GONE
    }

    private fun applyCompactState(compact: Boolean) {
        val bar = controlBarView as? LinearLayout ?: return
        val params = controlBarParams ?: return
        val bounds = safeScreenBounds()
        // Switch bar to horizontal on short landscape screens so all buttons remain reachable.
        val horizontal = bounds.height() < dpToPx(430)
        val orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        val gap = themedContext.resources.getDimensionPixelSize(R.dimen.space_sm)

        bar.orientation = orientation
        val extras = bar.findViewById<LinearLayout>(R.id.groupExtraControls)
        extras.orientation = orientation

        bar.findViewById<View>(R.id.ivDragHandle).visibility = if (compact) View.GONE else View.VISIBLE
        extras.visibility = if (compact) View.GONE else View.VISIBLE

        val divider = bar.findViewById<View>(R.id.viewBarDivider)
        val divLp = divider.layoutParams as ViewGroup.MarginLayoutParams
        if (horizontal) {
            divLp.width = dpToPx(1)
            divLp.height = dpToPx(32)
            divLp.setMargins(gap, 0, gap, 0)
        } else {
            divLp.width = dpToPx(32)
            divLp.height = dpToPx(1)
            divLp.setMargins(0, gap, 0, gap)
        }
        divider.layoutParams = divLp

        fun setSpacing(view: View, leadingGap: Int) {
            val lp = view.layoutParams as ViewGroup.MarginLayoutParams
            if (horizontal) lp.setMargins(leadingGap, 0, 0, 0) else lp.setMargins(0, leadingGap, 0, 0)
            view.layoutParams = lp
        }

        setSpacing(bar.findViewById(R.id.btnPlayPause), if (compact) 0 else gap)
        setSpacing(bar.findViewById(R.id.btnPhaseSwitch), gap)
        setSpacing(bar.findViewById(R.id.btnOverlayRemove), gap)
        setSpacing(bar.findViewById(R.id.tvOverlaySpeed), gap)
        setSpacing(bar.findViewById(R.id.btnOverlayTemplates), gap)
        setSpacing(bar.findViewById(R.id.btnOverlayClose), gap)
        setSpacing(bar.findViewById(R.id.btnToggleCompact), gap)

        val btnCompact = bar.findViewById<ImageButton>(R.id.btnToggleCompact)
        btnCompact.setImageResource(if (compact) R.drawable.ic_chevron_down else R.drawable.ic_chevron_up)
        btnCompact.contentDescription = themedContext.getString(
            if (compact) R.string.cd_expand_bar else R.string.cd_minimize_bar
        )
        updateLayoutSafe(bar, params)
    }

    private fun addTargetAt(point: ClickPoint) {
        val number = targetEntries.size + 1
        val markerView = inflater.inflate(R.layout.overlay_target_marker, null)
        val body = markerView.findViewById<View>(R.id.targetMarkerBody)
        val pulse = markerView.findViewById<View>(R.id.viewTargetPulse)
        val tvNumber = markerView.findViewById<TextView>(R.id.tvTargetNumber)
        val tvDelay = markerView.findViewById<TextView>(R.id.tvTargetDelay)

        val bounds = safeScreenBounds()
        val half = targetSizePx / 2
        val clampedX = (point.x - half).coerceIn(bounds.left, (bounds.right - targetSizePx).coerceAtLeast(bounds.left))
        val clampedY = (point.y - half).coerceIn(bounds.top, (bounds.bottom - targetSizePx).coerceAtLeast(bounds.top))

        val params = baseLayoutParams(
            x = clampedX,
            y = clampedY,
            width = targetSizePx,
            height = targetSizePx
        )
        windowManager.addView(markerView, params)

        val entry = TargetEntry(markerView, body, pulse, tvNumber, tvDelay, params, point.delayMs)
        updateTargetLabel(entry, number)

        attachDrag(
            handle = markerView,
            windowView = markerView,
            params = params,
            onMoved = { persistTargetCenters() }
        )
        markerView.setOnClickListener {
            if (isRunning) return@setOnClickListener
            if (prefs.isActiveBuiltIn()) {
                activeToast?.cancel()
                activeToast = Toast.makeText(
                    themedContext,
                    R.string.toast_template_locked,
                    Toast.LENGTH_SHORT
                ).also { it.show() }
                return@setOnClickListener
            }
            val idx = targetEntries.indexOf(entry)
            if (idx >= 0) showSpeedEditor(targetIndex = idx)
        }

        targetEntries.add(entry)
    }

    private fun updateTargetLabel(entry: TargetEntry, number: Int) {
        val custom = entry.customDelayMs
        entry.tvNumber.text = number.toString()
        if (custom != null) {
            val (value, unit) = ClickRunner.preferredUnitAndValue(custom)
            entry.tvDelay.text = when (unit) {
                TimeUnitOption.MS -> "${value}ms"
                TimeUnitOption.SECONDS -> "${value}dtk"
                TimeUnitOption.MINUTES -> "${value}mnt"
            }
            entry.tvDelay.visibility = View.VISIBLE
            entry.body.setBackgroundResource(R.drawable.bg_target_marker_custom)
            entry.view.contentDescription = themedContext.getString(
                R.string.cd_target_custom_fmt,
                number,
                themedContext.formatIntervalLabel(custom)
            )
        } else {
            entry.tvDelay.visibility = View.GONE
            entry.body.setBackgroundResource(R.drawable.bg_target_marker)
            entry.view.contentDescription = themedContext.getString(R.string.cd_target_fmt, number)
        }
    }

    private fun handlePhaseSwitchTap() {
        if (targetEntries.size < 2) return
        if (isRunning) {
            activeRunPhase = if (activeRunPhase == RunPhase.ONLY_FIRST) {
                RunPhase.FROM_SECOND
            } else {
                RunPhase.ONLY_FIRST
            }
            updateControlBarActionStates()
            updateTargetVisualStates()
            if (activeRunPhase == RunPhase.FROM_SECOND) {
                activeToast?.cancel()
                activeToast = Toast.makeText(
                    themedContext,
                    R.string.toast_phase_from_second,
                    Toast.LENGTH_SHORT
                ).also { it.show() }
            }
        } else {
            startWithOnlyFirst = !startWithOnlyFirst
            prefs.startWithOnlyFirst = startWithOnlyFirst
            activeRunPhase = if (startWithOnlyFirst) RunPhase.ONLY_FIRST else RunPhase.ALL
            updateControlBarActionStates()
            activeToast?.cancel()
            activeToast = Toast.makeText(
                themedContext,
                if (startWithOnlyFirst) R.string.toast_phase_only_first else R.string.toast_phase_all,
                Toast.LENGTH_SHORT
            ).also { it.show() }
        }
    }

    private fun updateControlBarActionStates() {
        val bar = controlBarView ?: return
        val speedEditable = !isRunning && !prefs.isActiveBuiltIn()
        setButtonEnabled(
            bar.findViewById(R.id.btnOverlayAdd),
            !isRunning && targetEntries.size < ClickRunner.MAX_TARGETS
        )
        setButtonEnabled(
            bar.findViewById(R.id.btnOverlayRemove),
            !isRunning && targetEntries.size > ClickRunner.MIN_TARGETS
        )
        val tvSpeed = bar.findViewById<View>(R.id.tvOverlaySpeed)
        tvSpeed.isEnabled = !isRunning
        tvSpeed.alpha = if (speedEditable) 1f else 0.45f
        setButtonEnabled(bar.findViewById(R.id.btnOverlayTemplates), !isRunning)

        val btnPhase = bar.findViewById<TextView>(R.id.btnPhaseSwitch)
        val hasMulti = targetEntries.size >= 2
        val showPhase = hasMulti && (!isRunning || activeRunPhase != RunPhase.ALL)
        btnPhase.visibility = if (showPhase) View.VISIBLE else View.GONE
        if (showPhase) {
            when {
                isRunning && activeRunPhase == RunPhase.ONLY_FIRST -> {
                    btnPhase.setText(R.string.phase_badge_next)
                    btnPhase.setBackgroundResource(R.drawable.bg_info_box)
                    btnPhase.setTextColor(ContextCompat.getColor(themedContext, R.color.status_info))
                    btnPhase.contentDescription = themedContext.getString(R.string.cd_phase_next)
                }

                isRunning && activeRunPhase == RunPhase.FROM_SECOND -> {
                    btnPhase.setText(R.string.phase_badge_next)
                    btnPhase.setBackgroundResource(R.drawable.bg_chip_selected)
                    btnPhase.setTextColor(ContextCompat.getColor(themedContext, R.color.accent_start))
                    btnPhase.contentDescription = themedContext.getString(R.string.cd_phase_only_first)
                }

                startWithOnlyFirst -> {
                    btnPhase.setText(R.string.phase_badge_first)
                    btnPhase.setBackgroundResource(R.drawable.bg_info_box)
                    btnPhase.setTextColor(ContextCompat.getColor(themedContext, R.color.status_info))
                    btnPhase.contentDescription = themedContext.getString(R.string.cd_phase_only_first)
                }

                else -> {
                    btnPhase.setText(R.string.phase_badge_all)
                    btnPhase.setBackgroundResource(R.drawable.bg_btn_secondary)
                    btnPhase.setTextColor(ContextCompat.getColor(themedContext, R.color.text_primary))
                    btnPhase.contentDescription = themedContext.getString(R.string.cd_phase_all)
                }
            }
        }
    }

    private fun persistTargetCenters(changedDelay: Boolean = false) {
        if (targetEntries.isEmpty()) return
        val half = targetSizePx / 2
        val centers = targetEntries.map { entry ->
            ClickPoint(entry.params.x + half, entry.params.y + half, entry.customDelayMs)
        }
        prefs.savePoints(centers, changedDelay = changedDelay)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDrag(
        handle: View,
        windowView: View,
        params: WindowManager.LayoutParams,
        onMoved: (() -> Unit)? = null
    ) {
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var moved = false

        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                    }
                    if (moved) {
                        val bounds = safeScreenBounds()
                        val maxX = (bounds.right - windowView.width).coerceAtLeast(bounds.left)
                        val maxY = (bounds.bottom - windowView.height).coerceAtLeast(bounds.top)
                        params.x = (initialX + dx).coerceIn(bounds.left, maxX)
                        params.y = (initialY + dy).coerceIn(bounds.top, maxY)
                        updateLayoutSafe(windowView, params)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        onMoved?.invoke()
                    } else {
                        view.performClick()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (moved) onMoved?.invoke()
                    moved = false
                    true
                }

                else -> false
            }
        }
    }

    private fun baseLayoutParams(
        x: Int,
        y: Int,
        width: Int = WindowManager.LayoutParams.WRAP_CONTENT,
        height: Int = WindowManager.LayoutParams.WRAP_CONTENT
    ): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            BASE_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun defaultPointForIndex(index: Int, bounds: Rect): ClickPoint {
        val spacing = dpToPx(64)
        val centerX = bounds.centerX()
        val startY = bounds.top + (bounds.height() * 0.35f).toInt()
        val offsetX = if (index % 2 == 0) 0 else dpToPx(56)
        val minX = bounds.left + targetSizePx
        val maxX = (bounds.right - targetSizePx).coerceAtLeast(minX)
        val minY = bounds.top + targetSizePx
        val maxY = (bounds.bottom - targetSizePx).coerceAtLeast(minY)
        val x = (centerX + offsetX).coerceIn(minX, maxX)
        val y = (startY + (index / 2) * spacing).coerceIn(minY, maxY)
        return ClickPoint(x, y)
    }

    private fun safeScreenBounds(): Rect {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            val b = metrics.bounds
            Rect(
                b.left + insets.left,
                b.top + insets.top,
                (b.right - insets.right).coerceAtLeast(b.left + targetSizePx),
                (b.bottom - insets.bottom).coerceAtLeast(b.top + targetSizePx)
            )
        } else {
            val dm = themedContext.resources.displayMetrics
            val statusBar = dpToPx(28)
            val navBar = dpToPx(48)
            Rect(0, statusBar, dm.widthPixels, (dm.heightPixels - navBar).coerceAtLeast(statusBar + targetSizePx))
        }
    }

    private fun setButtonEnabled(button: View, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.4f
    }

    private fun dpToPx(dp: Int): Int =
        (dp * themedContext.resources.displayMetrics.density).toInt()

    private fun updateLayoutSafe(view: View, params: WindowManager.LayoutParams) {
        if (view.isAttachedToWindow) {
            runCatching { windowManager.updateViewLayout(view, params) }
        }
    }

    private fun removeViewSafe(view: View?) {
        if (view != null && view.isAttachedToWindow) {
            runCatching { windowManager.removeView(view) }
        }
    }

    private data class TargetEntry(
        val view: View,
        val body: View,
        val pulse: View,
        val tvNumber: TextView,
        val tvDelay: TextView,
        val params: WindowManager.LayoutParams,
        var customDelayMs: Long?
    )

    companion object {
        private const val BASE_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        private const val PULSE_DURATION_MS = 110L
        private const val PULSE_MAX_DURATION_MS = 250L
        private const val PULSE_PRESS_SCALE = 0.86f
        private const val PULSE_RING_START_SCALE = 0.35f
        private const val PULSE_RING_END_SCALE = 0.96f
        private const val PULSE_RING_START_ALPHA = 0.85f
    }
}
