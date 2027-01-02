package ru.gsmbridge.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import ru.gsmbridge.shared.AudioCompatEngine
import ru.gsmbridge.shared.ChargeCapabilities
import ru.gsmbridge.shared.ChargeCompatConstants
import ru.gsmbridge.shared.ChargeCompatEngine
import ru.gsmbridge.shared.ChargeControlProfile
import ru.gsmbridge.shared.ChargeNodeInfo
import ru.gsmbridge.shared.CurrentFlow
import ru.gsmbridge.shared.SharedHelpers
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.math.abs

enum class ChargeControlMode { DISCHARGE, IDLE }

data class BatteryCurrentReading(
    val rawValue: Int?,
    val normalizedMa: Int?,
    val flow: CurrentFlow,
    val detectedUnit: String,
    val detectedPolarity: String,
    val source: String,
    val learnedPolarity: String = ChargeCompatConstants.POLARITY_UNKNOWN,
    val plugged: Boolean? = null
)

data class ChargeAutoTuneResult(
    val capabilities: ChargeCapabilities,
    val bestProfile: ChargeControlProfile,
    val winnerKeptEngaged: Boolean = false,
    val winnerOutcome: String = ""
)

object RootHelper {

    private const val MAX_EXEC_OUTPUT_CHARS = 256 * 1024

    @Volatile
    private var observedChargingSign: Int = 0

    @Volatile
    private var observedCurrentUnit: String = ChargeCompatConstants.UNIT_UNKNOWN

    @Volatile
    private var lastSignAnchorPct: Int = -1

    @Volatile
    private var lastSignAnchorRaw: Int = 0

    private data class ChargeTarget(
        val key: String,
        val path: String?,
        val enableValue: String,
        val disableValue: String,
        val companionPath: String? = null,
        val companionEnableValue: String = "",
        val companionDisableValue: String = ""
    )

    private val dischargeTargets = listOf(
        // MediaTek compound switches (VR-25 ACC pattern): set cmd_discharging=1 via current_cmd FIRST so
        // mtk_charger's 10s charger_routine_thread never resets en_power_path back to 1 mid-discharge.
        ChargeTarget(
            key = "/proc/mtk_battery_cmd/mtk_power_path",
            path = "/proc/mtk_battery_cmd/en_power_path",
            enableValue = "1",
            disableValue = "0",
            companionPath = "/proc/mtk_battery_cmd/current_cmd",
            companionEnableValue = "0 0",
            companionDisableValue = "0 1"
        ),
        ChargeTarget(
            key = "/sys/devices/platform/charger/mtk_power_path",
            path = "/sys/devices/platform/charger/en_power_path",
            enableValue = "1",
            disableValue = "0",
            companionPath = "/proc/mtk_battery_cmd/current_cmd",
            companionEnableValue = "0 0",
            companionDisableValue = "0 1"
        ),
        ChargeTarget("/proc/mtk_battery_cmd/en_power_path", "/proc/mtk_battery_cmd/en_power_path", "1", "0"),
        ChargeTarget("/sys/devices/platform/charger/en_power_path", "/sys/devices/platform/charger/en_power_path", "1", "0"),
        ChargeTarget("/sys/devices/platform/mt-battery/power_path_enable", "/sys/devices/platform/mt-battery/power_path_enable", "1", "0"),
        ChargeTarget("/sys/class/power_supply/mtk-master-charger/power_path_enable", "/sys/class/power_supply/mtk-master-charger/power_path_enable", "1", "0"),
        ChargeTarget("/sys/class/power_supply/battery/input_suspend", "/sys/class/power_supply/battery/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/qcom-battery/input_suspend", "/sys/class/qcom-battery/input_suspend", "0", "1"),
        ChargeTarget("/sys/kernel/debug/google_charger/input_suspend", "/sys/kernel/debug/google_charger/input_suspend", "0", "1"),
        ChargeTarget("/sys/devices/platform/soc/soc:google,charger/input_suspend", "/sys/devices/platform/soc/soc:google,charger/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/usb/input_suspend", "/sys/class/power_supply/usb/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/charger/input_suspend", "/sys/class/power_supply/charger/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/pc_port/input_suspend", "/sys/class/power_supply/pc_port/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/mtk-master-charger/input_suspend", "/sys/class/power_supply/mtk-master-charger/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/mtk_charger_type/input_suspend", "/sys/class/power_supply/mtk_charger_type/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/main/input_suspend", "/sys/class/power_supply/main/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/main-charger/input_suspend", "/sys/class/power_supply/main-charger/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/dc/input_suspend", "/sys/class/power_supply/dc/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/wireless/input_suspend", "/sys/class/power_supply/wireless/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/qpnp-smbcharger/input_suspend", "/sys/class/power_supply/qpnp-smbcharger/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/battery/battery_input_suspend", "/sys/class/power_supply/battery/battery_input_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/battery/batt_slate_mode", "/sys/class/power_supply/battery/batt_slate_mode", "0", "1"),
        ChargeTarget("/sys/class/power_supply/battery/charger.0/stop_charging_enable", "/sys/class/power_supply/battery/charger.0/stop_charging_enable", "0", "1"),
        // On some MediaTek kernels (e.g. begonia), current_cmd "1 1" acts as USB bypass (~0 mA) rather than true VBUS disconnect,
        // so keep it behind en_power_path and real input_suspend nodes.
        ChargeTarget("/proc/mtk_battery_cmd/current_cmd#discharge", "/proc/mtk_battery_cmd/current_cmd", "0 0", "1 1"),
        ChargeTarget("acc#discharge", path = null, enableValue = "-e", disableValue = "-d")
    )

    private val idleTargets = listOf(
        ChargeTarget("acc", path = null, enableValue = "-e", disableValue = "-d"),
        ChargeTarget("/sys/devices/platform/charger/bypass_charger", "/sys/devices/platform/charger/bypass_charger", "0", "1"),
        ChargeTarget("/sys/devices/platform/google,charger/charge_disable", "/sys/devices/platform/google,charger/charge_disable", "0", "1"),
        ChargeTarget("/sys/kernel/debug/google_charger/chg_suspend", "/sys/kernel/debug/google_charger/chg_suspend", "0", "1"),
        ChargeTarget("/sys/devices/platform/soc/soc:google,charger/charge_disable", "/sys/devices/platform/soc/soc:google,charger/charge_disable", "0", "1"),
        ChargeTarget("/sys/class/power_supply/mtk-master-charger/charging_enabled", "/sys/class/power_supply/mtk-master-charger/charging_enabled", "1", "0"),
        ChargeTarget("/sys/class/power_supply/mtk_charger_type/charging_enabled", "/sys/class/power_supply/mtk_charger_type/charging_enabled", "1", "0"),
        ChargeTarget("/sys/devices/platform/mt-battery/disable_charger", "/sys/devices/platform/mt-battery/disable_charger", "0", "1"),
        ChargeTarget("/proc/mtk_battery_cmd/current_cmd", "/proc/mtk_battery_cmd/current_cmd", "0 0", "0 1"),
        ChargeTarget("/sys/class/power_supply/battery/input_suspend", "/sys/class/power_supply/battery/input_suspend", "0", "1"),
        ChargeTarget("/sys/class/qcom-battery/charging_enabled", "/sys/class/qcom-battery/charging_enabled", "1", "0"),
        ChargeTarget("/sys/class/qcom-battery/restrict_chg", "/sys/class/qcom-battery/restrict_chg", "0", "1"),
        ChargeTarget("/sys/class/oplus_chg/battery/mmi_charging_enable", "/sys/class/oplus_chg/battery/mmi_charging_enable", "1", "0"),
        ChargeTarget("/sys/class/power_supply/battery/charging_enabled", "/sys/class/power_supply/battery/charging_enabled", "1", "0"),
        ChargeTarget("/sys/class/power_supply/usb/charging_enabled", "/sys/class/power_supply/usb/charging_enabled", "1", "0"),
        ChargeTarget("/sys/class/power_supply/main/charging_enabled", "/sys/class/power_supply/main/charging_enabled", "1", "0"),
        ChargeTarget("/sys/class/power_supply/charger/charging_enabled", "/sys/class/power_supply/charger/charging_enabled", "1", "0"),
        ChargeTarget("/sys/class/power_supply/battery/battery_charging_enabled", "/sys/class/power_supply/battery/battery_charging_enabled", "1", "0"),
        ChargeTarget("/sys/class/power_supply/battery/mmi_charging_enable", "/sys/class/power_supply/battery/mmi_charging_enable", "1", "0"),
        ChargeTarget("/sys/class/power_supply/battery/op_disable_charge", "/sys/class/power_supply/battery/op_disable_charge", "0", "1"),
        ChargeTarget("/sys/class/power_supply/battery/charge_disable", "/sys/class/power_supply/battery/charge_disable", "0", "1"),
        ChargeTarget("/sys/class/power_supply/battery/stop_charging_enable", "/sys/class/power_supply/battery/stop_charging_enable", "0", "1"),
        ChargeTarget("/sys/class/power_supply/battery/night_charging", "/sys/class/power_supply/battery/night_charging", "0", "1"),
        ChargeTarget("/sys/class/power_supply/battery/charging_suspend", "/sys/class/power_supply/battery/charging_suspend", "0", "1"),
        ChargeTarget("/sys/class/power_supply/battery/store_mode", "/sys/class/power_supply/battery/store_mode", "0", "1"),
        ChargeTarget("/sys/class/power_supply/battery/siop_level", "/sys/class/power_supply/battery/siop_level", "100", "0"),
        ChargeTarget("/sys/class/power_supply/battery_ext/smart_charging_interruption", "/sys/class/power_supply/battery_ext/smart_charging_interruption", "0", "1"),
        ChargeTarget("/sys/class/hw_power/charger/charge_data/enable_charger", "/sys/class/hw_power/charger/charge_data/enable_charger", "1", "0"),
        ChargeTarget("/sys/class/power_supply/hisi_battery/charging_enabled", "/sys/class/power_supply/hisi_battery/charging_enabled", "1", "0"),
        ChargeTarget("/sys/class/power_supply/battery/enable_charger", "/sys/class/power_supply/battery/enable_charger", "1", "0"),
        ChargeTarget("/sys/devices/platform/battery/ChargerEnable", "/sys/devices/platform/battery/ChargerEnable", "1", "0")
    )

    private fun buildTargetStep(target: ChargeTarget, enabled: Boolean): String {
        val path = target.path
        if (path != null) {
            val cp = target.companionPath
            if (cp != null) {
                return if (enabled) {
                    "if [ -e '$path' ] && [ -e '$cp' ] && echo '${target.enableValue}' > '$path' 2>/dev/null && echo '${target.companionEnableValue}' > '$cp' 2>/dev/null; then echo 'OK:${target.key}'; exit 0; fi"
                } else {
                    "if [ -e '$path' ] && [ -e '$cp' ] && echo '${target.companionDisableValue}' > '$cp' 2>/dev/null && echo '${target.disableValue}' > '$path' 2>/dev/null; then echo 'OK:${target.key}'; exit 0; fi"
                }
            }
            val value = if (enabled) target.enableValue else target.disableValue
            return "if [ -e '$path' ] && echo '$value' > '$path' 2>/dev/null; then echo 'OK:${target.key}'; exit 0; fi"
        }
        val findAcc = "ACC=\$(command -v acc || ([ -x /sbin/acc ] && echo /sbin/acc) || ([ -x /dev/.vr25/acc/acca ] && echo /dev/.vr25/acc/acca))"
        return if (target.key == "acc#discharge" && !enabled) {
            "$findAcc; if [ -n \"\$ACC\" ]; then \"\$ACC\" -s prioritize_batt_idle_mode=false >/dev/null 2>&1; if \"\$ACC\" -d >/dev/null 2>&1; then echo 'OK:${target.key}'; exit 0; fi; fi"
        } else {
            val flag = if (enabled) target.enableValue else target.disableValue
            "$findAcc; if [ -n \"\$ACC\" ] && \"\$ACC\" $flag >/dev/null 2>&1; then echo 'OK:${target.key}'; exit 0; fi"
        }
    }

    fun exec(cmd: String, timeoutSec: Long = 20): Pair<Int, String> {
        return try {
            val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            runCatching { proc.outputStream.close() }
            val sb = StringBuilder()
            val sbLock = Any()
            val reader = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                        var line = br.readLine()
                        while (line != null) {
                            synchronized(sbLock) {
                                val remaining = MAX_EXEC_OUTPUT_CHARS - sb.length
                                if (remaining > 0) {
                                    if (line.length + 1 <= remaining) {
                                        sb.append(line).append('\n')
                                    } else {
                                        sb.append(line, 0, remaining)
                                    }
                                }
                            }
                            line = br.readLine()
                        }
                    }
                }
            }
            reader.start()
            val ok = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!ok) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                reader.join(1000)
                val out = synchronized(sbLock) { sb.toString() }
                return -1 to (out + "\n[TIMEOUT]")
            }
            reader.join(2000)
            if (reader.isAlive) {
                runCatching { proc.inputStream.close() }
                reader.join(500)
            }
            val out = synchronized(sbLock) { sb.toString().trimEnd() }
            proc.exitValue() to out
        } catch (e: Exception) {
            -1 to "EXCEPTION: ${e.message}"
        }
    }

    internal fun buildChargeControlScript(
        enabled: Boolean,
        skipTargets: Set<String> = emptySet(),
        preferredTarget: String? = null,
        mode: ChargeControlMode = ChargeControlMode.IDLE
    ): String {
        val baseTargets = when (mode) {
            ChargeControlMode.DISCHARGE -> dischargeTargets
            ChargeControlMode.IDLE -> idleTargets
        }
        val otherTargets = when (mode) {
            ChargeControlMode.DISCHARGE -> idleTargets
            ChargeControlMode.IDLE -> dischargeTargets
        }
        val ordered = if (preferredTarget != null) {
            val preferred = baseTargets.firstOrNull { it.key == preferredTarget }
                ?: if (enabled) otherTargets.firstOrNull { it.key == preferredTarget } else null
            if (preferred != null) {
                listOf(preferred) + baseTargets.filter { it.key != preferred.key }
            } else {
                baseTargets
            }
        } else {
            baseTargets
        }
        val steps = ordered
            .filter { it.key !in skipTargets }
            .map { buildTargetStep(it, enabled) } +
            "echo 'FAIL'; exit 1"
        return steps.joinToString("; ")
    }

    /** Safely toggles charging via ACC or known MediaTek/Xiaomi sysfs/proc nodes in a single su invocation. */
    fun setChargingEnabled(
        enabled: Boolean,
        skipTargets: Set<String> = emptySet(),
        preferredTarget: String? = null,
        mode: ChargeControlMode = ChargeControlMode.IDLE
    ): Pair<Boolean, String> {
        val script = buildChargeControlScript(enabled, skipTargets, preferredTarget, mode)
        val (code, out) = exec(script, 10)
        val okLine = out.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("OK:") }
        if (code == 0 && okLine != null) {
            return true to okLine.removePrefix("OK:")
        }
        return false to "supported charge control node not found"
    }

    internal fun buildRestoreAllChargingScript(): String {
        val seenPaths = LinkedHashSet<String>()
        val steps = mutableListOf("RESTORED=\"\"")
        val allTargets = dischargeTargets + idleTargets
        for (t in allTargets) {
            val path = t.path
            if (path != null) {
                if (seenPaths.add(path)) {
                    steps.add("if [ -e '$path' ] && echo '${t.enableValue}' > '$path' 2>/dev/null; then RESTORED=\"\$RESTORED ${t.key}\"; fi")
                }
                val cp = t.companionPath
                if (cp != null && seenPaths.add(cp)) {
                    steps.add("if [ -e '$cp' ] && echo '${t.companionEnableValue}' > '$cp' 2>/dev/null; then RESTORED=\"\$RESTORED $cp\"; fi")
                }
            }
        }
        val findAcc = "ACC=\$(command -v acc || ([ -x /sbin/acc ] && echo /sbin/acc) || ([ -x /dev/.vr25/acc/acca ] && echo /dev/.vr25/acc/acca))"
        steps.add("$findAcc; if [ -n \"\$ACC\" ] && \"\$ACC\" -e >/dev/null 2>&1; then RESTORED=\"\$RESTORED acc\"; fi")
        steps.add("if [ -n \"\$RESTORED\" ]; then echo \"OK:\$RESTORED\"; exit 0; else echo 'FAIL'; exit 1; fi")
        return steps.joinToString("; ")
    }

    /**
     * Resets EVERY known charging-gate sysfs/proc node in a single su call so a latched node
     * (e.g. MediaTek en_power_path=0 alongside current_cmd) can never leave the phone discharging.
     */
    fun restoreAllChargingNodes(): Pair<Boolean, String> {
        val (code, out) = exec(buildRestoreAllChargingScript(), 10)
        val okLine = out.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("OK:") }
        if (code == 0 && okLine != null) {
            return true to okLine.removePrefix("OK:").trim()
        }
        return false to "supported charge control node not found"
    }

    fun resetLearnedBatteryCalibration() {
        observedChargingSign = 0
        observedCurrentUnit = ChargeCompatConstants.UNIT_UNKNOWN
        lastSignAnchorPct = -1
        lastSignAnchorRaw = 0
    }

    fun seedLearnedBatteryCalibration(unit: String, polarity: String) {
        if (unit == ChargeCompatConstants.UNIT_UA || unit == ChargeCompatConstants.UNIT_MA) {
            observedCurrentUnit = unit
        }
        when (polarity) {
            ChargeCompatConstants.POLARITY_INVERTED -> observedChargingSign = -1
            ChargeCompatConstants.POLARITY_NORMAL -> observedChargingSign = 1
        }
        lastSignAnchorPct = -1
        lastSignAnchorRaw = 0
    }

    fun detectedCurrentUnit(): String = observedCurrentUnit

    fun learnedPolarity(): String = when {
        observedChargingSign < 0 -> ChargeCompatConstants.POLARITY_INVERTED
        observedChargingSign > 0 -> ChargeCompatConstants.POLARITY_NORMAL
        else -> ChargeCompatConstants.POLARITY_UNKNOWN
    }

    fun detectedPolarity(): String = when {
        observedChargingSign < 0 -> ChargeCompatConstants.POLARITY_INVERTED
        observedChargingSign > 0 -> ChargeCompatConstants.POLARITY_NORMAL
        SharedHelpers.isMediaTekHal() -> ChargeCompatConstants.POLARITY_INVERTED
        else -> ChargeCompatConstants.POLARITY_NORMAL
    }

    fun chargingCurrentSign(): Int = when {
        observedChargingSign != 0 -> observedChargingSign
        SharedHelpers.isMediaTekHal() -> -1
        else -> 1
    }

    internal fun observeChargingSign(
        status: Int,
        currentNowUa: Int,
        chargeLimitPaused: Boolean = false,
        plugged: Boolean? = null,
        batteryPct: Int = -1,
        isMediaTekDefault: Boolean = SharedHelpers.isMediaTekHal()
    ) {
        if (currentNowUa == Int.MIN_VALUE) return
        val isDis = status == BatteryManager.BATTERY_STATUS_DISCHARGING
        val isNotCharging = status == BatteryManager.BATTERY_STATUS_NOT_CHARGING
        val isChg = !chargeLimitPaused && status == BatteryManager.BATTERY_STATUS_CHARGING && plugged != false
        val nextUnit = ChargeCompatEngine.inferCurrentUnit(currentNowUa, observedCurrentUnit, isChg, isDis)
        if (nextUnit != ChargeCompatConstants.UNIT_UNKNOWN) observedCurrentUnit = nextUnit
        val isMaUnit = observedCurrentUnit == ChargeCompatConstants.UNIT_MA
        val disThreshold = if (isMaUnit) 50 else 50_000
        val chgThreshold = if (isMaUnit) 500 else 500_000
        val deltaChgThreshold = if (isMaUnit) 100 else 100_000
        val mag = abs(currentNowUa.toLong())

        // Ground truth #1: physically unplugged phone can only discharge.
        if (plugged == false && mag >= disThreshold) {
            observedChargingSign = if (currentNowUa > 0) -1 else 1
            if (batteryPct in 1..100) {
                lastSignAnchorPct = batteryPct
                lastSignAnchorRaw = currentNowUa
            }
            return
        }

        // Ground truth #2: actual battery percentage delta (+1% = charging, -1% = discharging)
        // overrides any previously corrupted polarity across all OEMs.
        if (batteryPct in 1..100 && mag >= disThreshold) {
            val prevPct = lastSignAnchorPct
            val prevRaw = lastSignAnchorRaw
            if (prevPct !in 1..100 || prevRaw == 0 || (prevRaw > 0) != (currentNowUa > 0)) {
                lastSignAnchorPct = batteryPct
                lastSignAnchorRaw = currentNowUa
            } else if (batteryPct <= prevPct - 1) {
                observedChargingSign = if (currentNowUa > 0) -1 else 1
                lastSignAnchorPct = batteryPct
                lastSignAnchorRaw = currentNowUa
                return
            } else if (batteryPct >= prevPct + 1 && plugged != false && !isDis && !isNotCharging && mag >= deltaChgThreshold) {
                observedChargingSign = if (currentNowUa < 0) -1 else 1
                lastSignAnchorPct = batteryPct
                lastSignAnchorRaw = currentNowUa
                return
            }
        }

        // Ground truth #3: kernel reports DISCHARGING (or NOT_CHARGING while we explicitly paused charging).
        if (((isDis && (plugged != true || chargeLimitPaused)) || (isNotCharging && chargeLimitPaused)) && mag >= disThreshold) {
            observedChargingSign = if (currentNowUa > 0) -1 else 1
            if (batteryPct in 1..100) {
                lastSignAnchorPct = batteryPct
                lastSignAnchorRaw = currentNowUa
            }
            return
        }

        // Careful cold-start charging observation: never flip a MediaTek phone to NORMAL on a single
        // plugged-in CHARGING spike (MIUI can report status=CHARGING during load/power-path transitions).
        if (isChg && mag >= chgThreshold) {
            val candidateSign = if (currentNowUa < 0) -1 else 1
            if (isMediaTekDefault && candidateSign > 0) return
            observedChargingSign = candidateSign
        }
    }

    private fun readSysfsCurrentNow(): Int? {
        val (code, out) = exec(
            "for p in /sys/class/power_supply/battery/current_now /sys/class/power_supply/bms/current_now " +
                "/sys/class/power_supply/maxfg/current_now /sys/class/power_supply/maxfg_base/current_now " +
                "/sys/class/power_supply/hisi_battery/current_now /sys/class/power_supply/Battery/current_now " +
                "/sys/class/power_supply/battery/current_avg; do " +
                "if [ -r \"\$p\" ]; then cat \"\$p\" 2>/dev/null; exit 0; fi; done; exit 1",
            timeoutSec = 2
        )
        if (code != 0) return null
        return out.lineSequence().firstOrNull()?.trim()?.toIntOrNull()
    }

    /**
     * Reads normalized signed battery current (+mA charging, -mA discharging, 0 mA USB bypass)
     * with automatic µA/mA scaling, polarity learning, and sysfs fallback when BatteryManager returns Int.MIN_VALUE.
     */
    fun readBatteryCurrentSnapshot(
        context: Context,
        profile: ChargeControlProfile = ChargeControlProfile(),
        chargeLimitPaused: Boolean = false
    ): BatteryCurrentReading {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val bmRaw = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: Int.MIN_VALUE
        val (raw, source) = if (bmRaw != Int.MIN_VALUE) {
            bmRaw to "battery_manager"
        } else {
            val sysfs = readSysfsCurrentNow()
            if (sysfs != null) sysfs to "sysfs" else null to "none"
        }
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = intent?.let { it.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0 }
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else -1
        if (raw != null) observeChargingSign(status, raw, chargeLimitPaused, plugged = plugged, batteryPct = pct)
        val normMa = raw?.let {
            ChargeCompatEngine.normalizeCurrentToMa(
                rawValue = it,
                unitSetting = profile.currentUnitScale,
                detectedUnit = observedCurrentUnit,
                polaritySetting = profile.currentPolarity,
                detectedPolarity = learnedPolarity(),
                defaultInverted = SharedHelpers.isMediaTekHal()
            )
        }
        val flow = ChargeCompatEngine.classifyCurrentFlow(
            normalizedMa = normMa,
            statusDischarging = status == BatteryManager.BATTERY_STATUS_DISCHARGING,
            statusCharging = status == BatteryManager.BATTERY_STATUS_CHARGING,
            plugged = plugged
        )
        return BatteryCurrentReading(
            rawValue = raw,
            normalizedMa = normMa,
            flow = flow,
            detectedUnit = observedCurrentUnit,
            detectedPolarity = detectedPolarity(),
            source = source,
            learnedPolarity = learnedPolarity(),
            plugged = plugged
        )
    }

    fun readBatteryCurrentMa(context: Context, chargeLimitPaused: Boolean = false): Int? =
        readBatteryCurrentSnapshot(context, ChargeControlProfile(), chargeLimitPaused).normalizedMa

    fun isDischargingNow(
        context: Context,
        chargeLimitPaused: Boolean = false,
        profile: ChargeControlProfile = ChargeControlProfile(),
        vbusWasPlugged: Boolean = false
    ): Boolean {
        val snap = readBatteryCurrentSnapshot(context, profile, chargeLimitPaused)
        if (snap.flow == CurrentFlow.DISCHARGING) return true
        // Physical VBUS disconnect (plugged: true -> false) proves power-path cutoff even while fuel gauge settles.
        if (vbusWasPlugged && snap.plugged == false && (snap.normalizedMa == null || snap.normalizedMa <= 5)) {
            return true
        }
        return false
    }

    /** Single read-only root scan discovering all available writable charge-control sysfs/proc nodes and ACC. */
    fun probeChargeCapabilities(
        context: Context,
        profile: ChargeControlProfile = ChargeControlProfile(),
        chargeLimitPaused: Boolean = false
    ): ChargeCapabilities {
        val socMfg = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER.orEmpty() else ""
        val socModel = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.orEmpty() else ""
        val socFamily = AudioCompatEngine.detectSocFamily(
            hardware = Build.HARDWARE.orEmpty(),
            board = Build.BOARD.orEmpty(),
            socManufacturer = socMfg,
            socModel = socModel
        )
        val romFamily = SharedHelpers.detectRomFamily()
        val seenIds = LinkedHashSet<String>()
        val probeList = mutableListOf<Pair<ChargeTarget, String>>()
        for (t in dischargeTargets) {
            if (seenIds.add(t.key)) probeList.add(t to if (t.path == null) ChargeCompatConstants.KIND_ACC else ChargeCompatConstants.KIND_DISCHARGE)
        }
        for (t in idleTargets) {
            if (seenIds.add(t.key)) probeList.add(t to if (t.path == null) ChargeCompatConstants.KIND_ACC else ChargeCompatConstants.KIND_BYPASS)
        }
        val script = buildString {
            append("echo __ROOT_OK__; ")
            for ((t, kind) in probeList) {
                val p = t.path
                val cp = t.companionPath
                if (p != null && cp != null) {
                    append("if [ -e '$p' ] && [ -e '$cp' ]; then W=0; [ -w '$p' ] && [ -w '$cp' ] && W=1; V=\$(head -n 1 '$p' 2>/dev/null | tr '\\r\\n' ' ' | cut -c1-20); echo \"NODE|${t.key}|$kind|$p+$cp|\$W|\$V\"; fi; ")
                } else if (p != null) {
                    append("if [ -e '$p' ]; then W=0; [ -w '$p' ] && W=1; V=\$(head -n 1 '$p' 2>/dev/null | tr '\\r\\n' ' ' | cut -c1-20); echo \"NODE|${t.key}|$kind|$p|\$W|\$V\"; fi; ")
                } else {
                    append("ACC=\$(command -v acc || ([ -x /sbin/acc ] && echo /sbin/acc) || ([ -x /dev/.vr25/acc/acca ] && echo /dev/.vr25/acc/acca)); ")
                    append("if [ -n \"\$ACC\" ]; then echo \"NODE|${t.key}|$kind|acc|1|installed\"; fi; ")
                }
            }
        }
        val (code, out) = exec(script, timeoutSec = 5)
        val rootOk = code == 0 && out.contains("__ROOT_OK__")
        val nodes = mutableListOf<ChargeNodeInfo>()
        if (rootOk) {
            for (line in out.lineSequence()) {
                if (!line.startsWith("NODE|")) continue
                val parts = line.split('|')
                if (parts.size < 6) continue
                nodes.add(
                    ChargeNodeInfo(
                        id = parts[1].trim(),
                        kind = parts[2].trim(),
                        path = parts[3].trim(),
                        writable = parts[4].trim() == "1",
                        currentRawValue = parts[5].trim()
                    )
                )
            }
        }
        val reading = readBatteryCurrentSnapshot(context, profile, chargeLimitPaused = chargeLimitPaused)
        return ChargeCapabilities(
            deviceModel = Build.MODEL.orEmpty(),
            manufacturer = Build.MANUFACTURER.orEmpty(),
            socFamily = socFamily,
            romFamily = romFamily,
            sdkInt = Build.VERSION.SDK_INT,
            rootAvailable = rootOk,
            currentNowSource = reading.source,
            detectedCurrentUnit = reading.detectedUnit,
            detectedPolarity = reading.detectedPolarity,
            availableNodes = nodes,
            probedAtMs = System.currentTimeMillis()
        )
    }

    /** Applies a single known charge target key without falling through to other nodes. */
    fun applyChargeTarget(targetKey: String, enabled: Boolean): Boolean {
        val target = (dischargeTargets + idleTargets).firstOrNull { it.key == targetKey } ?: return false
        val script = "${buildTargetStep(target, enabled)}; echo 'FAIL'; exit 1"
        val (code, out) = exec(script, 8)
        return code == 0 && out.lineSequence().any { it.trim().startsWith("OK:") }
    }

    /**
     * Benchmarks writable charge-control nodes sequentially (clean restore -> write -> settle -> measure)
     * and returns updated capabilities plus the strongest verified discharge (or cleanest bypass) profile.
     * Early-stops once a Tier-1 physical VBUS-disconnect discharge node verifies so tuning finishes in ~4-5s,
     * and keeps the winning node engaged without toggling VBUS back on when [keepWinnerApplied] is true.
     */
    suspend fun autoTuneChargeNodes(
        context: Context,
        profile: ChargeControlProfile,
        keepWinnerApplied: Boolean = false,
        delayFn: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        onProgress: (tested: Int, total: Int, nodeLabel: String) -> Unit = { _, _, _ -> }
    ): ChargeAutoTuneResult {
        val evalProfile = profile.copy(
            currentUnitScale = ChargeCompatConstants.UNIT_AUTO,
            currentPolarity = ChargeCompatConstants.POLARITY_AUTO
        )
        val initialCaps = probeChargeCapabilities(context, evalProfile, chargeLimitPaused = false)
        val candidates = initialCaps.writableNodes().take(8)
        if (candidates.isEmpty()) {
            return ChargeAutoTuneResult(
                capabilities = initialCaps,
                bestProfile = ChargeCompatEngine.pickBestAutoTuneProfile(initialCaps.availableNodes, profile)
            )
        }
        val testedById = LinkedHashMap<String, Triple<String, Int?, Boolean>>()
        var baselinePlugged: Boolean? = null
        var lastAppliedNodeId: String? = null
        var keptEngaged = false
        var bestProfileResult: ChargeControlProfile? = null
        var updatedCapsResult: ChargeCapabilities? = null
        var winnerOutcomeResult = ""
        try {
            // Give MediaTek/OEM charger daemons enough time (1.2-2.4s) to cleanly restore VBUS before node #1,
            // preventing a stale latched node from causing try #1 to miss en_power_path.
            restoreAllChargingNodes()
            delayFn(1_200L)
            var baseSnap = readBatteryCurrentSnapshot(context, evalProfile, chargeLimitPaused = false)
            if (baseSnap.plugged != true) {
                delayFn(1_200L)
                baseSnap = readBatteryCurrentSnapshot(context, evalProfile, chargeLimitPaused = false)
            }
            baselinePlugged = baseSnap.plugged
            for ((idx, node) in candidates.withIndex()) {
                onProgress(idx + 1, candidates.size, node.shortLabel())
                if (idx > 0) {
                    restoreAllChargingNodes()
                    lastAppliedNodeId = null
                    delayFn(1_000L)
                    if (baselinePlugged == true &&
                        readBatteryCurrentSnapshot(context, evalProfile, chargeLimitPaused = false).plugged != true
                    ) {
                        delayFn(1_000L)
                    }
                }
                val wrote = applyChargeTarget(node.id, enabled = false)
                if (!wrote) {
                    testedById[node.id] = Triple("failed", null, false)
                } else {
                    lastAppliedNodeId = node.id
                    delayFn(2_500L)
                    var snap = readBatteryCurrentSnapshot(context, evalProfile, chargeLimitPaused = true)
                    var vbusCut = baselinePlugged == true && snap.plugged == false
                    if (snap.flow != CurrentFlow.DISCHARGING && !vbusCut) {
                        delayFn(2_000L)
                        snap = readBatteryCurrentSnapshot(context, evalProfile, chargeLimitPaused = true)
                        vbusCut = baselinePlugged == true && snap.plugged == false
                    }
                    val outcome = ChargeCompatEngine.classifyAutoTuneOutcome(snap.flow, snap.normalizedMa, vbusDisconnected = vbusCut)
                    testedById[node.id] = Triple(outcome, snap.normalizedMa, vbusCut)
                    // Tier-1 physical VBUS disconnect on a highest-priority discharge target cannot be outranked:
                    // stop immediately so auto-tune finishes in ~4-5s without hammering remaining bypass nodes.
                    if (outcome == "discharge" && vbusCut && node.kind == ChargeCompatConstants.KIND_DISCHARGE) {
                        break
                    }
                }
            }
            val updatedNodes = initialCaps.availableNodes.map { node ->
                val measured = testedById[node.id]
                if (measured != null) {
                    node.copy(
                        verifiedOutcome = measured.first,
                        measuredMa = measured.second,
                        vbusCut = measured.third
                    )
                } else {
                    node
                }
            }
            updatedCapsResult = initialCaps.copy(
                availableNodes = updatedNodes,
                probedAtMs = System.currentTimeMillis()
            )
            val best = ChargeCompatEngine.pickBestAutoTuneProfile(updatedNodes, evalProfile)
            bestProfileResult = best
            winnerOutcomeResult = updatedNodes.firstOrNull { it.id == best.preferredNodeId }?.verifiedOutcome.orEmpty()
            keptEngaged = keepWinnerApplied &&
                baselinePlugged == true &&
                best.preferredNodeId.isNotBlank() &&
                best.preferredNodeId == lastAppliedNodeId &&
                (winnerOutcomeResult == "discharge" || winnerOutcomeResult == "bypass")
        } finally {
            if (!keptEngaged) {
                runCatching { restoreAllChargingNodes() }
                // Let OEM charger daemon (e.g. mtk_charger) settle and publish plugged=true before applying the winner.
                runCatching {
                    delayFn(1_500L)
                    if (baselinePlugged == true &&
                        readBatteryCurrentSnapshot(context, evalProfile, chargeLimitPaused = false).plugged != true
                    ) {
                        delayFn(1_200L)
                    }
                }
            }
        }
        return ChargeAutoTuneResult(
            capabilities = updatedCapsResult ?: initialCaps,
            bestProfile = bestProfileResult ?: ChargeCompatEngine.pickBestAutoTuneProfile(initialCaps.availableNodes, evalProfile),
            winnerKeptEngaged = keptEngaged,
            winnerOutcome = winnerOutcomeResult
        )
    }
}
