package com.autoclick

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class ClickPoint(
    val x: Int,
    val y: Int,
    val delayMs: Long? = null
)

enum class TimeUnitOption(val factorMs: Long) {
    MS(1L),
    SECONDS(1_000L),
    MINUTES(60_000L)
}

enum class StopMode {
    MANUAL,
    CYCLES,
    DURATION
}

data class StopCondition(
    val mode: StopMode = StopMode.MANUAL,
    /** For CYCLES: max tap count (>= 1). For DURATION: max duration in ms (>= 1000). */
    val limit: Long = 0L
)

data class ClickProfile(
    val id: String,
    val name: String,
    val intervalMs: Long = ClickRunner.DEFAULT_INTERVAL_MS,
    val targetCount: Int = ClickRunner.MIN_TARGETS,
    val points: List<ClickPoint> = emptyList(),
    val stopCondition: StopCondition = StopCondition(),
    val tapDurationMs: Long = ClickRunner.DEFAULT_TAP_DURATION_MS,
    val startWithOnlyFirst: Boolean = false
)

enum class TapDurationTier {
    BRIEF,       // 20..24 ms
    RECOMMENDED, // 25..60 ms
    FIRM,        // 61..299 ms
    LONG_PRESS   // 300..500 ms
}

enum class SpeedTier {
    EXTREME_FAST, // 20..24 ms
    OPTIMAL_MS,   // 25..75 ms
    MODERATE_MS,  // 76..299 ms
    SLOW_MS,      // 300..999 ms
    SECONDS_MODE, // 1..59 detik (1_000..59_999 ms)
    MINUTES_MODE  // >= 1 menit (>= 60_000 ms)
}

enum class RunPhase {
    ALL,         // Cycle through all targets 1..N
    ONLY_FIRST,  // Tap only target 1 (safe while waiting for restock)
    FROM_SECOND  // Tap targets 2..N (instant handoff once popup/checkout opens)
}

/**
 * Pure Kotlin sequential auto-click engine.
 * Free of Android framework classes so timing, units, per-target delays, and auto-stop stay JVM unit-testable.
 */
class ClickRunner(
    private val scope: CoroutineScope,
    private val dispatchTap: suspend (ClickPoint) -> Boolean,
    private val onRunningChanged: (Boolean) -> Unit = {},
    private val onAutoStopped: () -> Unit = {},
    private val onTargetTapped: (Int) -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private var job: Job? = null

    val isRunning: Boolean
        get() = job?.isActive == true

    fun start(
        targetsProvider: () -> List<ClickPoint>,
        intervalProvider: () -> Long,
        stopConditionProvider: () -> StopCondition = { StopCondition() },
        phaseProvider: () -> RunPhase = { RunPhase.ALL },
        initialDelayMs: Long = 0L
    ) {
        if (isRunning) return
        if (targetsProvider().isEmpty()) return

        job = scope.launch {
            onRunningChanged(true)
            var autoStopped = false
            try {
                if (initialDelayMs > 0L) delay(initialDelayMs)
                val startedAtMs = clockMs()
                var completedTaps = 0L
                var index = 0
                var lastPhase = phaseProvider()

                while (isActive) {
                    val stopCond = stopConditionProvider()
                    if (isDurationReached(stopCond, startedAtMs)) {
                        autoStopped = true
                        break
                    }

                    val currentPhase = phaseProvider()
                    if (currentPhase != lastPhase) {
                        lastPhase = currentPhase
                        index = 0
                    }
                    val allTargets = targetsProvider()
                    val targets = selectTargetsForPhase(allTargets, currentPhase)
                    if (targets.isEmpty()) break
                    val localIndex = index % targets.size
                    val point = targets[localIndex]
                    val originalIndex = if (allTargets.size > 1 && currentPhase == RunPhase.FROM_SECOND) {
                        localIndex + 1
                    } else {
                        localIndex
                    }
                    index = (localIndex + 1) % targets.size

                    onTargetTapped(originalIndex)
                    dispatchTap(point)
                    completedTaps++

                    val latestStop = stopConditionProvider()
                    if (latestStop.mode == StopMode.CYCLES &&
                        latestStop.limit > 0L &&
                        completedTaps >= latestStop.limit
                    ) {
                        autoStopped = true
                        break
                    }
                    if (isDurationReached(latestStop, startedAtMs)) {
                        autoStopped = true
                        break
                    }

                    val stepDelay = clampInterval(point.delayMs ?: intervalProvider())
                    if (latestStop.mode == StopMode.DURATION && latestStop.limit > 0L) {
                        val remaining = latestStop.limit - (clockMs() - startedAtMs)
                        if (remaining <= 0L) {
                            autoStopped = true
                            break
                        }
                        delay(minOf(stepDelay, remaining))
                    } else {
                        delay(stepDelay)
                    }
                }
            } finally {
                onRunningChanged(false)
                if (autoStopped) onAutoStopped()
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private fun isDurationReached(condition: StopCondition, startedAtMs: Long): Boolean =
        condition.mode == StopMode.DURATION &&
            condition.limit > 0L &&
            (clockMs() - startedAtMs) >= condition.limit

    companion object {
        // 20ms floor prevents Android GestureDescription queue overflow on 60Hz/120Hz displays.
        const val MIN_INTERVAL_MS = 20L
        const val MAX_INTERVAL_MS = 3_600_000L // 60 minutes
        const val DEFAULT_INTERVAL_MS = 25L
        const val MIN_TAP_DURATION_MS = 20L
        const val MAX_TAP_DURATION_MS = 500L
        const val DEFAULT_TAP_DURATION_MS = 40L
        val TAP_DURATION_PRESETS_MS = longArrayOf(20L, 40L, 60L, 100L)
        const val MIN_TARGETS = 1
        const val MAX_TARGETS = 10
        const val MIN_STOP_CYCLES = 1L
        const val MAX_STOP_CYCLES = 100_000L
        const val MIN_STOP_DURATION_MS = 1_000L
        const val MAX_STOP_DURATION_MS = 86_400_000L // 24 hours
        const val MAX_PRESET_NAME_LEN = 25
        const val MAX_CUSTOM_TEMPLATES = 5
        const val UNSET_COORD = -1

        fun sanitizePresetName(raw: String): String =
            raw.trim().replace(Regex("\\s+"), " ").take(MAX_PRESET_NAME_LEN)

        const val TEMPLATE_MS_ID = "template_fast_ms"
        const val TEMPLATE_SEC_ID = "template_relaxed_sec"
        const val TEMPLATE_MIN_ID = "template_periodic_min"

        val BUILTIN_TEMPLATE_IDS = setOf(TEMPLATE_MS_ID, TEMPLATE_SEC_ID, TEMPLATE_MIN_ID)

        fun builtInTemplates(): List<ClickProfile> = listOf(
            templateFastMs(),
            templateRelaxedSeconds(),
            templatePeriodicMinutes()
        )

        fun builtInTemplateById(id: String): ClickProfile? = when (id) {
            TEMPLATE_MS_ID -> templateFastMs()
            TEMPLATE_SEC_ID -> templateRelaxedSeconds()
            TEMPLATE_MIN_ID -> templatePeriodicMinutes()
            else -> null
        }

        /** Enforces canonical speed, tap duration, and per-target delays on built-in templates. */
        fun enforceBuiltInLocks(profile: ClickProfile): ClickProfile {
            val canonical = builtInTemplateById(profile.id) ?: return profile
            val lockedPoints = profile.points.mapIndexed { idx, pt ->
                pt.copy(delayMs = canonical.points.getOrNull(idx)?.delayMs)
            }
            return profile.copy(
                name = canonical.name,
                intervalMs = canonical.intervalMs,
                points = lockedPoints,
                tapDurationMs = canonical.tapDurationMs
            )
        }

        /** Builds a new custom template; strips per-target delays unless saving an explicit overlay layout. */
        fun buildNewCustomTemplate(
            id: String,
            name: String,
            intervalMs: Long,
            tapDurationMs: Long,
            targetCount: Int,
            source: ClickProfile,
            pointsOverride: List<ClickPoint>? = null,
            preserveCustomDelays: Boolean = false,
            startWithOnlyFirst: Boolean = source.startWithOnlyFirst
        ): ClickProfile {
            val cleanName = sanitizePresetName(name).ifEmpty { "Template Saya" }
            val clampedCount = clampTargetCount(targetCount)
            val basePoints = (pointsOverride ?: source.points).take(clampedCount)
            val finalPoints = if (preserveCustomDelays) {
                basePoints.map { pt -> pt.copy(delayMs = pt.delayMs?.let(::clampInterval)) }
            } else {
                basePoints.map { it.copy(delayMs = null) }
            }
            return ClickProfile(
                id = id,
                name = cleanName,
                intervalMs = clampInterval(intervalMs),
                targetCount = clampedCount,
                points = finalPoints,
                stopCondition = source.stopCondition,
                tapDurationMs = clampTapDuration(tapDurationMs),
                startWithOnlyFirst = startWithOnlyFirst
            )
        }

        /** Universal fast-yet-safe checkout template (ms): 25 ms global, 40 ms tap, 3 targets (25/35/30 ms), 5-min stop. */
        fun templateFastMs(): ClickProfile = ClickProfile(
            id = TEMPLATE_MS_ID,
            name = "Cepat & Aman (ms)",
            intervalMs = DEFAULT_INTERVAL_MS,
            targetCount = 3,
            points = listOf(
                ClickPoint(UNSET_COORD, UNSET_COORD, delayMs = null),
                ClickPoint(UNSET_COORD, UNSET_COORD, delayMs = 35L),
                ClickPoint(UNSET_COORD, UNSET_COORD, delayMs = 30L)
            ),
            stopCondition = StopCondition(StopMode.DURATION, 300_000L), // 5 minutes
            tapDurationMs = DEFAULT_TAP_DURATION_MS
        )

        /** Relaxed seconds template: 2s global, 40 ms tap, 2 targets (2s, 3s), 5-min stop. */
        fun templateRelaxedSeconds(): ClickProfile = ClickProfile(
            id = TEMPLATE_SEC_ID,
            name = "Santai (Detik)",
            intervalMs = 2_000L,
            targetCount = 2,
            points = listOf(
                ClickPoint(UNSET_COORD, UNSET_COORD, delayMs = null),
                ClickPoint(UNSET_COORD, UNSET_COORD, delayMs = 3_000L)
            ),
            stopCondition = StopCondition(StopMode.DURATION, 300_000L), // 5 minutes
            tapDurationMs = DEFAULT_TAP_DURATION_MS
        )

        /** Periodic long-interval template (minutes): 1 min global, 40 ms tap, 1 target, manual stop. */
        fun templatePeriodicMinutes(): ClickProfile = ClickProfile(
            id = TEMPLATE_MIN_ID,
            name = "Berkala (Menit)",
            intervalMs = 60_000L,
            targetCount = 1,
            points = listOf(ClickPoint(UNSET_COORD, UNSET_COORD, delayMs = null)),
            stopCondition = StopCondition(StopMode.MANUAL, 0L),
            tapDurationMs = DEFAULT_TAP_DURATION_MS
        )

        /** 8 quick presets adapted per selected time unit (values in that unit, not ms). */
        fun presetValuesForUnit(unit: TimeUnitOption): LongArray = when (unit) {
            TimeUnitOption.MS -> longArrayOf(20L, 25L, 50L, 75L, 100L, 150L, 300L, 500L)
            TimeUnitOption.SECONDS -> longArrayOf(1L, 2L, 3L, 5L, 10L, 15L, 30L, 45L)
            TimeUnitOption.MINUTES -> longArrayOf(1L, 2L, 3L, 5L, 10L, 15L, 30L, 60L)
        }

        fun seekBarMinValue(unit: TimeUnitOption): Long = when (unit) {
            TimeUnitOption.MS -> MIN_INTERVAL_MS
            TimeUnitOption.SECONDS -> 1L
            TimeUnitOption.MINUTES -> 1L
        }

        fun seekBarMaxValue(unit: TimeUnitOption): Long = when (unit) {
            TimeUnitOption.MS -> 500L
            TimeUnitOption.SECONDS -> 59L
            TimeUnitOption.MINUTES -> 60L
        }

        fun clampInterval(ms: Long): Long = ms.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)

        fun clampTapDuration(ms: Long): Long = ms.coerceIn(MIN_TAP_DURATION_MS, MAX_TAP_DURATION_MS)

        fun parseTapDuration(raw: String): Long? {
            val value = raw.trim().toLongOrNull() ?: return null
            return if (value in MIN_TAP_DURATION_MS..MAX_TAP_DURATION_MS) value else null
        }

        fun tapDurationTier(ms: Long): TapDurationTier {
            val clamped = clampTapDuration(ms)
            return when {
                clamped < 25L -> TapDurationTier.BRIEF
                clamped <= 60L -> TapDurationTier.RECOMMENDED
                clamped < 300L -> TapDurationTier.FIRM
                else -> TapDurationTier.LONG_PRESS
            }
        }

        fun clampTargetCount(count: Int): Int = count.coerceIn(MIN_TARGETS, MAX_TARGETS)

        fun selectTargetsForPhase(allTargets: List<ClickPoint>, phase: RunPhase): List<ClickPoint> {
            if (allTargets.size <= 1) return allTargets
            return when (phase) {
                RunPhase.ALL -> allTargets
                RunPhase.ONLY_FIRST -> listOf(allTargets.first())
                RunPhase.FROM_SECOND -> allTargets.drop(1)
            }
        }

        fun toMillis(value: Long, unit: TimeUnitOption): Long? {
            if (value <= 0L) return null
            if (value > MAX_INTERVAL_MS / unit.factorMs) return null
            val ms = value * unit.factorMs
            return if (ms in MIN_INTERVAL_MS..MAX_INTERVAL_MS) ms else null
        }

        fun parseManualInterval(raw: String, unit: TimeUnitOption = TimeUnitOption.MS): Long? {
            val value = raw.trim().toLongOrNull() ?: return null
            return toMillis(value, unit)
        }

        fun parseStopLimit(
            raw: String,
            mode: StopMode,
            durationUnit: TimeUnitOption = TimeUnitOption.SECONDS
        ): Long? {
            val value = raw.trim().toLongOrNull() ?: return null
            if (value <= 0L) return null
            return when (mode) {
                StopMode.MANUAL -> 0L
                StopMode.CYCLES -> if (value in MIN_STOP_CYCLES..MAX_STOP_CYCLES) value else null
                StopMode.DURATION -> {
                    val factor = if (durationUnit == TimeUnitOption.MINUTES) 60_000L else 1_000L
                    if (value > MAX_STOP_DURATION_MS / factor) return null
                    val ms = value * factor
                    if (ms in MIN_STOP_DURATION_MS..MAX_STOP_DURATION_MS) ms else null
                }
            }
        }

        fun preferredUnitAndValue(ms: Long): Pair<Long, TimeUnitOption> {
            val clamped = clampInterval(ms)
            return when {
                clamped >= 60_000L && clamped % 60_000L == 0L -> (clamped / 60_000L) to TimeUnitOption.MINUTES
                clamped >= 1_000L && clamped % 1_000L == 0L -> (clamped / 1_000L) to TimeUnitOption.SECONDS
                else -> clamped to TimeUnitOption.MS
            }
        }

        fun speedTier(ms: Long): SpeedTier {
            val clamped = clampInterval(ms)
            return when {
                clamped < 25L -> SpeedTier.EXTREME_FAST
                clamped <= 75L -> SpeedTier.OPTIMAL_MS
                clamped < 300L -> SpeedTier.MODERATE_MS
                clamped < 1_000L -> SpeedTier.SLOW_MS
                clamped < 60_000L -> SpeedTier.SECONDS_MODE
                else -> SpeedTier.MINUTES_MODE
            }
        }

        fun estimatedClicksPerSecond(
            intervalMs: Long,
            tapDurationMs: Long = DEFAULT_TAP_DURATION_MS
        ): Double =
            1000.0 / (clampInterval(intervalMs) + clampTapDuration(tapDurationMs))
    }
}
