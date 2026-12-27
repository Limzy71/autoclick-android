package com.autoclick

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ClickRunnerTest {

    @Test
    fun defaultsAndClamping_enforceHardwareSafeBounds() {
        assertEquals(25L, ClickRunner.DEFAULT_INTERVAL_MS)
        assertEquals(ClickRunner.MIN_INTERVAL_MS, ClickRunner.clampInterval(0L))
        assertEquals(ClickRunner.MIN_INTERVAL_MS, ClickRunner.clampInterval(5L))
        assertEquals(75L, ClickRunner.clampInterval(75L))
        assertEquals(ClickRunner.MAX_INTERVAL_MS, ClickRunner.clampInterval(99_999_999L))
    }

    @Test
    fun parseManualInterval_handlesMsSecondsAndMinutes() {
        assertNull(ClickRunner.parseManualInterval("", TimeUnitOption.MS))
        assertNull(ClickRunner.parseManualInterval("19", TimeUnitOption.MS))
        assertEquals(20L, ClickRunner.parseManualInterval("20", TimeUnitOption.MS))
        assertEquals(5_000L, ClickRunner.parseManualInterval("5", TimeUnitOption.SECONDS))
        assertEquals(120_000L, ClickRunner.parseManualInterval("2", TimeUnitOption.MINUTES))
        assertEquals(3_600_000L, ClickRunner.parseManualInterval("60", TimeUnitOption.MINUTES))
        assertNull(ClickRunner.parseManualInterval("61", TimeUnitOption.MINUTES))
    }

    @Test
    fun preferredUnitAndValue_selectsCleanestUnit() {
        assertEquals(25L to TimeUnitOption.MS, ClickRunner.preferredUnitAndValue(25L))
        assertEquals(1_500L to TimeUnitOption.MS, ClickRunner.preferredUnitAndValue(1_500L))
        assertEquals(5L to TimeUnitOption.SECONDS, ClickRunner.preferredUnitAndValue(5_000L))
        assertEquals(2L to TimeUnitOption.MINUTES, ClickRunner.preferredUnitAndValue(120_000L))
    }

    @Test
    fun parseStopLimit_validatesCyclesAndDuration() {
        assertNull(ClickRunner.parseStopLimit("0", StopMode.CYCLES))
        assertEquals(100L, ClickRunner.parseStopLimit("100", StopMode.CYCLES))
        assertEquals(30_000L, ClickRunner.parseStopLimit("30", StopMode.DURATION, TimeUnitOption.SECONDS))
        assertEquals(300_000L, ClickRunner.parseStopLimit("5", StopMode.DURATION, TimeUnitOption.MINUTES))
        assertNull(ClickRunner.parseStopLimit("-5", StopMode.DURATION, TimeUnitOption.SECONDS))
    }

    @Test
    fun speedTier_matchesMsSecondsAndMinutesContexts() {
        assertEquals(SpeedTier.EXTREME_FAST, ClickRunner.speedTier(20L))
        assertEquals(SpeedTier.OPTIMAL_MS, ClickRunner.speedTier(25L))
        assertEquals(SpeedTier.OPTIMAL_MS, ClickRunner.speedTier(75L))
        assertEquals(SpeedTier.MODERATE_MS, ClickRunner.speedTier(150L))
        assertEquals(SpeedTier.SLOW_MS, ClickRunner.speedTier(300L))
        assertEquals(SpeedTier.SLOW_MS, ClickRunner.speedTier(500L))
        assertEquals(SpeedTier.SECONDS_MODE, ClickRunner.speedTier(1_000L))
        assertEquals(SpeedTier.SECONDS_MODE, ClickRunner.speedTier(40_000L))
        assertEquals(SpeedTier.MINUTES_MODE, ClickRunner.speedTier(60_000L))
    }

    @Test
    fun presetValuesAndSeekBar_areValidForEveryUnit() {
        TimeUnitOption.entries.forEach { unit ->
            val presets = ClickRunner.presetValuesForUnit(unit)
            assertEquals(8, presets.size)
            presets.forEach { value ->
                assertTrue(ClickRunner.toMillis(value, unit) != null)
            }
            assertTrue(ClickRunner.seekBarMinValue(unit) < ClickRunner.seekBarMaxValue(unit))
        }
    }

    @Test
    fun builtInTemplates_coverMsSecondsAndMinutesWithSafeCalibration() {
        val templates = ClickRunner.builtInTemplates()
        assertEquals(3, templates.size)

        val fastMs = ClickRunner.templateFastMs()
        assertEquals(25L, fastMs.intervalMs)
        assertEquals(40L, fastMs.tapDurationMs)
        assertEquals(SpeedTier.OPTIMAL_MS, ClickRunner.speedTier(fastMs.intervalMs))
        assertEquals(3, fastMs.targetCount)
        assertEquals(listOf(null, 35L, 30L), fastMs.points.map { it.delayMs })
        assertEquals(StopCondition(StopMode.DURATION, 300_000L), fastMs.stopCondition)

        val relaxedSec = ClickRunner.templateRelaxedSeconds()
        assertEquals(2_000L, relaxedSec.intervalMs)
        assertEquals(40L, relaxedSec.tapDurationMs)
        assertEquals(SpeedTier.SECONDS_MODE, ClickRunner.speedTier(relaxedSec.intervalMs))
        assertEquals(2, relaxedSec.targetCount)

        val periodicMin = ClickRunner.templatePeriodicMinutes()
        assertEquals(60_000L, periodicMin.intervalMs)
        assertEquals(40L, periodicMin.tapDurationMs)
        assertEquals(SpeedTier.MINUTES_MODE, ClickRunner.speedTier(periodicMin.intervalMs))
        assertEquals(StopMode.MANUAL, periodicMin.stopCondition.mode)
    }

    @Test
    fun estimatedClicksPerSecond_accountsForTapDuration() {
        assertEquals(25.0, ClickRunner.estimatedClicksPerSecond(20L, 20L), 0.01)
        assertEquals(15.38, ClickRunner.estimatedClicksPerSecond(25L, 40L), 0.05)
        assertEquals(10.0, ClickRunner.estimatedClicksPerSecond(50L, 50L), 0.01)
        assertEquals(1.0, ClickRunner.estimatedClicksPerSecond(500L, 500L), 0.01)
    }

    @Test
    fun tapDuration_validatesClampsAndMapsTiers() {
        assertEquals(20L, ClickRunner.MIN_TAP_DURATION_MS)
        assertEquals(500L, ClickRunner.MAX_TAP_DURATION_MS)
        assertEquals(40L, ClickRunner.DEFAULT_TAP_DURATION_MS)
        assertEquals(listOf(20L, 40L, 60L, 100L), ClickRunner.TAP_DURATION_PRESETS_MS.toList())
        assertEquals(20L, ClickRunner.clampTapDuration(5L))
        assertEquals(500L, ClickRunner.clampTapDuration(9_999L))
        assertNull(ClickRunner.parseTapDuration(""))
        assertNull(ClickRunner.parseTapDuration("19"))
        assertNull(ClickRunner.parseTapDuration("501"))
        assertEquals(20L, ClickRunner.parseTapDuration("20"))
        assertEquals(45L, ClickRunner.parseTapDuration("45"))
        assertEquals(500L, ClickRunner.parseTapDuration("500"))
        assertEquals(TapDurationTier.BRIEF, ClickRunner.tapDurationTier(20L))
        assertEquals(TapDurationTier.RECOMMENDED, ClickRunner.tapDurationTier(40L))
        assertEquals(TapDurationTier.RECOMMENDED, ClickRunner.tapDurationTier(60L))
        assertEquals(TapDurationTier.FIRM, ClickRunner.tapDurationTier(100L))
        assertEquals(TapDurationTier.LONG_PRESS, ClickRunner.tapDurationTier(400L))
    }

    @Test
    fun start_respectsPerTargetCustomDelays() = runTest {
        val timestamps = mutableListOf<Long>()
        val targets = listOf(
            ClickPoint(100, 100, delayMs = 200L),
            ClickPoint(200, 200, delayMs = null)
        )

        val runner = ClickRunner(
            scope = this,
            dispatchTap = {
                timestamps.add(testScheduler.currentTime)
                true
            },
            clockMs = { testScheduler.currentTime }
        )

        runner.start(
            targetsProvider = { targets },
            intervalProvider = { 50L },
            stopConditionProvider = { StopCondition(StopMode.CYCLES, 3L) }
        )
        runCurrent()
        advanceTimeBy(400L)
        runCurrent()

        assertFalse(runner.isRunning)
        assertEquals(listOf(0L, 200L, 250L), timestamps)
    }

    @Test
    fun start_autoStopsAfterExactCycles() = runTest {
        var clicks = 0
        var autoStopped = false
        val runner = ClickRunner(
            scope = this,
            dispatchTap = {
                clicks++
                true
            },
            onAutoStopped = { autoStopped = true },
            clockMs = { testScheduler.currentTime }
        )

        runner.start(
            targetsProvider = { listOf(ClickPoint(10, 10)) },
            intervalProvider = { 30L },
            stopConditionProvider = { StopCondition(StopMode.CYCLES, 4L) }
        )
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()

        assertEquals(4, clicks)
        assertTrue(autoStopped)
        assertFalse(runner.isRunning)
    }

    @Test
    fun start_autoStopsWhenDurationLimitReached() = runTest {
        var clicks = 0
        var autoStopped = false
        val runner = ClickRunner(
            scope = this,
            dispatchTap = {
                clicks++
                true
            },
            onAutoStopped = { autoStopped = true },
            clockMs = { testScheduler.currentTime }
        )

        runner.start(
            targetsProvider = { listOf(ClickPoint(10, 10)) },
            intervalProvider = { 500L },
            stopConditionProvider = { StopCondition(StopMode.DURATION, 1_200L) }
        )
        runCurrent()
        advanceTimeBy(1_250L)
        runCurrent()

        assertEquals(3, clicks)
        assertTrue(autoStopped)
        assertFalse(runner.isRunning)
    }

    @Test
    fun sanitizePresetName_enforces25CharLimitAndCleansWhitespace() {
        assertEquals(5, ClickRunner.MAX_CUSTOM_TEMPLATES)
        assertEquals("", ClickRunner.sanitizePresetName("   \n\t  "))
        assertEquals("War 23ms", ClickRunner.sanitizePresetName("  War\n  23ms  "))
        val longName = "War Global dhdhdhdhdhdhdhdhdhdhdhd"
        val sanitized = ClickRunner.sanitizePresetName(longName)
        assertEquals(25, sanitized.length)
        assertEquals(longName.take(25), sanitized)
    }

    @Test
    fun start_switchesCleanlyFromOnlyFirstToFromSecond() = runTest {
        val clicked = mutableListOf<ClickPoint>()
        val tappedIndices = mutableListOf<Int>()
        val targets = listOf(ClickPoint(1, 1), ClickPoint(2, 2), ClickPoint(3, 3))
        var phase = RunPhase.ONLY_FIRST

        val runner = ClickRunner(
            scope = this,
            dispatchTap = { pt ->
                clicked.add(pt)
                if (clicked.size == 2) phase = RunPhase.FROM_SECOND
                true
            },
            onTargetTapped = { idx -> tappedIndices.add(idx) },
            clockMs = { testScheduler.currentTime }
        )

        runner.start(
            targetsProvider = { targets },
            intervalProvider = { 25L },
            stopConditionProvider = { StopCondition(StopMode.CYCLES, 4L) },
            phaseProvider = { phase }
        )
        runCurrent()
        advanceTimeBy(200L)
        runCurrent()

        assertEquals(
            listOf(ClickPoint(1, 1), ClickPoint(1, 1), ClickPoint(2, 2), ClickPoint(3, 3)),
            clicked
        )
        assertEquals(listOf(0, 0, 1, 2), tappedIndices)
    }

    @Test
    fun start_emitsOriginalTargetIndicesInAllPhase() = runTest {
        val tappedIndices = mutableListOf<Int>()
        val targets = listOf(ClickPoint(1, 1), ClickPoint(2, 2), ClickPoint(3, 3))
        val runner = ClickRunner(
            scope = this,
            dispatchTap = { true },
            onTargetTapped = { idx -> tappedIndices.add(idx) },
            clockMs = { testScheduler.currentTime }
        )

        runner.start(
            targetsProvider = { targets },
            intervalProvider = { 25L },
            stopConditionProvider = { StopCondition(StopMode.CYCLES, 5L) },
            phaseProvider = { RunPhase.ALL }
        )
        runCurrent()
        advanceTimeBy(200L)
        runCurrent()

        assertEquals(listOf(0, 1, 2, 0, 1), tappedIndices)
    }

    @Test
    fun buildNewCustomTemplate_stripsInheritedPerTargetDelays() {
        val source = ClickRunner.templateRelaxedSeconds().copy(
            points = listOf(
                ClickPoint(120, 240, delayMs = null),
                ClickPoint(320, 440, delayMs = 3_000L)
            )
        )
        val created = ClickRunner.buildNewCustomTemplate(
            id = "custom_1",
            name = "  War 23ms  ",
            intervalMs = 23L,
            tapDurationMs = 45L,
            targetCount = 2,
            source = source
        )
        assertEquals("War 23ms", created.name)
        assertEquals(23L, created.intervalMs)
        assertEquals(45L, created.tapDurationMs)
        assertEquals(listOf(ClickPoint(120, 240, null), ClickPoint(320, 440, null)), created.points)
    }

    @Test
    fun buildNewCustomTemplate_preservesLayoutDelaysAndOnlyFirstModeWhenSavingOverlayLayout() {
        val source = ClickRunner.templateFastMs()
        val liveLayout = listOf(
            ClickPoint(720, 1980, delayMs = null),
            ClickPoint(920, 960, delayMs = 80L),
            ClickPoint(920, 1540, delayMs = 80L),
            ClickPoint(540, 1890, delayMs = 1_500L)
        )
        val saved = ClickRunner.buildNewCustomTemplate(
            id = "layout_1",
            name = "War TikTok 4 Titik",
            intervalMs = source.intervalMs,
            tapDurationMs = source.tapDurationMs,
            targetCount = liveLayout.size,
            source = source,
            pointsOverride = liveLayout,
            preserveCustomDelays = true,
            startWithOnlyFirst = true
        )
        assertEquals("War TikTok 4 Titik", saved.name)
        assertEquals(4, saved.targetCount)
        assertTrue(saved.startWithOnlyFirst)
        assertEquals(liveLayout, saved.points)
    }

    @Test
    fun enforceBuiltInLocks_keepsSpeedAndTapDurationLockedWhileAllowingCountAndStop() {
        val mutated = ClickRunner.templateFastMs().copy(
            intervalMs = 140L,
            tapDurationMs = 300L,
            targetCount = 5,
            points = listOf(
                ClickPoint(10, 10, delayMs = 99L),
                ClickPoint(20, 20, delayMs = 88L),
                ClickPoint(30, 30, delayMs = 77L),
                ClickPoint(40, 40, delayMs = 66L)
            ),
            stopCondition = StopCondition(StopMode.CYCLES, 50L),
            startWithOnlyFirst = true
        )
        val locked = ClickRunner.enforceBuiltInLocks(mutated)
        assertEquals(25L, locked.intervalMs)
        assertEquals(40L, locked.tapDurationMs)
        assertEquals(5, locked.targetCount)
        assertTrue(locked.startWithOnlyFirst)
        assertEquals(StopCondition(StopMode.CYCLES, 50L), locked.stopCondition)
        assertEquals(listOf(null, 35L, 30L, null), locked.points.map { it.delayMs })
    }

    @Test
    fun start_withNoTargets_staysStopped() = runTest {
        var tapped = false
        val runner = ClickRunner(
            scope = this,
            dispatchTap = {
                tapped = true
                true
            }
        )

        runner.start(targetsProvider = { emptyList() }, intervalProvider = { 25L })
        runCurrent()

        assertFalse(runner.isRunning)
        assertFalse(tapped)
    }
}
