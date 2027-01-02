package ru.gsmbridge.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.gsmbridge.shared.ChargeCompatConstants
import ru.gsmbridge.shared.ChargeCompatEngine
import ru.gsmbridge.shared.ChargeControlProfile
import ru.gsmbridge.shared.CurrentFlow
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
    private val profileProvider: () -> ChargeControlProfile = { ChargeControlProfile() },
    private val currentReadingProvider: (() -> Pair<Int?, CurrentFlow>)? = null,
    private val batteryStateProvider: (() -> Triple<Int, Boolean, Boolean>)? = null,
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
    @Volatile private var consecutiveStallTicks: Int = 0
    @Volatile private var consecutiveBypassTicksInDischarge: Int = 0
    @Volatile private var consecutiveDriftTicks: Int = 0
    @Volatile private var consecutiveIdleRetryTicks: Int = 0
    @Volatile var exclusiveBusy: Boolean = false
        private set
    @Volatile var stallRecoveriesCount: Int = 0
        private set
    val lastError: String get() = lastErrorDetail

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

    /** Adopts a charge-control target that auto-tune just verified and left actively engaged on hardware. */
    suspend fun adoptVerifiedTarget(targetKey: String, verifiedOutcome: String) = mutex.withLock {
        resetSupport()
        ineffectiveDischargeTargets.clear()
        ineffectiveChargeTargets.clear()
        idleUpgradeAttempted = false
        consecutiveStallTicks = 0
        consecutiveBypassTicksInDischarge = 0
        consecutiveDriftTicks = 0
        consecutiveIdleRetryTicks = 0
        paused = true
        if (verifiedOutcome == "discharge") {
            mode = "discharge"
            restoreControlMode = ChargeControlMode.DISCHARGE
        } else {
            mode = "idle"
            restoreControlMode = ChargeControlMode.IDLE
        }
        lastTarget = targetKey
        save()
        onLog("Charge limit adopted verified $mode target ($targetKey)")
    }

    /** Cleanly restores any previously latched node, clears blacklists, and re-evaluates immediately. */
    suspend fun onProfileChanged(
        batteryPct: Int,
        plugged: Boolean,
        activelyCharging: Boolean,
        alreadyRestored: Boolean = false
    ) = mutex.withLock {
        val hadActiveNode = paused == true || lastTarget != null
        resetSupport()
        ineffectiveDischargeTargets.clear()
        ineffectiveChargeTargets.clear()
        idleUpgradeAttempted = false
        consecutiveStallTicks = 0
        consecutiveBypassTicksInDischarge = 0
        consecutiveDriftTicks = 0
        consecutiveIdleRetryTicks = 0
        if (hadActiveNode) {
            if (!alreadyRestored) {
                val allFn = restoreAllCharging
                if (allFn != null) {
                    runCatching { allFn.invoke() }
                } else {
                    lastTarget?.let { prev ->
                        runCatching { setCharging(true, emptySet(), prev, restoreControlMode) }
                    }
                }
                delayFn(1_500L)
            }
            paused = false
            mode = ""
            lastTarget = null
            save()
        } else if (alreadyRestored) {
            paused = false
            mode = ""
            lastTarget = null
            save()
        }
        val fresh = batteryStateProvider?.invoke()
        val effPct = fresh?.first?.takeIf { it > 0 } ?: batteryPct
        val effPlugged = (fresh?.second == true) || plugged
        val effCharging = fresh?.third ?: activelyCharging
        checkLocked(effPct, effPlugged, effCharging)
    }

    /** Unconditionally resets all known charge-control sysfs/proc nodes to resume charging immediately. */
    suspend fun forceRestoreNow(): Pair<Boolean, String> = mutex.withLock {
        val allFn = restoreAllCharging
        val (ok, detail) = if (allFn != null) {
            allFn.invoke()
        } else {
            val (ok1, d1) = setCharging(true, emptySet(), lastTarget, ChargeControlMode.DISCHARGE)
            val (ok2, d2) = setCharging(true, emptySet(), lastTarget, ChargeControlMode.IDLE)
            if (ok1 || ok2) true to listOf(d1, d2).filter { it.isNotBlank() }.joinToString(" ") else false to d1
        }
        if (ok) {
            paused = false
            mode = ""
            lastTarget = null
            consecutiveStallTicks = 0
            consecutiveBypassTicksInDischarge = 0
            consecutiveDriftTicks = 0
            idleUpgradeAttempted = false
            save()
            onLog("Charge limit manual restore OK ($detail)")
        } else {
            lastErrorDetail = detail
            onLog("Charge limit manual restore failed: $detail")
        }
        ok to detail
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
        consecutiveDriftTicks = 0
        if (!enabled && !wasPaused) {
            mode = ""
        }
        if (enabled && (wasPaused || lastTarget != null)) {
            val allFn = restoreAllCharging
            if (allFn != null) {
                runCatching { allFn.invoke() }
                paused = false
                mode = ""
                lastTarget = null
                save()
                delayFn(1_500L)
            }
        }
        val fresh = batteryStateProvider?.invoke()
        val effPct = fresh?.first?.takeIf { it > 0 } ?: batteryPct
        val effPlugged = (fresh?.second == true) || plugged
        val effCharging = fresh?.third ?: activelyCharging
        checkLocked(effPct, effPlugged, effCharging, prevModeOverride = if (!enabled) prevMode else null)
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

    /**
     * Runs [block] while holding [mutex] and blocking periodic 20s [check] ticks so node benchmarking
     * (auto-tune) can never race with background charge enforcement.
     */
    suspend fun <T> withExclusiveControl(block: suspend () -> T): T = mutex.withLock {
        exclusiveBusy = true
        try {
            block()
        } finally {
            exclusiveBusy = false
        }
    }

    suspend fun check(batteryPct: Int, plugged: Boolean, activelyCharging: Boolean) {
        if (exclusiveBusy) return
        mutex.withLock {
            if (exclusiveBusy) return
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
            // Sample across up to 6.5s (2.5s + 2s + 2s) so fast kernels verify in 2.5s
            // while slower MediaTek fuel gauges have time to settle from +mA -> -mA.
            val waitSteps = longArrayOf(2_500L, 2_000L, 2_000L)
            for (stepMs in waitSteps) {
                delayFn(stepMs)
                if (isDischargingNow()) {
                    pendingDischargeTarget = null
                    return disTarget
                }
            }
        } catch (ce: CancellationException) {
            val toRevert = pendingDischargeTarget
            pendingDischargeTarget = null
            if (toRevert != null) {
                runCatching { setCharging(true, emptySet(), toRevert, ChargeControlMode.DISCHARGE) }
            }
            throw ce
        }
        pendingDischargeTarget = null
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

        val profile = profileProvider().normalized()
        val upperLimit = profile.upperLimitPct
        val lowerLimit = profile.lowerLimitPct
        val preferredFromProfile = profile.preferredNodeId.takeIf { it.isNotBlank() }
        val readingPair = currentReadingProvider?.invoke()
        val currentMa = readingPair?.first
        val currentFlow = readingPair?.second ?: when {
            isDischargingNow() -> CurrentFlow.DISCHARGING
            activelyCharging -> CurrentFlow.CHARGING
            else -> CurrentFlow.UNKNOWN
        }

        // After an upgrade/restart mid-discharge (lower+1..upper-1), recover active discharge state if truly discharging.
        if (plugged && batteryPct in (lowerLimit + 1) until upperLimit && paused == null && !activelyCharging && currentFlow == CurrentFlow.DISCHARGING) {
            paused = true
            if (mode.isBlank()) mode = "discharge"
            consecutiveStallTicks = 0
            save()
            onLog("Charge limit recovered mid-discharge: $batteryPct% ($mode)")
            return
        }

        // Self-heal a latched bypass/paused node holding the battery stuck mid-range (e.g. stuck at 79% after restart/update).
        if (plugged && paused != true && batteryPct in (lowerLimit + 1) until upperLimit &&
            currentFlow != CurrentFlow.CHARGING && (currentMa == null || currentMa <= ChargeCompatEngine.STALL_MAX_CHARGE_MA)
        ) {
            consecutiveStallTicks++
            if (ChargeCompatEngine.shouldRecoverStalledMidRange(
                    enabled = true,
                    plugged = plugged,
                    paused = paused,
                    batteryPct = batteryPct,
                    lowerPct = lowerLimit,
                    upperPct = upperLimit,
                    flow = currentFlow,
                    normalizedMa = currentMa,
                    consecutiveStallTicks = consecutiveStallTicks
                )
            ) {
                consecutiveStallTicks = 0
                val allFn = restoreAllCharging
                val (ok, detail) = if (allFn != null) {
                    allFn.invoke()
                } else {
                    setCharging(true, emptySet(), lastTarget ?: preferredFromProfile, restoreControlMode)
                }
                if (ok) {
                    stallRecoveriesCount++
                    paused = false
                    mode = ""
                    lastTarget = null
                    save()
                    onLog("Charge limit self-heal: cleared latched charger node at $batteryPct% ($detail)")
                }
                return
            }
        } else {
            consecutiveStallTicks = 0
        }

        // Keep-alive for 100%-full CV float (+1..+4 mA) & honest bypass sync:
        // At 99-100% battery, when an OEM charger daemon (e.g. mtk_charger) resets en_power_path back to 1,
        // battery current is only +1..+4 mA (< +40 mA, so currentFlow == IDLE_BYPASS). Re-apply the active
        // discharge node on ticks 1-2 first; on tick 3 try rotating to another discharge node before reporting "idle".
        if (paused == true && mode == "discharge" && plugged && batteryPct > lowerLimit) {
            if (currentFlow == CurrentFlow.IDLE_BYPASS) {
                consecutiveBypassTicksInDischarge++
                val active = lastTarget
                if (consecutiveBypassTicksInDischarge <= 2 && active != null) {
                    val (reOk, _) = setCharging(false, emptySet(), active, restoreControlMode)
                    if (reOk) {
                        delayFn(1_500L)
                        val recheckFlow = currentReadingProvider?.invoke()?.second
                            ?: if (isDischargingNow()) CurrentFlow.DISCHARGING else CurrentFlow.IDLE_BYPASS
                        if (recheckFlow == CurrentFlow.DISCHARGING || isDischargingNow()) {
                            consecutiveBypassTicksInDischarge = 0
                            onLog("Charge limit keep-alive restored discharge on $active at $batteryPct%")
                            return
                        }
                    }
                } else if (consecutiveBypassTicksInDischarge >= 3) {
                    consecutiveBypassTicksInDischarge = 0
                    if (active != null && profile.strategy != ChargeCompatConstants.STRATEGY_BYPASS) {
                        ineffectiveDischargeTargets.add(active)
                        val allFn = restoreAllCharging
                        if (allFn != null) {
                            runCatching { allFn.invoke() }
                            delayFn(1_500L)
                        }
                        val altDis = tryVerifiedDischarge(null)
                        if (altDis != null) {
                            lastTarget = altDis
                            restoreControlMode = ChargeControlMode.DISCHARGE
                            save()
                            onLog("Charge limit rotated bypass->discharge: $batteryPct% ($altDis)")
                            return
                        }
                        runCatching { setCharging(false, emptySet(), active, restoreControlMode) }
                    }
                    mode = "idle"
                    save()
                    onLog("Charge limit: current near 0 mA (${currentMa ?: 0} mA) -> reporting USB bypass (idle)")
                }
            } else {
                consecutiveBypassTicksInDischarge = 0
            }
        } else {
            consecutiveBypassTicksInDischarge = 0
        }

        val effectiveActivelyCharging = if (readingPair != null) {
            currentFlow == CurrentFlow.CHARGING
        } else {
            activelyCharging
        }

        // Keep-alive re-enforcement & 2-strike automatic node rotation:
        // OEM charger/thermal daemons (e.g. MIUI on MediaTek) occasionally reset en_power_path back to 1
        // mid-cycle. Re-apply the active node once before blacklisting; on the 2nd consecutive drift
        // (or if battery crept >= upperLimit + 2%), cleanly restore all nodes and rotate to the next node.
        var rotatedFromDrift = false
        if (paused == true && plugged && batteryPct > lowerLimit) {
            if (effectiveActivelyCharging) {
                consecutiveDriftTicks++
                val active = lastTarget
                if (consecutiveDriftTicks == 1 && batteryPct < upperLimit + 2 && active != null) {
                    val (reOk, _) = setCharging(false, emptySet(), active, restoreControlMode)
                    if (reOk) {
                        onLog("Charge limit keep-alive re-applied $active at $batteryPct%")
                        return
                    }
                }
                consecutiveDriftTicks = 0
                if (active != null) {
                    if (mode == "discharge") ineffectiveDischargeTargets.add(active)
                    else ineffectiveChargeTargets.add(active)
                }
                val allFn = restoreAllCharging
                if (allFn != null) {
                    runCatching { allFn.invoke() }
                    delayFn(1_500L)
                }
                lastTarget = null
                paused = false
                rotatedFromDrift = true
            } else {
                consecutiveDriftTicks = 0
            }
        } else {
            consecutiveDriftTicks = 0
        }

        if (plugged && (batteryPct >= upperLimit || rotatedFromDrift) && (paused != true || effectiveActivelyCharging)) {
            val preferredForPause = if (rotatedFromDrift) null else preferredFromProfile
            if (profile.strategy != ChargeCompatConstants.STRATEGY_BYPASS) {
                // Prefer true VBUS input-suspend (discharge upper -> lower while plugged), verified via current_now/status.
                val prefDis = preferredForPause ?: (if (mode == "discharge") lastTarget else null)
                var disTarget = tryVerifiedDischarge(prefDis)
                if (disTarget == null && prefDis != null) {
                    // If a stale preferred node didn't discharge, try the next available discharge node before falling back to bypass.
                    disTarget = tryVerifiedDischarge(null)
                }
                if (disTarget != null) {
                    paused = true
                    mode = "discharge"
                    restoreControlMode = ChargeControlMode.DISCHARGE
                    lastTarget = disTarget
                    consecutiveDriftTicks = 0
                    save()
                    onLog("Charge limit ($upperLimit->$lowerLimit% discharge): $batteryPct% ($disTarget)")
                    return
                }
            }
            val prefIdle = preferredForPause ?: (if (restoreControlMode == ChargeControlMode.IDLE) lastTarget else null)
            val (idleOk, idleTarget) = setCharging(
                false,
                ineffectiveChargeTargets,
                prefIdle,
                ChargeControlMode.IDLE
            )
            if (idleOk) {
                paused = true
                restoreControlMode = ChargeControlMode.IDLE
                mode = if (isDischargingNow()) "discharge" else "idle"
                lastTarget = idleTarget
                idleUpgradeAttempted = false
                consecutiveDriftTicks = 0
                save()
                onLog("Charge limit (${if (mode == "discharge") "$upperLimit->$lowerLimit% discharge via idle node" else "bypass/idle"}): $batteryPct% ($idleTarget)")
            } else {
                lastErrorDetail = idleTarget
                markUnsupported()
                onLog("Charge limit not supported on this kernel: $idleTarget")
            }
        } else if (paused == true && mode == "idle" && batteryPct > lowerLimit && !effectiveActivelyCharging) {
            if (profile.strategy == ChargeCompatConstants.STRATEGY_DISCHARGE && plugged && batteryPct >= upperLimit) {
                consecutiveIdleRetryTicks++
                if (consecutiveIdleRetryTicks >= 5) {
                    consecutiveIdleRetryTicks = 0
                    ineffectiveDischargeTargets.clear()
                    idleUpgradeAttempted = false
                }
            } else {
                consecutiveIdleRetryTicks = 0
            }
            if (profile.strategy != ChargeCompatConstants.STRATEGY_BYPASS &&
                plugged && batteryPct >= lowerLimit + 5 && ineffectiveDischargeTargets.isEmpty() && !idleUpgradeAttempted
            ) {
                idleUpgradeAttempted = true
                val allFn = restoreAllCharging
                if (allFn != null) {
                    runCatching { allFn.invoke() }
                    delayFn(1_500L)
                }
                val disTarget = tryVerifiedDischarge(preferredFromProfile)
                    ?: if (preferredFromProfile != null) tryVerifiedDischarge(null) else null
                if (disTarget != null) {
                    mode = "discharge"
                    restoreControlMode = ChargeControlMode.DISCHARGE
                    lastTarget = disTarget
                    save()
                    onLog("Charge limit upgraded idle->discharge: $batteryPct% ($disTarget)")
                    return
                }
                // Re-engage idle node if discharge upgrade wasn't supported after clean restore.
                if (allFn != null) {
                    val (reIdleOk, reIdleTarget) = setCharging(false, ineffectiveChargeTargets, lastTarget, ChargeControlMode.IDLE)
                    if (reIdleOk) lastTarget = reIdleTarget
                }
            }
            // Some kernels (e.g. MediaTek) drain the battery even on an IDLE sysfs node — report honest discharge mode
            // while preserving ChargeControlMode.IDLE so resume at <=lowerLimit writes back to the exact same node.
            if (currentFlow == CurrentFlow.DISCHARGING || (readingPair == null && batteryPct <= upperLimit - 2)) {
                mode = "discharge"
                save()
                onLog("Charge limit: idle node actively discharging ($batteryPct%) -> reporting discharge")
            }
        } else if (
            batteryPct <= lowerLimit && (
                paused == true ||
                    (plugged && paused == null && !effectiveActivelyCharging) ||
                    (plugged && batteryPct <= lowerLimit - 2 && currentFlow == CurrentFlow.DISCHARGING)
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
                mode = ""
                idleUpgradeAttempted = false
                lastTarget = null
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
