package com.autoclick

import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.TextViewCompat
import androidx.core.widget.doAfterTextChanged
import com.autoclick.databinding.ActivityMainBinding
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs
    private lateinit var presetButtons: List<Button>
    private lateinit var tapDurationButtons: List<Pair<Button, Long>>
    private lateinit var unitButtons: List<Pair<Button, TimeUnitOption>>
    private lateinit var stopModeButtons: List<Pair<Button, StopMode>>

    private var selectedUnit = TimeUnitOption.MS
    private var selectedStopDurationUnit = TimeUnitOption.SECONDS
    private var updatingUi = false
    private var activeToast: Toast? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = Prefs(this)
        AppCompatDelegate.setDefaultNightMode(
            if (prefs.isDarkTheme) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        presetButtons = listOf(
            binding.btnPreset20,
            binding.btnPreset25,
            binding.btnPreset50,
            binding.btnPreset75,
            binding.btnPreset100,
            binding.btnPreset150,
            binding.btnPreset300,
            binding.btnPreset500
        )
        tapDurationButtons = listOf(
            binding.btnTapDur20 to ClickRunner.TAP_DURATION_PRESETS_MS[0],
            binding.btnTapDur40 to ClickRunner.TAP_DURATION_PRESETS_MS[1],
            binding.btnTapDur60 to ClickRunner.TAP_DURATION_PRESETS_MS[2],
            binding.btnTapDur100 to ClickRunner.TAP_DURATION_PRESETS_MS[3]
        )
        unitButtons = listOf(
            binding.btnUnitMs to TimeUnitOption.MS,
            binding.btnUnitSec to TimeUnitOption.SECONDS,
            binding.btnUnitMin to TimeUnitOption.MINUTES
        )
        stopModeButtons = listOf(
            binding.btnStopManual to StopMode.MANUAL,
            binding.btnStopCycles to StopMode.CYCLES,
            binding.btnStopDuration to StopMode.DURATION
        )

        applySystemBarAppearance()
        applyResponsiveSizing()
        applySafeAreaInsets()
        bindControls()
        renderAll()
    }

    override fun onStart() {
        super.onStart()
        AutoClickService.onStateChanged = {
            runOnUiThread {
                renderServiceState()
                renderAll()
            }
        }
        renderServiceState()
        renderAll()
    }

    override fun onStop() {
        AutoClickService.onStateChanged = null
        super.onStop()
    }

    private fun applySystemBarAppearance() {
        val lightBars = !prefs.isDarkTheme
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = lightBars
            isAppearanceLightNavigationBars = lightBars
        }
    }

    private fun applyResponsiveSizing() {
        // Prevent text wrapping/clipping on compact 320dp phones and large system font scales.
        val compactButtons = presetButtons + tapDurationButtons.map { it.first } + listOf(
            binding.btnStopManual,
            binding.btnStopCycles,
            binding.btnStopDuration,
            binding.btnNewProfile,
            binding.btnEditProfile,
            binding.btnDeleteProfile
        )
        compactButtons.forEach { button ->
            button.maxLines = 1
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                button,
                10,
                13,
                1,
                TypedValue.COMPLEX_UNIT_SP
            )
        }
    }

    private fun applySafeAreaInsets() {
        val basePad = resources.getDimensionPixelSize(R.dimen.space_md)
        val density = resources.displayMetrics.density
        val maxContentPx = (540 * density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.contentContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val availableWidth = resources.displayMetrics.widthPixels - bars.left - bars.right
            val extraSidePad = ((availableWidth - maxContentPx) / 2).coerceAtLeast(0)
            view.setPadding(
                basePad + bars.left + extraSidePad,
                basePad + bars.top,
                basePad + bars.right + extraSidePad,
                basePad + bars.bottom
            )
            insets
        }
    }

    private fun bindControls() {
        binding.btnTopMenu.setOnClickListener { showTopMenu(it) }

        binding.btnOpenAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnNewProfile.setOnClickListener {
            if (!prefs.canCreateCustomTemplate()) {
                showToast(getString(R.string.toast_template_limit_reached, ClickRunner.MAX_CUSTOM_TEMPLATES))
                return@setOnClickListener
            }
            showTemplateDialog(editing = null)
        }
        binding.btnEditProfile.setOnClickListener {
            val active = prefs.activeProfile()
            if (active.id !in ClickRunner.BUILTIN_TEMPLATE_IDS) {
                showTemplateDialog(editing = active)
            }
        }
        binding.btnDeleteProfile.setOnClickListener { showDeleteTemplateDialog() }

        unitButtons.forEach { (btn, unit) ->
            btn.setOnClickListener {
                if (selectedUnit == unit) return@setOnClickListener
                selectedUnit = unit
                val converted = when (unit) {
                    TimeUnitOption.MS -> prefs.intervalMs.coerceIn(ClickRunner.MIN_INTERVAL_MS, 500L)
                    TimeUnitOption.SECONDS -> (prefs.intervalMs / 1_000L).coerceIn(1L, 59L)
                    TimeUnitOption.MINUTES -> (prefs.intervalMs / 60_000L).coerceIn(1L, 60L)
                }
                val validMs = ClickRunner.toMillis(converted, unit) ?: ClickRunner.DEFAULT_INTERVAL_MS
                applySpeed(validMs, keepUnit = true)
                notifySpeedNotice(validMs)
            }
        }

        binding.etSpeedMs.doAfterTextChanged { editable ->
            if (updatingUi) return@doAfterTextChanged
            val raw = editable?.toString().orEmpty()
            val parsed = ClickRunner.parseManualInterval(raw, selectedUnit)
            if (parsed != null) {
                applySpeed(parsed, updateEditText = false, updateSeekBar = true, keepUnit = true)
            } else {
                binding.tvSpeedError.visibility = if (raw.isBlank()) View.GONE else View.VISIBLE
                clearPresetHighlight()
            }
        }

        binding.etSpeedMs.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitManualSpeed()
                true
            } else {
                false
            }
        }

        binding.btnApplySpeed.setOnClickListener { commitManualSpeed() }

        binding.btnResetSpeed.setOnClickListener {
            selectedUnit = TimeUnitOption.MS
            applySpeed(ClickRunner.DEFAULT_INTERVAL_MS, keepUnit = true)
            hideKeyboard(binding.etSpeedMs)
            showToast(getString(R.string.toast_speed_reset))
        }

        binding.seekSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingUi) return
                val minVal = ClickRunner.seekBarMinValue(selectedUnit)
                val unitValue = minVal + progress.toLong()
                val ms = ClickRunner.toMillis(unitValue, selectedUnit) ?: return
                applySpeed(ms, updateSeekBar = false, keepUnit = true)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                notifySpeedNotice(prefs.intervalMs)
            }
        })

        presetButtons.forEachIndexed { index, btn ->
            btn.setOnClickListener {
                val values = ClickRunner.presetValuesForUnit(selectedUnit)
                val unitValue = values.getOrNull(index) ?: return@setOnClickListener
                val ms = ClickRunner.toMillis(unitValue, selectedUnit) ?: return@setOnClickListener
                applySpeed(ms, keepUnit = true)
                hideKeyboard(binding.etSpeedMs)
                notifySpeedNotice(ms)
            }
        }

        binding.etTapDurationMs.doAfterTextChanged { editable ->
            if (updatingUi) return@doAfterTextChanged
            val raw = editable?.toString().orEmpty()
            val parsed = ClickRunner.parseTapDuration(raw)
            if (parsed != null) {
                applyTapDuration(parsed, updateEditText = false)
            } else {
                binding.tvTapDurationError.visibility = if (raw.isBlank()) View.GONE else View.VISIBLE
                tapDurationButtons.highlightOption(-1L)
            }
        }

        binding.etTapDurationMs.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitManualTapDuration()
                true
            } else {
                false
            }
        }

        binding.btnApplyTapDuration.setOnClickListener { commitManualTapDuration() }

        binding.btnResetTapDuration.setOnClickListener {
            applyTapDuration(ClickRunner.DEFAULT_TAP_DURATION_MS)
            hideKeyboard(binding.etTapDurationMs)
            showToast(getString(R.string.toast_tap_duration_reset))
        }

        tapDurationButtons.forEach { (btn, durationMs) ->
            btn.setOnClickListener {
                applyTapDuration(durationMs)
                hideKeyboard(binding.etTapDurationMs)
            }
        }

        binding.btnTargetMinus.setOnClickListener { updateTargetCount(prefs.targetCount - 1) }
        binding.btnTargetPlus.setOnClickListener { updateTargetCount(prefs.targetCount + 1) }

        binding.btnResetPositions.setOnClickListener {
            prefs.clearPoints()
            renderTargetCount(prefs.targetCount)
            AutoClickService.instance?.resetPositions()
            showToast(getString(R.string.toast_positions_reset))
        }

        stopModeButtons.forEach { (btn, mode) ->
            btn.setOnClickListener { selectStopMode(mode) }
        }

        binding.btnStopUnitSec.setOnClickListener {
            selectedStopDurationUnit = TimeUnitOption.SECONDS
            commitStopLimitFromInput(defaultIfBlank = 30L)
        }
        binding.btnStopUnitMin.setOnClickListener {
            selectedStopDurationUnit = TimeUnitOption.MINUTES
            commitStopLimitFromInput(defaultIfBlank = 5L)
        }

        binding.etStopLimit.doAfterTextChanged { editable ->
            if (updatingUi) return@doAfterTextChanged
            val mode = prefs.stopCondition.mode
            if (mode == StopMode.MANUAL) return@doAfterTextChanged
            val raw = editable?.toString().orEmpty()
            val parsed = ClickRunner.parseStopLimit(raw, mode, selectedStopDurationUnit)
            if (parsed != null) {
                binding.tvStopLimitError.visibility = View.GONE
                prefs.stopCondition = StopCondition(mode, parsed)
                renderStopSummary(prefs.stopCondition)
            } else {
                binding.tvStopLimitError.visibility = if (raw.isBlank()) View.GONE else View.VISIBLE
            }
        }

        binding.etStopLimit.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitStopLimitFromInput(defaultIfBlank = null)
                hideKeyboard(binding.etStopLimit)
                true
            } else {
                false
            }
        }

        binding.btnToggleOverlay.setOnClickListener {
            val service = AutoClickService.instance
            if (service == null) {
                showToast(getString(R.string.toast_enable_accessibility))
                return@setOnClickListener
            }
            if (service.isOverlayVisible) {
                service.hideOverlay()
            } else {
                service.showOverlay()
                moveTaskToBack(true)
            }
        }
    }

    private fun showTopMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        val themeLabel = getString(
            if (prefs.isDarkTheme) R.string.menu_switch_light else R.string.menu_switch_dark
        )
        popup.menu.add(0, MENU_THEME, 0, themeLabel)
        popup.menu.add(0, MENU_GUIDE, 1, R.string.menu_unit_guide)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_THEME -> {
                    val nextDark = !prefs.isDarkTheme
                    prefs.isDarkTheme = nextDark
                    AutoClickService.instance?.applyTheme()
                    AppCompatDelegate.setDefaultNightMode(
                        if (nextDark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
                    )
                    true
                }

                MENU_GUIDE -> {
                    showUnitGuideDialog()
                    true
                }

                else -> false
            }
        }
        popup.show()
    }

    private fun showUnitGuideDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.guide_dialog_title)
            .setMessage(R.string.guide_dialog_body)
            .setPositiveButton(R.string.btn_close, null)
            .show()
    }

    /** Reuses one dialog for creating a new custom template and editing an existing one. */
    private fun showTemplateDialog(editing: ClickProfile?) {
        val view = layoutInflater.inflate(R.layout.dialog_create_template, null)
        val maxLen = ClickRunner.MAX_PRESET_NAME_LEN

        val etName = view.findViewById<EditText>(R.id.etTemplateName)
        val tvCounter = view.findViewById<TextView>(R.id.tvTemplateNameCounter)
        val etSpeed = view.findViewById<EditText>(R.id.etTemplateSpeed)
        val tvRate = view.findViewById<TextView>(R.id.tvTemplateSpeedRate)
        val etTapDuration = view.findViewById<EditText>(R.id.etTemplateTapDuration)
        val tvError = view.findViewById<TextView>(R.id.tvTemplateError)
        val btnMinus = view.findViewById<ImageButton>(R.id.btnDlgTargetMinus)
        val btnPlus = view.findViewById<ImageButton>(R.id.btnDlgTargetPlus)
        val tvCount = view.findViewById<TextView>(R.id.tvDlgTargetCount)
        val dlgUnits = listOf(
            view.findViewById<Button>(R.id.btnDlgUnitMs) to TimeUnitOption.MS,
            view.findViewById<Button>(R.id.btnDlgUnitSec) to TimeUnitOption.SECONDS,
            view.findViewById<Button>(R.id.btnDlgUnitMin) to TimeUnitOption.MINUTES
        )
        val dlgTapChips = listOf(
            view.findViewById<Button>(R.id.btnDlgTap20) to ClickRunner.TAP_DURATION_PRESETS_MS[0],
            view.findViewById<Button>(R.id.btnDlgTap40) to ClickRunner.TAP_DURATION_PRESETS_MS[1],
            view.findViewById<Button>(R.id.btnDlgTap60) to ClickRunner.TAP_DURATION_PRESETS_MS[2],
            view.findViewById<Button>(R.id.btnDlgTap100) to ClickRunner.TAP_DURATION_PRESETS_MS[3]
        )
        dlgTapChips.forEach { (btn, _) ->
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                btn,
                10,
                12,
                1,
                TypedValue.COMPLEX_UNIT_SP
            )
        }

        etName.filters = arrayOf(InputFilter.LengthFilter(maxLen))
        val initialName = editing?.name.orEmpty()
        etName.setText(initialName)
        etName.setSelection(initialName.length)
        tvCounter.text = getString(R.string.preset_name_counter_fmt, initialName.length, maxLen)
        etName.doAfterTextChanged { text ->
            tvCounter.text = getString(R.string.preset_name_counter_fmt, text?.length ?: 0, maxLen)
            tvError.visibility = View.GONE
        }

        val source = editing ?: prefs.activeProfile()
        var dlgUnit = ClickRunner.preferredUnitAndValue(source.intervalMs).second
        var dlgTargetCount = source.targetCount
        var updatingDialog = false

        fun updateRatePreview() {
            val parsedSpeed = ClickRunner.parseManualInterval(etSpeed.text.toString(), dlgUnit)
            val parsedTap = ClickRunner.parseTapDuration(etTapDuration.text.toString())
            if (parsedSpeed != null && parsedTap != null) {
                tvRate.text = formatSpeedRate(parsedSpeed, parsedTap)
            }
        }

        fun renderDlgCount() {
            tvCount.text = getString(R.string.target_count_fmt, dlgTargetCount)
            btnMinus.isEnabled = dlgTargetCount > ClickRunner.MIN_TARGETS
            btnMinus.alpha = if (btnMinus.isEnabled) 1f else 0.4f
            btnPlus.isEnabled = dlgTargetCount < ClickRunner.MAX_TARGETS
            btnPlus.alpha = if (btnPlus.isEnabled) 1f else 0.4f
        }

        fun setDlgSpeed(ms: Long, unit: TimeUnitOption) {
            dlgUnit = unit
            dlgUnits.highlightOption(unit)
            updatingDialog = true
            try {
                val shown = (ms / unit.factorMs).coerceAtLeast(1L).toString()
                etSpeed.setText(shown)
                etSpeed.setSelection(shown.length)
            } finally {
                updatingDialog = false
            }
            updateRatePreview()
            tvError.visibility = View.GONE
        }

        fun setDlgTapDuration(ms: Long) {
            val clamped = ClickRunner.clampTapDuration(ms)
            dlgTapChips.highlightOption(clamped)
            updatingDialog = true
            try {
                val shown = clamped.toString()
                etTapDuration.setText(shown)
                etTapDuration.setSelection(shown.length)
            } finally {
                updatingDialog = false
            }
            updateRatePreview()
            tvError.visibility = View.GONE
        }

        setDlgTapDuration(source.tapDurationMs)
        setDlgSpeed(source.intervalMs, dlgUnit)
        renderDlgCount()

        dlgUnits.forEach { (btn, unit) ->
            btn.setOnClickListener {
                if (dlgUnit == unit) return@setOnClickListener
                val currentValid = ClickRunner.parseManualInterval(etSpeed.text.toString(), dlgUnit)
                    ?: source.intervalMs
                val converted = when (unit) {
                    TimeUnitOption.MS -> currentValid.coerceIn(ClickRunner.MIN_INTERVAL_MS, 500L)
                    TimeUnitOption.SECONDS -> (currentValid / 1_000L).coerceIn(1L, 59L)
                    TimeUnitOption.MINUTES -> (currentValid / 60_000L).coerceIn(1L, 60L)
                }
                val validMs = ClickRunner.toMillis(converted, unit) ?: ClickRunner.DEFAULT_INTERVAL_MS
                setDlgSpeed(validMs, unit)
            }
        }

        etSpeed.doAfterTextChanged { editable ->
            if (updatingDialog) return@doAfterTextChanged
            val raw = editable?.toString().orEmpty()
            val parsed = ClickRunner.parseManualInterval(raw, dlgUnit)
            if (parsed != null) {
                updateRatePreview()
                tvError.visibility = View.GONE
            } else {
                tvError.setText(R.string.error_invalid_ms)
                tvError.visibility = if (raw.isBlank()) View.GONE else View.VISIBLE
            }
        }

        etTapDuration.doAfterTextChanged { editable ->
            if (updatingDialog) return@doAfterTextChanged
            val raw = editable?.toString().orEmpty()
            val parsed = ClickRunner.parseTapDuration(raw)
            if (parsed != null) {
                dlgTapChips.highlightOption(parsed)
                updateRatePreview()
                tvError.visibility = View.GONE
            } else {
                dlgTapChips.highlightOption(-1L)
                tvError.setText(R.string.error_invalid_tap_duration)
                tvError.visibility = if (raw.isBlank()) View.GONE else View.VISIBLE
            }
        }

        dlgTapChips.forEach { (btn, tapMs) ->
            btn.setOnClickListener { setDlgTapDuration(tapMs) }
        }

        btnMinus.setOnClickListener {
            dlgTargetCount = ClickRunner.clampTargetCount(dlgTargetCount - 1)
            renderDlgCount()
        }
        btnPlus.setOnClickListener {
            dlgTargetCount = ClickRunner.clampTargetCount(dlgTargetCount + 1)
            renderDlgCount()
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (editing == null) R.string.dialog_new_preset_title else R.string.dialog_edit_preset_title)
            .setView(view)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.btn_save, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = ClickRunner.sanitizePresetName(etName.text.toString())
                if (name.isEmpty()) {
                    tvError.setText(R.string.toast_preset_name_empty)
                    tvError.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                val ms = ClickRunner.parseManualInterval(etSpeed.text.toString(), dlgUnit)
                if (ms == null) {
                    tvError.setText(R.string.error_invalid_ms)
                    tvError.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                val tapMs = ClickRunner.parseTapDuration(etTapDuration.text.toString())
                if (tapMs == null) {
                    tvError.setText(R.string.error_invalid_tap_duration)
                    tvError.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                if (editing == null) {
                    val created = prefs.createCustomTemplate(name, ms, tapMs, dlgTargetCount)
                    if (created == null) {
                        tvError.text = getString(R.string.toast_template_limit_reached, ClickRunner.MAX_CUSTOM_TEMPLATES)
                        tvError.visibility = View.VISIBLE
                        return@setOnClickListener
                    }
                    renderAll()
                    AutoClickService.instance?.reloadActiveProfile()
                    showToast(getString(R.string.toast_preset_saved, created.name))
                } else {
                    val updated = prefs.updateCustomTemplate(editing.id, name, ms, tapMs, dlgTargetCount)
                    if (updated == null) return@setOnClickListener
                    renderAll()
                    AutoClickService.instance?.reloadActiveProfile()
                    showToast(getString(R.string.toast_preset_updated, updated.name))
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun showDeleteTemplateDialog() {
        val active = prefs.activeProfile()
        if (active.id in ClickRunner.BUILTIN_TEMPLATE_IDS) return

        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_delete_preset_title)
            .setMessage(getString(R.string.dialog_delete_preset_msg, active.name))
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.btn_delete) { _, _ ->
                prefs.deleteActiveCustomTemplate()
                renderAll()
                AutoClickService.instance?.reloadActiveProfile()
                showToast(getString(R.string.toast_preset_deleted, active.name))
            }
            .show()
    }

    private fun selectStopMode(mode: StopMode) {
        val next = when (mode) {
            StopMode.MANUAL -> StopCondition(StopMode.MANUAL, 0L)
            StopMode.CYCLES -> {
                val cur = prefs.stopCondition
                val limit = if (cur.mode == StopMode.CYCLES && cur.limit >= 1L) cur.limit else 100L
                StopCondition(StopMode.CYCLES, limit)
            }

            StopMode.DURATION -> {
                val cur = prefs.stopCondition
                val limit = if (cur.mode == StopMode.DURATION && cur.limit >= 1_000L) cur.limit else 300_000L
                StopCondition(StopMode.DURATION, limit)
            }
        }
        prefs.stopCondition = next
        renderStopCondition(next, updateInput = true)
    }

    private fun commitStopLimitFromInput(defaultIfBlank: Long?) {
        val mode = prefs.stopCondition.mode
        if (mode == StopMode.MANUAL) return
        val raw = binding.etStopLimit.text.toString().trim()
        val effectiveRaw = if (raw.isEmpty() && defaultIfBlank != null) defaultIfBlank.toString() else raw
        val parsed = ClickRunner.parseStopLimit(effectiveRaw, mode, selectedStopDurationUnit)
        if (parsed == null) {
            binding.tvStopLimitError.visibility = View.VISIBLE
            return
        }
        prefs.stopCondition = StopCondition(mode, parsed)
        renderStopCondition(prefs.stopCondition, updateInput = defaultIfBlank != null && raw.isEmpty())
    }

    private fun commitManualSpeed() {
        val parsed = ClickRunner.parseManualInterval(binding.etSpeedMs.text.toString(), selectedUnit)
        if (parsed == null) {
            binding.tvSpeedError.visibility = View.VISIBLE
            return
        }
        applySpeed(parsed, keepUnit = true)
        hideKeyboard(binding.etSpeedMs)
        notifySpeedNotice(parsed)
    }

    private fun applySpeed(
        ms: Long,
        updateEditText: Boolean = true,
        updateSeekBar: Boolean = true,
        keepUnit: Boolean = false
    ) {
        val clamped = ClickRunner.clampInterval(ms)
        prefs.intervalMs = clamped
        renderSpeedUi(clamped, updateEditText = updateEditText, updateSeekBar = updateSeekBar, keepUnit = keepUnit)
        AutoClickService.instance?.syncConfigFromMain()
    }

    private fun commitManualTapDuration() {
        val parsed = ClickRunner.parseTapDuration(binding.etTapDurationMs.text.toString())
        if (parsed == null) {
            binding.tvTapDurationError.visibility = View.VISIBLE
            return
        }
        applyTapDuration(parsed)
        hideKeyboard(binding.etTapDurationMs)
    }

    private fun applyTapDuration(ms: Long, updateEditText: Boolean = true) {
        val clamped = ClickRunner.clampTapDuration(ms)
        prefs.tapDurationMs = clamped
        renderTapDurationUi(clamped, updateEditText = updateEditText)
        binding.tvSpeedRate.text = formatSpeedRate(prefs.intervalMs, clamped)
    }

    private fun updateTargetCount(count: Int) {
        val clamped = ClickRunner.clampTargetCount(count)
        prefs.targetCount = clamped
        renderTargetCount(clamped)
        AutoClickService.instance?.syncConfigFromMain()
    }

    private fun renderAll() {
        renderProfiles()
        val profile = prefs.activeProfile()
        renderSpeedUi(profile.intervalMs, updateEditText = true, updateSeekBar = true, keepUnit = false)
        renderTapDurationUi(profile.tapDurationMs, updateEditText = true)
        renderTargetCount(profile.targetCount)
        renderStopCondition(profile.stopCondition, updateInput = true)
    }

    private fun renderProfiles() {
        val templates = prefs.loadSelectableTemplates()
        val active = prefs.activeProfile()
        val container = binding.containerProfileChips
        container.removeAllViews()

        val gap = resources.getDimensionPixelSize(R.dimen.space_sm)
        val minHeight = resources.getDimensionPixelSize(R.dimen.touch_min)
        val padH = resources.getDimensionPixelSize(R.dimen.space_sm)

        // Vertical 2-column grid: zero horizontal scroll, newest user templates appear at the very front.
        templates.chunked(2).forEachIndexed { rowIndex, rowItems ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val rowLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            if (rowIndex > 0) rowLp.topMargin = gap

            rowItems.forEachIndexed { colIndex, profile ->
                val selected = profile.id == active.id
                val chip = Button(this).apply {
                    text = profile.name
                    isAllCaps = false
                    maxLines = 1
                    setPadding(padH, 0, padH, 0)
                    TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                        this,
                        10,
                        14,
                        1,
                        TypedValue.COMPLEX_UNIT_SP
                    )
                    setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_btn_secondary)
                    setTextColor(
                        ContextCompat.getColor(
                            this@MainActivity,
                            if (selected) R.color.accent_start else R.color.text_primary
                        )
                    )
                    setOnClickListener {
                        if (selected && profile.id !in ClickRunner.BUILTIN_TEMPLATE_IDS) {
                            showTemplateDialog(editing = prefs.activeProfile())
                        } else {
                            prefs.selectTemplate(profile.id)
                            renderAll()
                            AutoClickService.instance?.reloadActiveProfile()
                        }
                    }
                }
                val lp = LinearLayout.LayoutParams(0, minHeight, 1f)
                if (colIndex > 0) lp.marginStart = gap
                row.addView(chip, lp)
            }
            container.addView(row, rowLp)
        }

        binding.tvActiveTemplateDesc.text = when (active.id) {
            ClickRunner.TEMPLATE_MS_ID -> getString(R.string.template_desc_ms)
            ClickRunner.TEMPLATE_SEC_ID -> getString(R.string.template_desc_sec)
            ClickRunner.TEMPLATE_MIN_ID -> getString(R.string.template_desc_min)
            else -> getString(R.string.template_desc_custom, active.name)
        }

        val customCount = prefs.customTemplateCount()
        val canCreate = customCount < ClickRunner.MAX_CUSTOM_TEMPLATES
        binding.btnNewProfile.isEnabled = canCreate
        binding.btnNewProfile.alpha = if (canCreate) 1f else 0.45f
        binding.btnNewProfile.text = if (canCreate) {
            getString(R.string.btn_create_template_count_fmt, customCount, ClickRunner.MAX_CUSTOM_TEMPLATES)
        } else {
            getString(R.string.btn_create_template_full, ClickRunner.MAX_CUSTOM_TEMPLATES)
        }

        val isSpeedEditable = !prefs.isActiveBuiltIn()
        binding.groupCustomTemplateActions.visibility = if (isSpeedEditable) View.VISIBLE else View.GONE
        applySpeedEditableState(isSpeedEditable)
    }

    private fun applySpeedEditableState(editable: Boolean) {
        // Click interval & tap duration are locked on built-in templates; target count & auto-stop remain editable.
        binding.tvLockedNotice.visibility = if (editable) View.GONE else View.VISIBLE
        val lockedControls = listOf<View>(
            binding.etSpeedMs,
            binding.btnApplySpeed,
            binding.btnResetSpeed,
            binding.seekSpeed,
            binding.etTapDurationMs,
            binding.btnApplyTapDuration,
            binding.btnResetTapDuration
        ) + unitButtons.map { it.first } + presetButtons + tapDurationButtons.map { it.first }

        val alpha = if (editable) 1f else 0.5f
        lockedControls.forEach { view ->
            view.isEnabled = editable
            view.alpha = alpha
        }
        if (!editable) {
            binding.etSpeedMs.clearFocus()
            binding.etTapDurationMs.clearFocus()
        }
    }

    private fun renderSpeedUi(
        ms: Long,
        updateEditText: Boolean,
        updateSeekBar: Boolean,
        keepUnit: Boolean
    ) {
        updatingUi = true
        try {
            val (displayVal, displayUnit) = if (keepUnit) {
                (ms / selectedUnit.factorMs).coerceAtLeast(1L) to selectedUnit
            } else {
                ClickRunner.preferredUnitAndValue(ms).also { selectedUnit = it.second }
            }
            unitButtons.highlightOption(selectedUnit)

            val minSlider = ClickRunner.seekBarMinValue(selectedUnit)
            val maxSlider = ClickRunner.seekBarMaxValue(selectedUnit)
            binding.seekSpeed.max = (maxSlider - minSlider).toInt()
            if (updateSeekBar) {
                binding.seekSpeed.progress = (displayVal - minSlider).toInt().coerceIn(0, binding.seekSpeed.max)
            }

            if (updateEditText) {
                val text = displayVal.toString()
                if (binding.etSpeedMs.text.toString() != text) {
                    binding.etSpeedMs.setText(text)
                    binding.etSpeedMs.setSelection(text.length)
                }
            }

            binding.tvSpeedError.visibility = View.GONE
            binding.tvSpeedValue.text = formatIntervalLabel(ms)
            binding.tvSpeedRate.text = formatSpeedRate(ms, prefs.tapDurationMs)
            binding.tvSpeedAdvice.bindSpeedAdvice(ms)
            renderUnitPresetButtons(displayUnit, ms)
        } finally {
            updatingUi = false
        }
    }

    private fun renderTapDurationUi(ms: Long, updateEditText: Boolean) {
        updatingUi = true
        try {
            if (updateEditText) {
                val text = ms.toString()
                if (binding.etTapDurationMs.text.toString() != text) {
                    binding.etTapDurationMs.setText(text)
                    binding.etTapDurationMs.setSelection(text.length)
                }
            }
            binding.tvTapDurationError.visibility = View.GONE
            binding.tvTapDurationValue.text = getString(R.string.speed_ms_fmt, ms)
            tapDurationButtons.highlightOption(ms)
            binding.tvTapDurationAdvice.bindTapDurationAdvice(ms)
        } finally {
            updatingUi = false
        }
    }

    private fun renderUnitPresetButtons(unit: TimeUnitOption, currentMs: Long) {
        val values = ClickRunner.presetValuesForUnit(unit)
        val pairs = presetButtons.mapIndexed { idx, btn ->
            val value = values[idx]
            btn.text = formatShortPresetLabel(value, unit)
            btn to (value * unit.factorMs)
        }
        pairs.highlightOption(currentMs)
    }

    private fun clearPresetHighlight() {
        presetButtons.map { it to -1L }.highlightOption(-2L)
    }

    private fun renderTargetCount(count: Int) {
        binding.tvTargetCount.text = getString(R.string.target_count_fmt, count)
        binding.btnTargetMinus.isEnabled = count > ClickRunner.MIN_TARGETS
        binding.btnTargetMinus.alpha = if (binding.btnTargetMinus.isEnabled) 1f else 0.4f
        binding.btnTargetPlus.isEnabled = count < ClickRunner.MAX_TARGETS
        binding.btnTargetPlus.alpha = if (binding.btnTargetPlus.isEnabled) 1f else 0.4f
    }

    private fun renderStopCondition(condition: StopCondition, updateInput: Boolean) {
        updatingUi = true
        try {
            stopModeButtons.highlightOption(condition.mode)
            val isManual = condition.mode == StopMode.MANUAL
            val isDuration = condition.mode == StopMode.DURATION
            binding.groupStopLimit.visibility = if (isManual) View.GONE else View.VISIBLE
            binding.btnStopUnitSec.visibility = if (isDuration) View.VISIBLE else View.GONE
            binding.btnStopUnitMin.visibility = if (isDuration) View.VISIBLE else View.GONE
            binding.tvStopLimitError.visibility = View.GONE

            if (isDuration) {
                if (updateInput && condition.limit >= 60_000L && condition.limit % 60_000L == 0L) {
                    selectedStopDurationUnit = TimeUnitOption.MINUTES
                } else if (updateInput) {
                    selectedStopDurationUnit = TimeUnitOption.SECONDS
                }
                listOf(
                    binding.btnStopUnitSec to TimeUnitOption.SECONDS,
                    binding.btnStopUnitMin to TimeUnitOption.MINUTES
                ).highlightOption(selectedStopDurationUnit)
            }

            if (updateInput && !isManual) {
                binding.etStopLimit.hint = getString(
                    if (isDuration) R.string.hint_stop_duration else R.string.hint_stop_cycles
                )
                val shown = when (condition.mode) {
                    StopMode.CYCLES -> condition.limit.coerceAtLeast(1L)
                    StopMode.DURATION -> {
                        val factor = if (selectedStopDurationUnit == TimeUnitOption.MINUTES) 60_000L else 1_000L
                        (condition.limit / factor).coerceAtLeast(1L)
                    }

                    StopMode.MANUAL -> 0L
                }
                val text = shown.toString()
                if (binding.etStopLimit.text.toString() != text) {
                    binding.etStopLimit.setText(text)
                    binding.etStopLimit.setSelection(text.length)
                }
            }
            renderStopSummary(condition)
        } finally {
            updatingUi = false
        }
    }

    private fun renderStopSummary(condition: StopCondition) {
        binding.tvStopSummary.text = when (condition.mode) {
            StopMode.MANUAL -> getString(R.string.stop_summary_manual)
            StopMode.CYCLES -> getString(R.string.stop_summary_cycles, condition.limit.coerceAtLeast(1L))
            StopMode.DURATION -> {
                if (condition.limit >= 60_000L && condition.limit % 60_000L == 0L) {
                    getString(R.string.stop_summary_duration_min, condition.limit / 60_000L)
                } else {
                    getString(R.string.stop_summary_duration_sec, (condition.limit / 1_000L).coerceAtLeast(1L))
                }
            }
        }
    }

    private fun renderServiceState() {
        val service = AutoClickService.instance
        val connected = service != null
        val overlayVisible = service?.isOverlayVisible == true

        val dotColor = ContextCompat.getColor(
            this,
            if (connected) R.color.accent_start else R.color.status_inactive
        )
        (binding.viewServiceDot.background.mutate() as? GradientDrawable)?.setColor(dotColor)

        binding.tvServiceStatus.setText(
            if (connected) R.string.status_service_on else R.string.status_service_off
        )
        binding.tvServiceStatus.setTextColor(dotColor)

        binding.btnToggleOverlay.isEnabled = connected
        binding.btnToggleOverlay.alpha = if (connected) 1f else 0.45f
        binding.btnToggleOverlay.setText(
            if (overlayVisible) R.string.btn_hide_overlay else R.string.btn_show_overlay
        )
        binding.btnToggleOverlay.setBackgroundResource(
            if (overlayVisible) R.drawable.bg_btn_danger else R.drawable.bg_btn_start
        )
        binding.btnToggleOverlay.setTextColor(
            ContextCompat.getColor(
                this,
                if (overlayVisible) R.color.on_danger_stop else R.color.on_accent_start
            )
        )
    }

    private fun hideKeyboard(target: View) {
        target.clearFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(target.windowToken, 0)
    }

    private fun notifySpeedNotice(ms: Long) {
        val message = speedNoticeMessage(ms) ?: return
        showToast(message)
    }

    private fun showToast(message: String) {
        activeToast?.cancel()
        activeToast = Toast.makeText(this, message, Toast.LENGTH_SHORT).also { it.show() }
    }

    companion object {
        private const val MENU_THEME = 1
        private const val MENU_GUIDE = 2
    }
}

internal fun formatShortPresetLabel(value: Long, unit: TimeUnitOption): String = when (unit) {
    TimeUnitOption.MS -> "$value ms"
    TimeUnitOption.SECONDS -> "$value detik"
    TimeUnitOption.MINUTES -> "$value menit"
}

internal fun Context.formatIntervalLabel(ms: Long): String {
    val (value, unit) = ClickRunner.preferredUnitAndValue(ms)
    return when (unit) {
        TimeUnitOption.MS -> getString(R.string.speed_ms_fmt, value)
        TimeUnitOption.SECONDS -> getString(R.string.speed_sec_fmt, value)
        TimeUnitOption.MINUTES -> getString(R.string.speed_min_fmt, value)
    }
}

internal fun Context.formatCompactBadge(ms: Long): String {
    val (value, unit) = ClickRunner.preferredUnitAndValue(ms)
    return when (unit) {
        TimeUnitOption.MS -> "$value\nms"
        TimeUnitOption.SECONDS -> "$value\ndetik"
        TimeUnitOption.MINUTES -> "$value\nmenit"
    }
}

internal fun Context.formatSpeedRate(
    ms: Long,
    tapDurationMs: Long = ClickRunner.DEFAULT_TAP_DURATION_MS
): String {
    val clampedMs = ClickRunner.clampInterval(ms)
    val clampedTap = ClickRunner.clampTapDuration(tapDurationMs)
    val cps = ClickRunner.estimatedClicksPerSecond(clampedMs, clampedTap)
    return when {
        cps >= 10.0 -> getString(R.string.speed_rate_int_fmt, cps.roundToInt())
        cps >= 1.0 -> getString(R.string.speed_rate_dec_fmt, cps)
        clampedMs >= 60_000L -> {
            if (clampedMs % 60_000L == 0L) getString(R.string.speed_rate_every_min_int_fmt, clampedMs / 60_000L)
            else getString(R.string.speed_rate_every_min_dec_fmt, clampedMs / 60_000.0)
        }

        clampedMs >= 1_000L -> {
            if (clampedMs % 1_000L == 0L) getString(R.string.speed_rate_every_sec_int_fmt, clampedMs / 1_000L)
            else getString(R.string.speed_rate_every_sec_dec_fmt, clampedMs / 1_000.0)
        }

        else -> {
            val totalMs = clampedMs + clampedTap
            getString(R.string.speed_rate_every_sec_dec_fmt, totalMs / 1_000.0)
        }
    }
}

internal fun Context.speedNoticeMessage(ms: Long): String? = when (ClickRunner.speedTier(ms)) {
    SpeedTier.EXTREME_FAST -> getString(R.string.toast_warn_fast, formatIntervalLabel(ms))
    SpeedTier.SLOW_MS -> getString(R.string.toast_warn_slow_ms, formatIntervalLabel(ms))
    SpeedTier.SECONDS_MODE -> getString(R.string.toast_info_seconds, formatIntervalLabel(ms))
    SpeedTier.MINUTES_MODE -> getString(R.string.toast_info_minutes, formatIntervalLabel(ms))
    SpeedTier.OPTIMAL_MS, SpeedTier.MODERATE_MS -> null
}

internal fun TextView.bindSpeedAdvice(ms: Long) {
    val density = resources.displayMetrics.density
    val padH = (12 * density).toInt()
    val padV = (10 * density).toInt()
    when (ClickRunner.speedTier(ms)) {
        SpeedTier.EXTREME_FAST -> {
            setText(R.string.advice_extreme_fast)
            setTextColor(ContextCompat.getColor(context, R.color.status_warning))
            setBackgroundResource(R.drawable.bg_warning_box)
            setPadding(padH, padV, padH, padV)
        }

        SpeedTier.OPTIMAL_MS -> {
            setText(R.string.advice_optimal_ms)
            setTextColor(ContextCompat.getColor(context, R.color.accent_start))
            background = null
            setPadding(0, padV / 2, 0, padV / 2)
        }

        SpeedTier.MODERATE_MS -> {
            setText(R.string.advice_moderate_ms)
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            background = null
            setPadding(0, padV / 2, 0, padV / 2)
        }

        SpeedTier.SLOW_MS -> {
            setText(R.string.advice_slow_ms)
            setTextColor(ContextCompat.getColor(context, R.color.status_warning))
            setBackgroundResource(R.drawable.bg_warning_box)
            setPadding(padH, padV, padH, padV)
        }

        SpeedTier.SECONDS_MODE -> {
            setText(R.string.advice_seconds_mode)
            setTextColor(ContextCompat.getColor(context, R.color.status_info))
            setBackgroundResource(R.drawable.bg_info_box)
            setPadding(padH, padV, padH, padV)
        }

        SpeedTier.MINUTES_MODE -> {
            setText(R.string.advice_minutes_mode)
            setTextColor(ContextCompat.getColor(context, R.color.status_info))
            setBackgroundResource(R.drawable.bg_info_box)
            setPadding(padH, padV, padH, padV)
        }
    }
}

internal fun TextView.bindTapDurationAdvice(ms: Long) {
    val density = resources.displayMetrics.density
    val padH = (12 * density).toInt()
    val padV = (10 * density).toInt()
    when (ClickRunner.tapDurationTier(ms)) {
        TapDurationTier.BRIEF -> {
            setText(R.string.advice_tap_brief)
            setTextColor(ContextCompat.getColor(context, R.color.status_warning))
            setBackgroundResource(R.drawable.bg_warning_box)
            setPadding(padH, padV, padH, padV)
        }

        TapDurationTier.RECOMMENDED -> {
            setText(R.string.advice_tap_recommended)
            setTextColor(ContextCompat.getColor(context, R.color.accent_start))
            background = null
            setPadding(0, padV / 2, 0, padV / 2)
        }

        TapDurationTier.FIRM -> {
            setText(R.string.advice_tap_firm)
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            background = null
            setPadding(0, padV / 2, 0, padV / 2)
        }

        TapDurationTier.LONG_PRESS -> {
            setText(R.string.advice_tap_long_press)
            setTextColor(ContextCompat.getColor(context, R.color.status_info))
            setBackgroundResource(R.drawable.bg_info_box)
            setPadding(padH, padV, padH, padV)
        }
    }
}

internal fun <T> List<Pair<Button, T>>.highlightOption(selectedValue: T) {
    forEach { (button, value) ->
        val selected = value == selectedValue
        button.setBackgroundResource(
            if (selected) R.drawable.bg_chip_selected else R.drawable.bg_btn_secondary
        )
        button.setTextColor(
            ContextCompat.getColor(
                button.context,
                if (selected) R.color.accent_start else R.color.text_primary
            )
        )
    }
}
