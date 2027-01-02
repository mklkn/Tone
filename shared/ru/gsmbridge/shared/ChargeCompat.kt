package ru.gsmbridge.shared

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Cross-device adaptive Charge Limit (60-80%) compatibility protocol, sysfs node model,
 * battery current normalization, stall self-healing, and diagnosis engine.
 * Pure Kotlin + org.json, zero PII, 100% JVM unit-testable.
 */
object ChargeCompatConstants {
    // Valid charge limit percentage bounds
    const val MIN_LOWER_PCT = 20
    const val MAX_UPPER_PCT = 95
    const val MIN_GAP_PCT = 5

    // Charging limit strategies
    const val STRATEGY_AUTO = "AUTO"
    const val STRATEGY_DISCHARGE = "DISCHARGE"
    const val STRATEGY_BYPASS = "BYPASS"

    // Current sensor unit scaling
    const val UNIT_AUTO = "AUTO"
    const val UNIT_UA = "UA"
    const val UNIT_MA = "MA"
    const val UNIT_UNKNOWN = "UNKNOWN"

    // Current polarity (normal: +charging / -discharging; inverted: -charging / +discharging, e.g. MTK)
    const val POLARITY_AUTO = "AUTO"
    const val POLARITY_NORMAL = "NORMAL"
    const val POLARITY_INVERTED = "INVERTED"
    const val POLARITY_UNKNOWN = "UNKNOWN"

    // Node kinds
    const val KIND_DISCHARGE = "discharge"
    const val KIND_BYPASS = "bypass"
    const val KIND_ACC = "acc"

    // Wizard symptoms
    const val SYMPTOM_STUCK_NO_CHARGE = "STUCK_NO_CHARGE"
    const val SYMPTOM_NOT_DISCHARGING = "NOT_DISCHARGING"
    const val SYMPTOM_KEEPS_CHARGING = "KEEPS_CHARGING"
    const val SYMPTOM_WRONG_CURRENT = "WRONG_CURRENT"

    // Diagnostic issue codes
    const val ISSUE_NO_WRITABLE_NODES = "NO_WRITABLE_NODES"
    const val ISSUE_STALLED_MID_RANGE = "STALLED_MID_RANGE"
    const val ISSUE_DISCHARGE_LOOKS_LIKE_BYPASS = "DISCHARGE_LOOKS_LIKE_BYPASS"
    const val ISSUE_OVER_LIMIT_CHARGING = "OVER_LIMIT_CHARGING"
    const val ISSUE_CURRENT_UNAVAILABLE = "CURRENT_UNAVAILABLE"
    const val ISSUE_CURRENT_POLARITY_MISMATCH = "CURRENT_POLARITY_MISMATCH"
    const val ISSUE_NODE_INEFFECTIVE = "NODE_INEFFECTIVE"

    // Candidate reason codes
    const val REASON_RESTORE_STALLED = "RESTORE_STALLED"
    const val REASON_SWITCH_NODE = "SWITCH_NODE"
    const val REASON_SWITCH_STRATEGY_DISCHARGE = "SWITCH_STRATEGY_DISCHARGE"
    const val REASON_SWITCH_STRATEGY_BYPASS = "SWITCH_STRATEGY_BYPASS"
    const val REASON_UNIT_MA = "SWITCH_UNIT_MA"
    const val REASON_UNIT_UA = "SWITCH_UNIT_UA"
    const val REASON_POLARITY_INVERTED = "SWITCH_POLARITY_INVERTED"
    const val REASON_POLARITY_NORMAL = "SWITCH_POLARITY_NORMAL"
    const val REASON_REPROBE_NODES = "REPROBE_NODES"

    val HARD_ISSUES = setOf(
        ISSUE_NO_WRITABLE_NODES,
        ISSUE_STALLED_MID_RANGE,
        ISSUE_OVER_LIMIT_CHARGING,
        ISSUE_NODE_INEFFECTIVE
    )
}

enum class CurrentFlow { CHARGING, DISCHARGING, IDLE_BYPASS, UNKNOWN }

data class ChargeControlProfile(
    val strategy: String = ChargeCompatConstants.STRATEGY_AUTO,
    val preferredNodeId: String = "",
    val currentUnitScale: String = ChargeCompatConstants.UNIT_AUTO,
    val currentPolarity: String = ChargeCompatConstants.POLARITY_AUTO,
    val upperLimitPct: Int = 80,
    val lowerLimitPct: Int = 60,
    val autoAdapted: Boolean = true
) {
    fun normalized(): ChargeControlProfile {
        val cleanStrategy = when (strategy.trim().uppercase(Locale.ROOT)) {
            ChargeCompatConstants.STRATEGY_DISCHARGE -> ChargeCompatConstants.STRATEGY_DISCHARGE
            ChargeCompatConstants.STRATEGY_BYPASS -> ChargeCompatConstants.STRATEGY_BYPASS
            else -> ChargeCompatConstants.STRATEGY_AUTO
        }
        val cleanUnit = when (currentUnitScale.trim().uppercase(Locale.ROOT)) {
            ChargeCompatConstants.UNIT_UA -> ChargeCompatConstants.UNIT_UA
            ChargeCompatConstants.UNIT_MA -> ChargeCompatConstants.UNIT_MA
            else -> ChargeCompatConstants.UNIT_AUTO
        }
        val cleanPol = when (currentPolarity.trim().uppercase(Locale.ROOT)) {
            ChargeCompatConstants.POLARITY_NORMAL -> ChargeCompatConstants.POLARITY_NORMAL
            ChargeCompatConstants.POLARITY_INVERTED -> ChargeCompatConstants.POLARITY_INVERTED
            else -> ChargeCompatConstants.POLARITY_AUTO
        }
        val upper = upperLimitPct.coerceIn(
            ChargeCompatConstants.MIN_LOWER_PCT + ChargeCompatConstants.MIN_GAP_PCT,
            ChargeCompatConstants.MAX_UPPER_PCT
        )
        val lower = lowerLimitPct.coerceIn(
            ChargeCompatConstants.MIN_LOWER_PCT,
            upper - ChargeCompatConstants.MIN_GAP_PCT
        )
        return copy(
            strategy = cleanStrategy,
            preferredNodeId = preferredNodeId.trim(),
            currentUnitScale = cleanUnit,
            currentPolarity = cleanPol,
            upperLimitPct = upper,
            lowerLimitPct = lower
        )
    }

    fun profileKey(): String {
        val n = normalized()
        return "${n.strategy}|${n.preferredNodeId}|${n.currentUnitScale}|${n.currentPolarity}|${n.lowerLimitPct}-${n.upperLimitPct}"
    }

    fun shortSummary(): String {
        val n = normalized()
        val nodeShort = n.preferredNodeId.substringAfterLast('/').ifBlank { "auto" }
        return "${n.strategy} ($nodeShort) · ${n.lowerLimitPct}–${n.upperLimitPct}% · mA:${n.currentUnitScale}/${n.currentPolarity}"
    }

    /** Resolves validated (lowerPct, upperPct) preferring live telemetry values and falling back to this profile. */
    fun limitsFromTelemetry(t: JSONObject?): Pair<Int, Int> {
        val n = normalized()
        val minLow = ChargeCompatConstants.MIN_LOWER_PCT
        val maxHigh = ChargeCompatConstants.MAX_UPPER_PCT
        val gap = ChargeCompatConstants.MIN_GAP_PCT
        val upper = t?.optInt("charge_upper_limit", n.upperLimitPct)
            ?.takeIf { it in (minLow + gap)..maxHigh } ?: n.upperLimitPct
        val lower = t?.optInt("charge_lower_limit", n.lowerLimitPct)
            ?.takeIf { it in minLow..(upper - gap) } ?: n.lowerLimitPct.coerceAtMost(upper - gap)
        return lower to upper
    }

    fun toJson(): JSONObject {
        val n = normalized()
        return JSONObject().apply {
            put("strategy", n.strategy)
            put("preferred_node_id", n.preferredNodeId)
            put("current_unit_scale", n.currentUnitScale)
            put("current_polarity", n.currentPolarity)
            put("upper_limit_pct", n.upperLimitPct)
            put("lower_limit_pct", n.lowerLimitPct)
            put("auto_adapted", n.autoAdapted)
        }
    }

    companion object {
        fun fromJson(obj: JSONObject?): ChargeControlProfile {
            if (obj == null) return ChargeControlProfile()
            return ChargeControlProfile(
                strategy = obj.optString("strategy", ChargeCompatConstants.STRATEGY_AUTO),
                preferredNodeId = obj.optString("preferred_node_id", ""),
                currentUnitScale = obj.optString("current_unit_scale", ChargeCompatConstants.UNIT_AUTO),
                currentPolarity = obj.optString("current_polarity", ChargeCompatConstants.POLARITY_AUTO),
                upperLimitPct = obj.optInt("upper_limit_pct", 80),
                lowerLimitPct = obj.optInt("lower_limit_pct", 60),
                autoAdapted = obj.optBoolean("auto_adapted", true)
            ).normalized()
        }

        fun fromJsonString(raw: String?): ChargeControlProfile? {
            if (raw.isNullOrBlank()) return null
            return runCatching { fromJson(JSONObject(raw)) }.getOrNull()
        }
    }
}

data class ChargeNodeInfo(
    val id: String,
    val kind: String,
    val path: String = "",
    val writable: Boolean = false,
    val currentRawValue: String = "",
    val verifiedOutcome: String = "unknown",
    val measuredMa: Int? = null,
    val vbusCut: Boolean = false
) {
    fun shortLabel(): String = id.substringAfterLast('/').ifBlank { id }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("kind", kind)
        put("path", path)
        put("writable", writable)
        put("current_raw_value", currentRawValue.take(24))
        put("verified_outcome", verifiedOutcome)
        if (measuredMa != null) put("measured_ma", measuredMa)
        if (vbusCut) put("vbus_cut", true)
    }

    companion object {
        fun fromJson(obj: JSONObject?): ChargeNodeInfo? {
            if (obj == null) return null
            val id = obj.optString("id", "").trim()
            if (id.isEmpty()) return null
            return ChargeNodeInfo(
                id = id,
                kind = obj.optString("kind", ChargeCompatConstants.KIND_BYPASS),
                path = obj.optString("path", ""),
                writable = obj.optBoolean("writable", false),
                currentRawValue = obj.optString("current_raw_value", ""),
                verifiedOutcome = obj.optString("verified_outcome", "unknown"),
                measuredMa = if (obj.has("measured_ma") && !obj.isNull("measured_ma")) obj.optInt("measured_ma") else null,
                vbusCut = obj.optBoolean("vbus_cut", false)
            )
        }
    }
}

data class ChargeCapabilities(
    val deviceModel: String = "",
    val manufacturer: String = "",
    val socFamily: String = AudioCompatConstants.SOC_OTHER,
    val romFamily: String = "AOSP",
    val sdkInt: Int = 0,
    val rootAvailable: Boolean = false,
    val currentNowSource: String = "none",
    val detectedCurrentUnit: String = ChargeCompatConstants.UNIT_UNKNOWN,
    val detectedPolarity: String = ChargeCompatConstants.POLARITY_UNKNOWN,
    val availableNodes: List<ChargeNodeInfo> = emptyList(),
    val probedAtMs: Long = 0L
) {
    fun writableNodes(): List<ChargeNodeInfo> = availableNodes.filter { it.writable }

    fun toJson(): JSONObject = JSONObject().apply {
        put("device_model", deviceModel)
        put("manufacturer", manufacturer)
        put("soc_family", socFamily)
        put("rom_family", romFamily)
        put("sdk_int", sdkInt)
        put("root_available", rootAvailable)
        put("current_now_source", currentNowSource)
        put("detected_current_unit", detectedCurrentUnit)
        put("detected_polarity", detectedPolarity)
        val arr = JSONArray()
        for (n in availableNodes) arr.put(n.toJson())
        put("available_nodes", arr)
        put("probed_at_ms", probedAtMs)
    }

    companion object {
        fun fromJson(obj: JSONObject?): ChargeCapabilities? {
            if (obj == null) return null
            val arr = obj.optJSONArray("available_nodes")
            val nodes = mutableListOf<ChargeNodeInfo>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    ChargeNodeInfo.fromJson(arr.optJSONObject(i))?.let { nodes.add(it) }
                }
            }
            return ChargeCapabilities(
                deviceModel = obj.optString("device_model", ""),
                manufacturer = obj.optString("manufacturer", ""),
                socFamily = obj.optString("soc_family", AudioCompatConstants.SOC_OTHER),
                romFamily = obj.optString("rom_family", "AOSP"),
                sdkInt = obj.optInt("sdk_int", 0),
                rootAvailable = obj.optBoolean("root_available", false),
                currentNowSource = obj.optString("current_now_source", "none"),
                detectedCurrentUnit = obj.optString("detected_current_unit", ChargeCompatConstants.UNIT_UNKNOWN),
                detectedPolarity = obj.optString("detected_polarity", ChargeCompatConstants.POLARITY_UNKNOWN),
                availableNodes = nodes,
                probedAtMs = obj.optLong("probed_at_ms", 0L)
            )
        }

        fun fromJsonString(raw: String?): ChargeCapabilities? {
            if (raw.isNullOrBlank()) return null
            return runCatching { fromJson(JSONObject(raw)) }.getOrNull()
        }
    }
}

data class ChargeDiagState(
    val enabled: Boolean = false,
    val paused: Boolean = false,
    val mode: String = "",
    val activeNodeId: String = "",
    val batteryPct: Int = -1,
    val plugged: Boolean = false,
    val rawCurrentValue: Int? = null,
    val normalizedCurrentMa: Int? = null,
    val currentFlow: String = CurrentFlow.UNKNOWN.name,
    val detectedUnit: String = ChargeCompatConstants.UNIT_UNKNOWN,
    val detectedPolarity: String = ChargeCompatConstants.POLARITY_UNKNOWN,
    val stallRecoveriesCount: Int = 0,
    val lastError: String = "",
    val detectedIssues: List<String> = emptyList(),
    val autoTuneRunning: Boolean = false,
    val autoTuneStatus: String = ""
) {
    fun hasHardIssue(): Boolean = detectedIssues.any { it in ChargeCompatConstants.HARD_ISSUES }

    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("paused", paused)
        put("mode", mode)
        put("active_node_id", activeNodeId)
        put("battery_pct", batteryPct)
        put("plugged", plugged)
        if (rawCurrentValue != null) put("raw_current_value", rawCurrentValue)
        if (normalizedCurrentMa != null) put("normalized_current_ma", normalizedCurrentMa)
        put("current_flow", currentFlow)
        put("detected_unit", detectedUnit)
        put("detected_polarity", detectedPolarity)
        put("stall_recoveries", stallRecoveriesCount)
        put("last_error", lastError.take(120))
        put("detected_issues", JSONArray(detectedIssues))
        if (autoTuneRunning) put("autotune_running", true)
        if (autoTuneStatus.isNotBlank()) put("autotune_status", autoTuneStatus.take(96))
    }

    companion object {
        fun fromJson(obj: JSONObject?): ChargeDiagState? {
            if (obj == null) return null
            val issuesArr = obj.optJSONArray("detected_issues")
            val issues = mutableListOf<String>()
            if (issuesArr != null) {
                for (i in 0 until issuesArr.length()) {
                    val v = issuesArr.optString(i, "").trim()
                    if (v.isNotEmpty()) issues.add(v)
                }
            }
            return ChargeDiagState(
                enabled = obj.optBoolean("enabled", false),
                paused = obj.optBoolean("paused", false),
                mode = obj.optString("mode", ""),
                activeNodeId = obj.optString("active_node_id", ""),
                batteryPct = obj.optInt("battery_pct", -1),
                plugged = obj.optBoolean("plugged", false),
                rawCurrentValue = if (obj.has("raw_current_value") && !obj.isNull("raw_current_value")) obj.optInt("raw_current_value") else null,
                normalizedCurrentMa = if (obj.has("normalized_current_ma") && !obj.isNull("normalized_current_ma")) obj.optInt("normalized_current_ma") else null,
                currentFlow = obj.optString("current_flow", CurrentFlow.UNKNOWN.name),
                detectedUnit = obj.optString("detected_unit", ChargeCompatConstants.UNIT_UNKNOWN),
                detectedPolarity = obj.optString("detected_polarity", ChargeCompatConstants.POLARITY_UNKNOWN),
                stallRecoveriesCount = obj.optInt("stall_recoveries", 0),
                lastError = obj.optString("last_error", ""),
                detectedIssues = issues,
                autoTuneRunning = obj.optBoolean("autotune_running", false),
                autoTuneStatus = obj.optString("autotune_status", "")
            )
        }
    }
}

data class ChargeCompatCandidate(
    val profile: ChargeControlProfile,
    val reasonCode: String,
    val targetNodeLabel: String = "",
    val action: String = "apply"
)

object ChargeCompatEngine {
    const val ACTIVE_FLOW_THRESHOLD_MA = 40
    const val LOW_POWER_DISCHARGE_THRESHOLD_MA = 10
    const val STALL_MAX_CHARGE_MA = 25

    /**
     * Infers whether raw battery current readings are in microamperes (µA) or milliamperes (mA).
     * Never misclassifies near-zero bypass readings (0..50) as mA when the sensor previously reported µA.
     */
    fun inferCurrentUnit(
        rawValue: Int,
        previousUnit: String,
        activelyCharging: Boolean,
        activelyDischarging: Boolean
    ): String {
        if (rawValue == Int.MIN_VALUE || rawValue == 0) return previousUnit
        val mag = abs(rawValue.toLong())
        if (mag >= 5_000L) return ChargeCompatConstants.UNIT_UA
        if (previousUnit == ChargeCompatConstants.UNIT_UA) return ChargeCompatConstants.UNIT_UA
        // When actively charging or unplugged-discharging with realistic phone load (80..4500 mA),
        // values under 5000 are unambiguously already reported in milliamperes (Samsung Exynos / some QCOM).
        if ((activelyCharging || activelyDischarging) && mag in 80L..4_500L) {
            return ChargeCompatConstants.UNIT_MA
        }
        return previousUnit
    }

    /**
     * Converts raw battery current into signed milliamperes (+charging, -discharging, 0 idle/bypass).
     * Returns 0 (NOT null!) when the sensor genuinely reports 0 mA in USB bypass.
     */
    fun normalizeCurrentToMa(
        rawValue: Int,
        unitSetting: String = ChargeCompatConstants.UNIT_AUTO,
        detectedUnit: String = ChargeCompatConstants.UNIT_UNKNOWN,
        polaritySetting: String = ChargeCompatConstants.POLARITY_AUTO,
        detectedPolarity: String = ChargeCompatConstants.POLARITY_UNKNOWN,
        defaultInverted: Boolean = false
    ): Int? {
        if (rawValue == Int.MIN_VALUE) return null
        if (rawValue == 0) return 0
        val magLong = abs(rawValue.toLong())
        val effectiveUnit = when {
            unitSetting == ChargeCompatConstants.UNIT_UA -> ChargeCompatConstants.UNIT_UA
            unitSetting == ChargeCompatConstants.UNIT_MA -> ChargeCompatConstants.UNIT_MA
            magLong >= 5_000L -> ChargeCompatConstants.UNIT_UA
            detectedUnit == ChargeCompatConstants.UNIT_MA -> ChargeCompatConstants.UNIT_MA
            detectedUnit == ChargeCompatConstants.UNIT_UA -> ChargeCompatConstants.UNIT_UA
            else -> ChargeCompatConstants.UNIT_UA
        }
        val scaled = if (effectiveUnit == ChargeCompatConstants.UNIT_UA) {
            (rawValue / 1000.0).roundToInt()
        } else {
            rawValue
        }
        val inverted = when {
            polaritySetting == ChargeCompatConstants.POLARITY_INVERTED -> true
            polaritySetting == ChargeCompatConstants.POLARITY_NORMAL -> false
            detectedPolarity == ChargeCompatConstants.POLARITY_INVERTED -> true
            detectedPolarity == ChargeCompatConstants.POLARITY_NORMAL -> false
            else -> defaultInverted
        }
        return if (inverted) {
            if (scaled == Int.MIN_VALUE) Int.MAX_VALUE else -scaled
        } else {
            scaled
        }
    }

    /** Classifies actual battery flow using normalized mA first, falling back to Android BatteryStatus only when unavailable. */
    fun classifyCurrentFlow(
        normalizedMa: Int?,
        statusDischarging: Boolean,
        statusCharging: Boolean,
        plugged: Boolean? = null
    ): CurrentFlow = when {
        normalizedMa != null && normalizedMa <= -ACTIVE_FLOW_THRESHOLD_MA -> CurrentFlow.DISCHARGING
        normalizedMa != null && normalizedMa <= -LOW_POWER_DISCHARGE_THRESHOLD_MA &&
            (statusDischarging || plugged == false) -> CurrentFlow.DISCHARGING
        normalizedMa != null && normalizedMa >= ACTIVE_FLOW_THRESHOLD_MA -> CurrentFlow.CHARGING
        normalizedMa != null -> CurrentFlow.IDLE_BYPASS
        statusDischarging -> CurrentFlow.DISCHARGING
        statusCharging -> CurrentFlow.CHARGING
        else -> CurrentFlow.UNKNOWN
    }

    /**
     * Detects a latched bypass/paused charger node holding the phone stuck between [lowerPct]+1 and [upperPct]-1
     * (e.g. stuck at 79% after an update/restart while not paused) so the server can self-heal automatically.
     */
    fun shouldRecoverStalledMidRange(
        enabled: Boolean,
        plugged: Boolean,
        paused: Boolean?,
        batteryPct: Int,
        lowerPct: Int,
        upperPct: Int,
        flow: CurrentFlow,
        normalizedMa: Int?,
        consecutiveStallTicks: Int
    ): Boolean {
        if (!enabled || !plugged || paused == true) return false
        if (batteryPct !in (lowerPct + 1) until upperPct) return false
        if (flow == CurrentFlow.CHARGING) return false
        if (normalizedMa != null && normalizedMa > STALL_MAX_CHARGE_MA) return false
        // If battery is actively discharging while paused == null, that is mid-discharge recovery, not a stall.
        if (paused == null && flow == CurrentFlow.DISCHARGING) return false
        return consecutiveStallTicks >= 2
    }

    fun classifyAutoTuneOutcome(
        flow: CurrentFlow,
        normalizedMa: Int?,
        vbusDisconnected: Boolean = false
    ): String = when {
        flow == CurrentFlow.DISCHARGING || (normalizedMa != null && normalizedMa <= -ACTIVE_FLOW_THRESHOLD_MA) || vbusDisconnected -> "discharge"
        flow == CurrentFlow.IDLE_BYPASS || (normalizedMa != null && normalizedMa in (-ACTIVE_FLOW_THRESHOLD_MA + 1)..STALL_MAX_CHARGE_MA) -> "bypass"
        flow == CurrentFlow.CHARGING -> "ineffective"
        else -> "unknown"
    }

    /**
     * Picks the best verified charge node:
     * 1) True VBUS disconnect (vbusCut == true, e.g. en_power_path / input_suspend — stays discharging even during sleep),
     * 2) Other verified discharge nodes (preferring non-current_cmd over current_cmd so a brief CPU spike never misranks bypass),
     * 3) Cleanest USB bypass node (closest to 0 mA).
     * Preserves the user's custom % limits and sensor overrides.
     */
    fun pickBestAutoTuneProfile(
        nodes: List<ChargeNodeInfo>,
        current: ChargeControlProfile
    ): ChargeControlProfile {
        val base = current.normalized()
        val verifiedDischarge = nodes.filter { it.writable && it.verifiedOutcome == "discharge" }
        // Compound MTK switches (current_cmd 0 1 + en_power_path 0) lock cmd_discharging=1 in mtk_charger.c
        // so charger_routine_thread never resets en_power_path back to 1 after 10-60s.
        val bestCompoundVbusCut = verifiedDischarge
            .filter { it.vbusCut && it.id.endsWith("/mtk_power_path") }
            .minByOrNull { it.measuredMa ?: -ACTIVE_FLOW_THRESHOLD_MA }
        val bestVbusCut = bestCompoundVbusCut ?: verifiedDischarge
            .filter { it.vbusCut }
            .minByOrNull { it.measuredMa ?: -ACTIVE_FLOW_THRESHOLD_MA }
        val bestNonCmdDischarge = verifiedDischarge
            .filter { !it.id.contains("current_cmd") }
            .minByOrNull { it.measuredMa ?: -ACTIVE_FLOW_THRESHOLD_MA }
        val bestDischarge = bestVbusCut
            ?: bestNonCmdDischarge
            ?: verifiedDischarge.minByOrNull { it.measuredMa ?: -ACTIVE_FLOW_THRESHOLD_MA }
        if (bestDischarge != null) {
            return base.copy(
                strategy = ChargeCompatConstants.STRATEGY_DISCHARGE,
                preferredNodeId = bestDischarge.id,
                autoAdapted = true
            ).normalized()
        }
        val bestBypass = nodes
            .filter { it.writable && it.verifiedOutcome == "bypass" }
            .minByOrNull { abs(it.measuredMa ?: 999) }
        if (bestBypass != null) {
            return base.copy(
                strategy = ChargeCompatConstants.STRATEGY_BYPASS,
                preferredNodeId = bestBypass.id,
                autoAdapted = true
            ).normalized()
        }
        return base.copy(
            strategy = ChargeCompatConstants.STRATEGY_AUTO,
            preferredNodeId = "",
            autoAdapted = true
        ).normalized()
    }

    fun recommendInitialProfile(caps: ChargeCapabilities): ChargeControlProfile {
        val writable = caps.writableNodes()
        val preferred = writable.firstOrNull { it.kind == ChargeCompatConstants.KIND_DISCHARGE }
            ?: writable.firstOrNull { it.kind == ChargeCompatConstants.KIND_BYPASS }
            ?: writable.firstOrNull()
        val strategy = when {
            writable.any { it.kind == ChargeCompatConstants.KIND_DISCHARGE } -> ChargeCompatConstants.STRATEGY_AUTO
            writable.any { it.kind == ChargeCompatConstants.KIND_BYPASS } -> ChargeCompatConstants.STRATEGY_BYPASS
            else -> ChargeCompatConstants.STRATEGY_AUTO
        }
        return ChargeControlProfile(
            strategy = strategy,
            preferredNodeId = preferred?.id.orEmpty(),
            currentUnitScale = ChargeCompatConstants.UNIT_AUTO,
            currentPolarity = ChargeCompatConstants.POLARITY_AUTO,
            upperLimitPct = 80,
            lowerLimitPct = 60,
            autoAdapted = true
        ).normalized()
    }

    fun analyzeChargeState(
        caps: ChargeCapabilities?,
        profile: ChargeControlProfile,
        enabled: Boolean,
        paused: Boolean,
        mode: String,
        batteryPct: Int,
        plugged: Boolean,
        normalizedMa: Int?,
        flow: CurrentFlow,
        unsupported: Boolean
    ): List<String> {
        val issues = LinkedHashSet<String>()
        if (caps != null && caps.rootAvailable && caps.writableNodes().isEmpty()) {
            issues.add(ChargeCompatConstants.ISSUE_NO_WRITABLE_NODES)
        }
        if (unsupported) {
            issues.add(ChargeCompatConstants.ISSUE_NODE_INEFFECTIVE)
        }
        if (enabled && plugged) {
            if (normalizedMa == null) {
                issues.add(ChargeCompatConstants.ISSUE_CURRENT_UNAVAILABLE)
            }
            if (paused && mode == "discharge" && normalizedMa != null && normalizedMa >= ACTIVE_FLOW_THRESHOLD_MA) {
                issues.add(ChargeCompatConstants.ISSUE_CURRENT_POLARITY_MISMATCH)
            }
            if (!paused && batteryPct in (profile.lowerLimitPct + 1) until profile.upperLimitPct &&
                (flow == CurrentFlow.IDLE_BYPASS || flow == CurrentFlow.DISCHARGING)
            ) {
                issues.add(ChargeCompatConstants.ISSUE_STALLED_MID_RANGE)
            }
            if (paused && mode == "discharge" && flow == CurrentFlow.IDLE_BYPASS) {
                issues.add(ChargeCompatConstants.ISSUE_DISCHARGE_LOOKS_LIKE_BYPASS)
            }
            if (batteryPct >= profile.upperLimitPct + 2 && flow == CurrentFlow.CHARGING) {
                issues.add(ChargeCompatConstants.ISSUE_OVER_LIMIT_CHARGING)
            }
        } else if (!plugged && normalizedMa != null && normalizedMa >= ACTIVE_FLOW_THRESHOLD_MA) {
            issues.add(ChargeCompatConstants.ISSUE_CURRENT_POLARITY_MISMATCH)
        }
        return issues.toList()
    }

    fun buildCandidateQueue(
        caps: ChargeCapabilities?,
        current: ChargeControlProfile,
        symptom: String,
        state: ChargeDiagState? = null,
        triedKeys: Set<String> = emptySet()
    ): List<ChargeCompatCandidate> {
        val cur = current.normalized()
        val writable = caps?.writableNodes().orEmpty()
        val out = mutableListOf<ChargeCompatCandidate>()
        val seen = HashSet<String>(triedKeys).apply { add(cur.profileKey()) }

        fun addProf(next: ChargeControlProfile, reason: String, nodeLabel: String = "", action: String = "apply") {
            val n = next.copy(autoAdapted = false).normalized()
            val key = "${action}:${n.profileKey()}"
            if (action != "apply" || seen.add(n.profileKey())) {
                if (action == "apply" || seen.add(key)) {
                    out.add(ChargeCompatCandidate(n, reason, nodeLabel, action))
                }
            }
        }

        when (symptom) {
            ChargeCompatConstants.SYMPTOM_STUCK_NO_CHARGE -> {
                addProf(cur, ChargeCompatConstants.REASON_RESTORE_STALLED, action = "restore_now")
                for (node in writable) {
                    if (node.id != cur.preferredNodeId) {
                        addProf(
                            cur.copy(preferredNodeId = node.id),
                            ChargeCompatConstants.REASON_SWITCH_NODE,
                            nodeLabel = node.shortLabel()
                        )
                    }
                }
                if (cur.strategy != ChargeCompatConstants.STRATEGY_BYPASS) {
                    addProf(
                        cur.copy(strategy = ChargeCompatConstants.STRATEGY_BYPASS, preferredNodeId = ""),
                        ChargeCompatConstants.REASON_SWITCH_STRATEGY_BYPASS
                    )
                }
            }

            ChargeCompatConstants.SYMPTOM_NOT_DISCHARGING -> {
                val dischargeNodes = writable.filter { it.kind == ChargeCompatConstants.KIND_DISCHARGE || it.kind == ChargeCompatConstants.KIND_ACC }
                for (node in dischargeNodes) {
                    if (node.id != cur.preferredNodeId || cur.strategy != ChargeCompatConstants.STRATEGY_DISCHARGE) {
                        addProf(
                            cur.copy(strategy = ChargeCompatConstants.STRATEGY_DISCHARGE, preferredNodeId = node.id),
                            ChargeCompatConstants.REASON_SWITCH_NODE,
                            nodeLabel = node.shortLabel()
                        )
                    }
                }
                if (cur.strategy != ChargeCompatConstants.STRATEGY_BYPASS) {
                    addProf(
                        cur.copy(strategy = ChargeCompatConstants.STRATEGY_BYPASS, preferredNodeId = ""),
                        ChargeCompatConstants.REASON_SWITCH_STRATEGY_BYPASS
                    )
                }
            }

            ChargeCompatConstants.SYMPTOM_KEEPS_CHARGING -> {
                for (node in writable) {
                    if (node.id != cur.preferredNodeId) {
                        val strat = if (node.kind == ChargeCompatConstants.KIND_BYPASS) {
                            ChargeCompatConstants.STRATEGY_BYPASS
                        } else {
                            ChargeCompatConstants.STRATEGY_DISCHARGE
                        }
                        addProf(
                            cur.copy(strategy = strat, preferredNodeId = node.id),
                            ChargeCompatConstants.REASON_SWITCH_NODE,
                            nodeLabel = node.shortLabel()
                        )
                    }
                }
                addProf(cur, ChargeCompatConstants.REASON_REPROBE_NODES, action = "reprobe")
            }

            ChargeCompatConstants.SYMPTOM_WRONG_CURRENT -> {
                val curPol = if (cur.currentPolarity != ChargeCompatConstants.POLARITY_AUTO) {
                    cur.currentPolarity
                } else {
                    state?.detectedPolarity ?: cur.currentPolarity
                }
                val normMag = state?.normalizedCurrentMa?.let { abs(it) }
                val signLikelyWrong = state != null && (
                    ChargeCompatConstants.ISSUE_CURRENT_POLARITY_MISMATCH in state.detectedIssues ||
                        (normMag != null && normMag in 10..5_000)
                    )
                fun addPolarityCandidates() {
                    if (curPol != ChargeCompatConstants.POLARITY_INVERTED) {
                        addProf(cur.copy(currentPolarity = ChargeCompatConstants.POLARITY_INVERTED), ChargeCompatConstants.REASON_POLARITY_INVERTED)
                        addProf(cur.copy(currentPolarity = ChargeCompatConstants.POLARITY_NORMAL), ChargeCompatConstants.REASON_POLARITY_NORMAL)
                    } else {
                        addProf(cur.copy(currentPolarity = ChargeCompatConstants.POLARITY_NORMAL), ChargeCompatConstants.REASON_POLARITY_NORMAL)
                        addProf(cur.copy(currentPolarity = ChargeCompatConstants.POLARITY_INVERTED), ChargeCompatConstants.REASON_POLARITY_INVERTED)
                    }
                }
                fun addUnitCandidates() {
                    if (cur.currentUnitScale != ChargeCompatConstants.UNIT_MA) {
                        addProf(cur.copy(currentUnitScale = ChargeCompatConstants.UNIT_MA), ChargeCompatConstants.REASON_UNIT_MA)
                    }
                    if (cur.currentUnitScale != ChargeCompatConstants.UNIT_UA) {
                        addProf(cur.copy(currentUnitScale = ChargeCompatConstants.UNIT_UA), ChargeCompatConstants.REASON_UNIT_UA)
                    }
                }
                if (signLikelyWrong) {
                    addPolarityCandidates()
                    addUnitCandidates()
                } else {
                    addUnitCandidates()
                    addPolarityCandidates()
                }
            }
        }
        return out
    }

    fun buildAnonymizedReportJson(
        caps: ChargeCapabilities?,
        profile: ChargeControlProfile,
        state: ChargeDiagState?,
        serverVersion: String,
        clientVersion: String
    ): String = JSONObject().apply {
        put("schema", "tone_charge_compat_v1")
        put("client_version", clientVersion)
        put("server_version", serverVersion)
        put("charge_capabilities", caps?.toJson() ?: JSONObject())
        put("charge_profile", profile.normalized().toJson())
        if (state != null) put("charge_state", state.toJson())
    }.toString(2)
}
