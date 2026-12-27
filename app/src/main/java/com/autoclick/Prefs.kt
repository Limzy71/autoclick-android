package com.autoclick

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Storage for built-in templates (speed locked, target count & auto-stop editable)
 * and user-created templates (everything editable, max 5, newest at front).
 * Caches decoded active profile by raw JSON so the 25 ms click hot loop performs zero JSON parsing.
 */
class Prefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var isDarkTheme: Boolean
        get() = prefs.getBoolean(KEY_DARK_THEME, true)
        set(value) = prefs.edit().putBoolean(KEY_DARK_THEME, value).apply()

    fun isActiveBuiltIn(): Boolean =
        activeProfile().id in ClickRunner.BUILTIN_TEMPLATE_IDS

    var intervalMs: Long
        get() = activeProfile().intervalMs
        set(value) {
            if (isActiveBuiltIn()) return
            updateActive { it.copy(intervalMs = ClickRunner.clampInterval(value)) }
        }

    var targetCount: Int
        get() = activeProfile().targetCount
        set(value) = updateActive { it.copy(targetCount = ClickRunner.clampTargetCount(value)) }

    var stopCondition: StopCondition
        get() = activeProfile().stopCondition
        set(value) = updateActive { it.copy(stopCondition = value) }

    var tapDurationMs: Long
        get() = activeProfile().tapDurationMs
        set(value) {
            if (isActiveBuiltIn()) return
            updateActive { it.copy(tapDurationMs = ClickRunner.clampTapDuration(value)) }
        }

    var startWithOnlyFirst: Boolean
        get() = activeProfile().startWithOnlyFirst
        set(value) = updateActive { it.copy(startWithOnlyFirst = value) }

    fun loadPoints(): List<ClickPoint> = activeProfile().points

    /**
     * Saves dragged coordinates and target count for any template.
     * Built-in templates keep their canonical per-target delays immutable.
     */
    fun savePoints(points: List<ClickPoint>, changedDelay: Boolean = false) {
        val current = activeProfile()
        val canonical = ClickRunner.builtInTemplateById(current.id)
        if (canonical != null) {
            if (changedDelay) return
            val sanitized = points.mapIndexed { idx, pt ->
                pt.copy(delayMs = canonical.points.getOrNull(idx)?.delayMs)
            }
            updateActive {
                it.copy(
                    points = sanitized,
                    targetCount = ClickRunner.clampTargetCount(sanitized.size.coerceAtLeast(1))
                )
            }
            return
        }
        updateActive {
            it.copy(
                points = points,
                targetCount = ClickRunner.clampTargetCount(points.size.coerceAtLeast(1))
            )
        }
    }

    fun clearPoints() {
        updateActive {
            it.copy(points = emptyList(), targetCount = ClickRunner.MIN_TARGETS)
        }
    }

    /** Returns user-created templates first (newest at front), followed by the 3 built-in templates. */
    fun loadSelectableTemplates(): List<ClickProfile> =
        loadCustomPresets() + loadBuiltInStates()

    fun customTemplateCount(): Int = loadCustomPresets().size

    fun canCreateCustomTemplate(): Boolean =
        customTemplateCount() < ClickRunner.MAX_CUSTOM_TEMPLATES

    fun activeProfile(): ClickProfile {
        val raw = prefs.getString(KEY_WORKING_JSON, null)
        if (!raw.isNullOrBlank()) {
            val cached = synchronized(cacheLock) {
                if (raw == cachedWorkingRaw) cachedWorkingProfile else null
            }
            if (cached != null) return cached
            val decoded = runCatching { decodeProfile(JSONObject(raw)) }.getOrNull()
            if (decoded != null) {
                val normalized = enforceBuiltInSpeed(decoded)
                synchronized(cacheLock) {
                    cachedWorkingRaw = raw
                    cachedWorkingProfile = normalized
                }
                return normalized
            }
        }
        val initial = ClickRunner.templateFastMs()
        saveWorking(initial)
        return initial
    }

    fun selectTemplate(id: String): ClickProfile {
        val chosen = loadSelectableTemplates().firstOrNull { it.id == id }
            ?: ClickRunner.templateFastMs()
        val normalized = enforceBuiltInSpeed(chosen)
        saveWorking(normalized)
        return normalized
    }

    fun createCustomTemplate(
        name: String,
        intervalMs: Long,
        tapDurationMs: Long,
        targetCount: Int
    ): ClickProfile? {
        val existing = loadCustomPresets()
        if (existing.size >= ClickRunner.MAX_CUSTOM_TEMPLATES) return null

        val created = ClickRunner.buildNewCustomTemplate(
            id = UUID.randomUUID().toString(),
            name = name,
            intervalMs = intervalMs,
            tapDurationMs = tapDurationMs,
            targetCount = targetCount,
            source = activeProfile()
        )
        // Newest user template always goes at the very front.
        saveCustomPresets(listOf(created) + existing)
        saveWorking(created)
        return created
    }

    /** Saves the current overlay dot layout, per-target delays, and 1-Dulu mode as a new custom template. */
    fun saveCurrentLayoutAsTemplate(
        name: String,
        points: List<ClickPoint>,
        startWithOnlyFirst: Boolean
    ): ClickProfile? {
        val existing = loadCustomPresets()
        if (existing.size >= ClickRunner.MAX_CUSTOM_TEMPLATES) return null

        val current = activeProfile()
        val count = ClickRunner.clampTargetCount(points.size.coerceAtLeast(current.targetCount))
        val created = ClickRunner.buildNewCustomTemplate(
            id = UUID.randomUUID().toString(),
            name = name,
            intervalMs = current.intervalMs,
            tapDurationMs = current.tapDurationMs,
            targetCount = count,
            source = current,
            pointsOverride = points,
            preserveCustomDelays = true,
            startWithOnlyFirst = startWithOnlyFirst
        )
        saveCustomPresets(listOf(created) + existing)
        saveWorking(created)
        return created
    }

    fun updateCustomTemplate(
        id: String,
        name: String,
        intervalMs: Long,
        tapDurationMs: Long,
        targetCount: Int
    ): ClickProfile? {
        if (id in ClickRunner.BUILTIN_TEMPLATE_IDS || id == CUSTOM_DRAFT_ID) return null
        val existing = loadCustomPresets()
        val target = existing.firstOrNull { it.id == id } ?: return null

        val cleanName = ClickRunner.sanitizePresetName(name).ifEmpty { target.name }
        val clampedMs = ClickRunner.clampInterval(intervalMs)
        val clampedTap = ClickRunner.clampTapDuration(tapDurationMs)
        val clampedCount = ClickRunner.clampTargetCount(targetCount)

        val updated = target.copy(
            name = cleanName,
            intervalMs = clampedMs,
            tapDurationMs = clampedTap,
            targetCount = clampedCount,
            points = target.points.take(clampedCount)
        )
        saveCustomPresets(existing.map { if (it.id == id) updated else it })
        if (activeProfile().id == id) {
            saveWorking(updated)
        }
        return updated
    }

    fun deleteActiveCustomTemplate(): ClickProfile {
        val active = activeProfile()
        if (active.id in ClickRunner.BUILTIN_TEMPLATE_IDS) return active
        val remaining = loadCustomPresets().filterNot { it.id == active.id }
        saveCustomPresets(remaining)
        val fallback = loadBuiltInStates().first()
        saveWorking(fallback)
        return fallback
    }

    private fun loadBuiltInStates(): List<ClickProfile> {
        val raw = prefs.getString(KEY_BUILTIN_STATES_JSON, null)
        val savedById = if (!raw.isNullOrBlank()) {
            runCatching { decodeProfileList(raw) }.getOrNull().orEmpty().associateBy { it.id }
        } else {
            emptyMap()
        }
        return ClickRunner.builtInTemplates().map { canonical ->
            val saved = savedById[canonical.id] ?: return@map canonical
            enforceBuiltInSpeed(saved)
        }
    }

    private fun loadCustomPresets(): List<ClickProfile> {
        val raw = prefs.getString(KEY_CUSTOM_PRESETS_JSON, null)
        if (!raw.isNullOrBlank()) {
            val parsed = runCatching { decodeProfileList(raw) }.getOrNull().orEmpty()
            return parsed
                .filter { it.id !in ClickRunner.BUILTIN_TEMPLATE_IDS && it.id != CUSTOM_DRAFT_ID }
                .take(ClickRunner.MAX_CUSTOM_TEMPLATES)
        }
        val legacyRaw = prefs.getString(LEGACY_KEY_PROFILES_JSON, null)
        if (!legacyRaw.isNullOrBlank()) {
            val ignored = ClickRunner.BUILTIN_TEMPLATE_IDS + setOf("default", "recommended_fast_safe", CUSTOM_DRAFT_ID)
            val migrated = runCatching { decodeProfileList(legacyRaw) }.getOrNull().orEmpty()
                .filter { it.id !in ignored }
                .take(ClickRunner.MAX_CUSTOM_TEMPLATES)
            saveCustomPresets(migrated)
            return migrated
        }
        return emptyList()
    }

    private fun updateActive(transform: (ClickProfile) -> ClickProfile) {
        val current = activeProfile()
        val next = enforceBuiltInSpeed(transform(current))
        saveWorking(next)

        if (next.id in ClickRunner.BUILTIN_TEMPLATE_IDS) {
            val updatedBuiltIns = loadBuiltInStates().map { if (it.id == next.id) next else it }
            saveBuiltInStates(updatedBuiltIns)
        } else {
            val updatedCustom = loadCustomPresets().map { if (it.id == next.id) next else it }
            saveCustomPresets(updatedCustom)
        }
    }

    /** Guarantees built-in templates never lose their canonical click speed, tap duration, or per-target delays. */
    private fun enforceBuiltInSpeed(profile: ClickProfile): ClickProfile {
        if (profile.id == CUSTOM_DRAFT_ID) return ClickRunner.templateFastMs()
        return ClickRunner.enforceBuiltInLocks(profile)
    }

    private fun saveWorking(profile: ClickProfile) {
        val encoded = encodeProfile(profile).toString()
        synchronized(cacheLock) {
            cachedWorkingRaw = encoded
            cachedWorkingProfile = profile
        }
        prefs.edit().putString(KEY_WORKING_JSON, encoded).apply()
    }

    private fun saveBuiltInStates(builtIns: List<ClickProfile>) {
        val array = JSONArray()
        builtIns.forEach { array.put(encodeProfile(it)) }
        prefs.edit().putString(KEY_BUILTIN_STATES_JSON, array.toString()).apply()
    }

    private fun saveCustomPresets(presets: List<ClickProfile>) {
        val array = JSONArray()
        presets.forEach { array.put(encodeProfile(it)) }
        prefs.edit().putString(KEY_CUSTOM_PRESETS_JSON, array.toString()).apply()
    }

    private fun encodeProfile(profile: ClickProfile): JSONObject {
        val obj = JSONObject()
            .put("id", profile.id)
            .put("name", profile.name)
            .put("intervalMs", profile.intervalMs)
            .put("tapDurationMs", profile.tapDurationMs)
            .put("targetCount", profile.targetCount)
            .put("stopMode", profile.stopCondition.mode.name)
            .put("stopLimit", profile.stopCondition.limit)
            .put("startWithOnlyFirst", profile.startWithOnlyFirst)
        val pts = JSONArray()
        profile.points.forEach { pt ->
            val ptObj = JSONObject().put("x", pt.x).put("y", pt.y)
            if (pt.delayMs != null) ptObj.put("delayMs", pt.delayMs)
            pts.put(ptObj)
        }
        return obj.put("points", pts)
    }

    private fun decodeProfileList(raw: String): List<ClickProfile> {
        val array = JSONArray(raw)
        val list = mutableListOf<ClickProfile>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            list.add(decodeProfile(obj))
        }
        return list
    }

    private fun decodeProfile(obj: JSONObject): ClickProfile {
        val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
        val name = ClickRunner.sanitizePresetName(obj.optString("name")).ifBlank { "Template" }
        val intervalMs = ClickRunner.clampInterval(obj.optLong("intervalMs", ClickRunner.DEFAULT_INTERVAL_MS))
        val tapDurationMs = ClickRunner.clampTapDuration(
            obj.optLong("tapDurationMs", ClickRunner.DEFAULT_TAP_DURATION_MS)
        )
        val targetCount = ClickRunner.clampTargetCount(obj.optInt("targetCount", 1))
        val stopMode = runCatching {
            StopMode.valueOf(obj.optString("stopMode", StopMode.MANUAL.name))
        }.getOrDefault(StopMode.MANUAL)
        val stopLimit = obj.optLong("stopLimit", 0L).coerceAtLeast(0L)
        val startWithOnlyFirst = obj.optBoolean("startWithOnlyFirst", false)
        val ptsArray = obj.optJSONArray("points")
        val pts = mutableListOf<ClickPoint>()
        if (ptsArray != null) {
            for (j in 0 until ptsArray.length()) {
                val p = ptsArray.optJSONObject(j) ?: continue
                val customDelay = if (p.has("delayMs") && !p.isNull("delayMs")) {
                    ClickRunner.clampInterval(p.optLong("delayMs"))
                } else {
                    null
                }
                pts.add(ClickPoint(p.optInt("x"), p.optInt("y"), customDelay))
            }
        }
        return ClickProfile(
            id = id,
            name = name,
            intervalMs = intervalMs,
            targetCount = targetCount,
            points = pts,
            stopCondition = StopCondition(stopMode, stopLimit),
            tapDurationMs = tapDurationMs,
            startWithOnlyFirst = startWithOnlyFirst
        )
    }

    companion object {
        private const val PREFS_NAME = "autoclick_prefs"
        private const val KEY_WORKING_JSON = "working_config_json"
        private const val KEY_BUILTIN_STATES_JSON = "builtin_states_json"
        private const val KEY_CUSTOM_PRESETS_JSON = "custom_presets_json"
        private const val LEGACY_KEY_PROFILES_JSON = "profiles_json"
        private const val KEY_DARK_THEME = "dark_theme"

        const val CUSTOM_DRAFT_ID = "custom_draft"

        private val cacheLock = Any()
        private var cachedWorkingRaw: String? = null
        private var cachedWorkingProfile: ClickProfile? = null
    }
}
