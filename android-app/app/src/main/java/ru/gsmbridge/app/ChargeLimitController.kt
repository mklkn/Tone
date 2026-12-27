package ru.gsmbridge.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

data class ChargeToggleResult(
    val ok: Boolean,
    val enabled: Boolean,
    val state: String,
    val detail: String = ""
)

/**
 * Manages the 60-80% battery charge limit cycle (VBUS discharge with bypass/idle fallback).
 * Serializes all state transitions via [mutex] and requires [plugged] before pausing at >=80%.
 */
class ChargeLimitController(
    private val isEnabled: () -> Boolean,
    private val setEnabledConfig: (Boolean) -> Unit,
    initialPaused: Boolean? = null,
    initialMode: String = "",
    initialLastTarget: String? = null,
    initialUnsupported: Boolean = false,
    initialBootCount: Int = -1,
    currentBootCount: Int = -1,
    private val onBootCountChanged: (Int) -> Unit = {},
    private val persistState: (paused: Boolean?, mode: String, target: String?) -> Unit = { _, _, _ -> },
    private val onUnsupportedChanged: (Boolean) -> Unit = {},
    private val setCharging: (
        enabled: Boolean,
        skipTargets: Set<String>,
        preferredTarget: String?,
        mode: ChargeControlMode
    ) -> Pair<Boolean, String>,
    private val isDischargingNow: () -> Boolean,
    private val restoreAllCharging: (() -> Pair<Boolean, String>)? = null,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val onLog: (String) -> Unit = {}
) {
    private val mutex = Mutex()
    private val ineffectiveDischargeTargets = ConcurrentHashMap.newKeySet<String>()
    private val ineffectiveChargeTargets = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var pendingDischargeTarget: String? = null
    @Volatile private var idleUpgradeAttempted: Boolean = false
    @Volatile private var lastErrorDetail: String = ""
    @Volatile private var lastRestoreOk: Boolean = true
    @Volatile private var lastRestoreDetail: String = ""

    @Volatile var paused: Boolean? = initialPaused
        private set
    @Volatile var mode: String = initialMode
        private set
    @Volatile private var restoreControlMode: ChargeControlMode =
        if (initialMode == "idle") ChargeControlMode.IDLE else ChargeControlMode.DISCHARGE
    @Volatile var lastTarget: String? = initialLastTarget
        private set
    @Volatile var unsupported: Boolean = initialUnsupported
        private set

    /** True whenever charging is actively paused OR a 4s discharge verification probe is in flight. */
    val isPauseOrProbing: Boolean
        get() = paused == true || pendingDischargeTarget != null

    init {
        if (currentBootCount > 0 && initialBootCount != currentBootCount) {
            onBootCountChanged(currentBootCount)
            // After a device reboot mid-discharge, kernel /proc and /sys nodes reset to charging:
            // clear persisted paused state so the next 80% tick won't falsely blacklist a working node.
            if (initialBootCount > 0 && paused == true) {
                paused = null
                mode = ""
                lastTarget = null
                save()
            }
        }
    }

    fun resetSupport() {
        unsupported = false
        onUnsupportedChanged(false)
    }

    private fun markUnsupported() {
        unsupported = true
        onUnsupportedChanged(true)
    }

    private fun save() {
        persistState(paused, mode, lastTarget)
    }

    suspend fun setEnabled(
        enabled: Boolean,
        batteryPct: Int,
        plugged: Boolean,
        activelyCharging: Boolean
    ): ChargeToggleResult = mutex.withLock {
        val prevMode = mode
        val wasPaused = paused == true
        lastErrorDetail = ""
        lastRestoreOk = true
        lastRestoreDetail = ""
        setEnabledConfig(enabled)
        resetSupport()
        ineffectiveDischargeTargets.clear()
        ineffectiveChargeTargets.clear()
        idleUpgradeAttempted = false
        if (!enabled && !wasPaused) {
            mode = ""
        }
        checkLocked(batteryPct, plugged, activelyCharging, prevModeOverride = if (!enabled) prevMode else null)
        if (enabled) {
            if (unsupported) {
                setEnabledConfig(false)
                ChargeToggleResult(
                    ok = false,
                    enabled = false,
                    state = "unsupported",
                    detail = lastErrorDetail.ifBlank { "unsupported" }
                )
            } else {
                val state = when {
                    paused == true && mode == "discharge" -> "discharge"
                    paused == true && mode == "idle" -> "idle"
                    else -> "armed"
                }
                ChargeToggleResult(ok = true, enabled = true, state = state)
            }
        } else {
            if (wasPaused && !lastRestoreOk) {
                ChargeToggleResult(
                    ok = false,
                    enabled = false,
                    state = "restore_failed",
                    detail = lastRestoreDetail.ifBlank { "restore_failed" }
                )
            } else {
                ChargeToggleResult(
                    ok = true,
                    enabled = false,
                    state = if (wasPaused) "restored" else "disabled"
                )
            }
        }
    }

    suspend fun check(batteryPct: Int, plugged: Boolean, activelyCharging: Boolean) {
        mutex.withLock {
            checkLocked(batteryPct, plugged, activelyCharging)
        }
    }

    fun restoreOnServiceDestroy(serviceEnabled: Boolean) {
        val pending = pendingDischargeTarget
        val shouldRestorePaused = paused == true && (!serviceEnabled || !isEnabled())
        if (pending == null && !shouldRestorePaused) return
        pendingDischargeTarget = null
        val prevControlMode = restoreControlMode
        val pref = lastTarget
        val skip = ineffectiveChargeTargets.toSet()
        if (shouldRestorePaused) {
            paused = false
            mode = ""
            lastTarget = null
            save()
        }
        Thread {
            val allFn = restoreAllCharging
            if (allFn != null) {
                runCatching { allFn.invoke() }
                return@Thread
            }
            if (pending != null) {
                runCatching { setCharging(true, emptySet(), pending, ChargeControlMode.DISCHARGE) }
            }
            if (shouldRestorePaused && (pending == null || pref == null || pref != pending)) {
                val firstMode = prevControlMode
                val secondMode = if (firstMode == ChargeControlMode.IDLE) ChargeControlMode.DISCHARGE else ChargeControlMode.IDLE
                runCatching {
                    val (ok, _) = setCharging(true, skip, pref, firstMode)
                    if (!ok || pref == null) {
                        setCharging(true, skip, pref, secondMode)
                    }
                }
            }
        }.start()
    }

    private suspend fun tryVerifiedDischarge(preferredTarget: String?): String? {
        val (disOk, disTarget) = setCharging(
            false,
            ineffectiveDischargeTargets,
            preferredTarget,
            ChargeControlMode.DISCHARGE
        )
        if (!disOk) return null
        pendingDischargeTarget = disTarget
        try {
            delayFn(4_000L)
        } catch (ce: CancellationException) {
            val toRevert = pendingDischargeTarget
            pendingDischargeTarget = null
            if (toRevert != null) {
                runCatching { setCharging(true, emptySet(), toRevert, ChargeControlMode.DISCHARGE) }
            }
            throw ce
        }
        pendingDischargeTarget = null
        if (isDischargingNow()) {
            return disTarget
        }
        runCatching { setCharging(true, emptySet(), disTarget, ChargeControlMode.DISCHARGE) }
        ineffectiveDischargeTargets.add(disTarget)
        return null
    }

    private suspend fun checkLocked(
        batteryPct: Int,
        plugged: Boolean,
        activelyCharging: Boolean,
        prevModeOverride: String? = null
    ) {
        if (!isEnabled()) {
            if (paused == true) {
                val allFn = restoreAllCharging
                val (ok, detail) = if (allFn != null) {
                    allFn.invoke()
                } else {
                    val firstMode = when (prevModeOverride) {
                        "idle" -> ChargeControlMode.IDLE
                        "discharge" -> restoreControlMode
                        else -> restoreControlMode
                    }
                    val secondMode = if (firstMode == ChargeControlMode.IDLE) ChargeControlMode.DISCHARGE else ChargeControlMode.IDLE
                    val target = lastTarget
                    val (ok1, detail1) = setCharging(true, ineffectiveChargeTargets, target, firstMode)
                    if (ok1 && target != null) {
                        ok1 to detail1
                    } else {
                        val (ok2, detail2) = setCharging(true, ineffectiveChargeTargets, target, secondMode)
                        if (ok1) ok1 to detail1 else ok2 to detail2
                    }
                }
                lastRestoreOk = ok
                lastRestoreDetail = detail
                if (ok) {
                    paused = false
                    mode = ""
                    lastTarget = null
                    save()
                    onLog("Charge limit disabled — charging restored ($detail)")
                } else {
                    onLog("Charge limit disable restore failed (will retry): $detail")
                }
            } else if (mode.isNotEmpty()) {
                mode = ""
                save()
            }
            return
        }
        if (unsupported || batteryPct <= 0) return

        // After an upgrade/restart mid-discharge (61..79%), recover active discharge state if not yet persisted.
        if (plugged && batteryPct in 61..79 && paused == null && !activelyCharging && isDischargingNow()) {
            paused = true
            if (mode.isBlank()) mode = "discharge"
            save()
            onLog("Charge limit recovered mid-discharge: $batteryPct% ($mode)")
            return
        }

        if (plugged && batteryPct >= 80 && (paused != true || activelyCharging)) {
            if (paused == true && activelyCharging) {
                lastTarget?.let {
                    if (mode == "discharge") ineffectiveDischargeTargets.add(it)
                    else ineffectiveChargeTargets.add(it)
                }
                lastTarget = null
            }
            // Prefer true VBUS input-suspend (discharge 80% -> 60% while plugged), verified via current_now/status.
            val disTarget = tryVerifiedDischarge(if (mode == "discharge") lastTarget else null)
            if (disTarget != null) {
                paused = true
                mode = "discharge"
                restoreControlMode = ChargeControlMode.DISCHARGE
                lastTarget = disTarget
                save()
                onLog("Charge limit (80->60% discharge): $batteryPct% ($disTarget)")
                return
            }
            val (idleOk, idleTarget) = setCharging(
                false,
                ineffectiveChargeTargets,
                if (restoreControlMode == ChargeControlMode.IDLE) lastTarget else null,
                ChargeControlMode.IDLE
            )
            if (idleOk) {
                paused = true
                restoreControlMode = ChargeControlMode.IDLE
                mode = if (isDischargingNow()) "discharge" else "idle"
                lastTarget = idleTarget
                idleUpgradeAttempted = false
                save()
                onLog("Charge limit (${if (mode == "discharge") "80->60% discharge via idle node" else "bypass/idle"}): $batteryPct% ($idleTarget)")
            } else {
                lastErrorDetail = idleTarget
                markUnsupported()
                onLog("Charge limit not supported on this kernel: $idleTarget")
            }
        } else if (paused == true && mode == "idle" && batteryPct > 60 && !activelyCharging) {
            if (plugged && batteryPct in 65..80 && ineffectiveDischargeTargets.isEmpty() && !idleUpgradeAttempted) {
                idleUpgradeAttempted = true
                val disTarget = tryVerifiedDischarge(null)
                if (disTarget != null) {
                    mode = "discharge"
                    restoreControlMode = ChargeControlMode.DISCHARGE
                    lastTarget = disTarget
                    save()
                    onLog("Charge limit upgraded idle->discharge: $batteryPct% ($disTarget)")
                    return
                }
            }
            // Some kernels (e.g. MediaTek) drain the battery even on an IDLE sysfs node — report honest discharge mode
            // while preserving ChargeControlMode.IDLE so resume at <=60% writes back to the exact same node.
            if (isDischargingNow() || batteryPct <= 78) {
                mode = "discharge"
                save()
                onLog("Charge limit: idle node actively discharging ($batteryPct%) -> reporting discharge")
            }
        } else if (
            batteryPct <= 60 && (
                paused == true ||
                    (plugged && paused == null && !activelyCharging) ||
                    (plugged && batteryPct <= 58 && isDischargingNow())
            )
        ) {
            val allFn = restoreAllCharging
            val (ok, target) = if (allFn != null) {
                allFn.invoke()
            } else {
                val firstMode = restoreControlMode
                val secondMode = if (firstMode == ChargeControlMode.IDLE) ChargeControlMode.DISCHARGE else ChargeControlMode.IDLE
                val (ok1, target1) = setCharging(true, ineffectiveChargeTargets, lastTarget, firstMode)
                if (ok1) ok1 to target1 else setCharging(true, ineffectiveChargeTargets, lastTarget, secondMode)
            }
            if (ok) {
                paused = false
                idleUpgradeAttempted = false
                lastTarget = target
                save()
                onLog("Charge limit: $batteryPct% -> resumed charging ($target)")
            } else {
                // Never markUnsupported() on a transient su failure while resuming charging:
                // keep retrying on subsequent 20s ticks so a 24/7 server can never drain to 0%.
                onLog("Charge limit resume failed (will retry): $target")
            }
        }
    }
}
