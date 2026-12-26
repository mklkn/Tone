package ru.gsmbridge.client

import ru.gsmbridge.shared.FailoverScheduler
import ru.gsmbridge.shared.TransportProfile

/**
 * Tracks backup-channel notifications and 5-minute auto-failback cadence.
 * Starts the failback timer upon entering a backup transport instead of firing at t=0.
 */
internal class FailoverController(
    private val failbackIntervalMs: Long = FailoverScheduler.AUTO_FAILBACK_INTERVAL_MS
) {
    sealed class Decision {
        data class EnteredBackup(val backup: TransportProfile) : Decision()
        data class AttemptFailback(val primary: TransportProfile) : Decision()
        data class RestoredPrimary(val primary: TransportProfile) : Decision()
    }

    @Volatile private var onBackupTransport = false
    @Volatile private var notifiedTransportId = ""
    @Volatile private var lastFailbackCheckMs = 0L

    fun onOnlineTick(
        enabledProfiles: List<TransportProfile>,
        activeProfileId: String,
        nowMs: Long
    ): List<Decision> {
        if (enabledProfiles.size <= 1) return emptyList()
        val primary = enabledProfiles.first()
        val current = enabledProfiles.firstOrNull { it.id == activeProfileId } ?: return emptyList()
        if (current.id != primary.id) {
            if (!onBackupTransport || notifiedTransportId != current.id) {
                onBackupTransport = true
                notifiedTransportId = current.id
                lastFailbackCheckMs = nowMs
                return listOf(Decision.EnteredBackup(current))
            }
            if (lastFailbackCheckMs > 0L && (nowMs - lastFailbackCheckMs) >= failbackIntervalMs) {
                lastFailbackCheckMs = nowMs
                return listOf(Decision.AttemptFailback(primary))
            }
            return emptyList()
        }
        if (onBackupTransport) {
            onBackupTransport = false
            notifiedTransportId = primary.id
            lastFailbackCheckMs = 0L
            return listOf(Decision.RestoredPrimary(primary))
        }
        return emptyList()
    }

    fun reset() {
        onBackupTransport = false
        notifiedTransportId = ""
        lastFailbackCheckMs = 0L
    }
}
