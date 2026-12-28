package ru.gsmbridge.shared

import org.json.JSONArray
import org.json.JSONObject

/**
 * Serializable connection profile shared between Tone Server and Tone Client.
 * Supports multi-profile priority lists and deterministic single-active failover.
 */
data class TransportProfile(
    val id: String,
    val type: String, // "p2p" | "cf" | "vps" | "mqtt"
    val label: String = "",
    val enabled: Boolean = true,
    val priority: Int = 0,
    val addr: String = "",
    val p2pPort: Int = 8765,
    val relayPhoneToken: String = "",
    val relayClientToken: String = "",
    val e2eKey: String = "",
    val mqttBrokerUrl: String = "",
    val turnUrl: String = "",
    val turnUser: String = "",
    val turnPass: String = "",
    val turnOrder: List<String> = emptyList(),
    val disabledTurnIds: Set<String> = emptySet(),
    val autoTurnPriority: Boolean = true
) {
    fun isValidForServer(): Boolean = when (type) {
        "p2p", "mqtt" -> e2eKey.isNotBlank()
        "cf", "vps" -> addr.isNotBlank() && relayPhoneToken.isNotBlank() && e2eKey.isNotBlank()
        else -> false
    }

    fun isValidForClient(): Boolean = when (type) {
        "p2p" -> addr.isNotBlank() && e2eKey.isNotBlank()
        "mqtt" -> e2eKey.isNotBlank()
        "cf", "vps" -> addr.isNotBlank() && relayClientToken.isNotBlank() && e2eKey.isNotBlank()
        else -> false
    }

    fun displayTitle(): String = label.ifBlank { shortTitle(type) }

    fun toJson(includeServerSecrets: Boolean = true): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", type)
        if (label.isNotBlank()) put("label", label)
        put("enabled", enabled)
        put("priority", priority)
        if (addr.isNotBlank()) put("addr", addr)
        if (p2pPort != 8765) put("p2p_port", p2pPort)
        if (includeServerSecrets && relayPhoneToken.isNotBlank()) put("relay_phone_token", relayPhoneToken)
        if (relayClientToken.isNotBlank()) put("relay_client_token", relayClientToken)
        if (e2eKey.isNotBlank()) put("e2e_key", e2eKey)
        if (mqttBrokerUrl.isNotBlank()) put("mqtt_broker", mqttBrokerUrl)
        if (turnUrl.isNotBlank()) put("turn_url", turnUrl)
        if (turnUser.isNotBlank()) put("turn_user", turnUser)
        if (turnPass.isNotBlank()) put("turn_pass", turnPass)
        if (turnOrder.isNotEmpty()) put("turn_order", JSONArray().apply { turnOrder.forEach { put(it) } })
        if (disabledTurnIds.isNotEmpty()) put("disabled_turn_ids", JSONArray().apply { disabledTurnIds.forEach { put(it) } })
        if (!autoTurnPriority) put("auto_turn_priority", false)
    }

    companion object {
        const val CF_DEPLOY_URL =
            "https://dash.cloudflare.com/profile/api-tokens?permissionGroupKeys=%5B%7B%22key%22%3A%22workers_scripts%22%2C%22type%22%3A%22edit%22%7D%2C%7B%22key%22%3A%22account_settings%22%2C%22type%22%3A%22read%22%7D%2C%7B%22key%22%3A%22account_analytics%22%2C%22type%22%3A%22read%22%7D%2C%7B%22key%22%3A%22realtime_admin%22%2C%22type%22%3A%22edit%22%7D%2C%7B%22key%22%3A%22realtime%22%2C%22type%22%3A%22edit%22%7D%2C%7B%22key%22%3A%22calls%22%2C%22type%22%3A%22edit%22%7D%5D&accountId=*&name=Tone"
        val VALID_TYPES = setOf("p2p", "cf", "vps", "mqtt")

        fun shortTitle(type: String): String = when (type.lowercase()) {
            "p2p" -> "Tailscale"
            "cf" -> "Cloudflare"
            "vps" -> "VPS"
            "mqtt" -> "Tone Relay"
            else -> type.uppercase()
        }

        fun fromJson(o: JSONObject): TransportProfile? {
            val type = o.optString("type").trim().lowercase()
            if (type !in VALID_TYPES) return null
            val id = o.optString("id").trim().ifBlank { type }
            return TransportProfile(
                id = id,
                type = type,
                label = o.optString("label").trim(),
                enabled = o.optBoolean("enabled", true),
                priority = o.optInt("priority", 0),
                addr = o.optString("addr").trim().trimEnd('/'),
                p2pPort = o.optInt("p2p_port", 8765).coerceIn(1024, 65534),
                relayPhoneToken = o.optString("relay_phone_token").trim(),
                relayClientToken = o.optString("relay_client_token").trim(),
                e2eKey = o.optString("e2e_key").trim(),
                mqttBrokerUrl = o.optString("mqtt_broker").trim(),
                turnUrl = o.optString("turn_url").trim(),
                turnUser = o.optString("turn_user").trim(),
                turnPass = o.optString("turn_pass").trim(),
                turnOrder = decodeStringList(o.optJSONArray("turn_order")),
                disabledTurnIds = decodeStringList(o.optJSONArray("disabled_turn_ids")).toSet(),
                autoTurnPriority = o.optBoolean("auto_turn_priority", true)
            )
        }

        private fun decodeStringList(arr: JSONArray?): List<String> {
            if (arr == null) return emptyList()
            val out = mutableListOf<String>()
            val seen = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val s = arr.optString(i).trim()
                if (s.isNotEmpty() && seen.add(s)) out.add(s)
            }
            return out
        }

        fun encodeList(profiles: List<TransportProfile>, includeServerSecrets: Boolean = true): String {
            val arr = JSONArray()
            normalizeOrder(profiles).forEach { arr.put(it.toJson(includeServerSecrets)) }
            return arr.toString()
        }

        fun decodeList(raw: String?): List<TransportProfile> {
            if (raw.isNullOrBlank()) return emptyList()
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            val out = mutableListOf<TransportProfile>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                fromJson(obj)?.let { out.add(it) }
            }
            return normalizeOrder(out)
        }

        /** Keeps unique profile IDs sorted by priority and re-indexed 0..N-1. */
        fun normalizeOrder(profiles: List<TransportProfile>): List<TransportProfile> {
            val seen = LinkedHashSet<String>()
            val unique = profiles.sortedBy { it.priority }.filter { seen.add(it.id) }
            return unique.mapIndexed { idx, p -> p.copy(priority = idx) }
        }

        /** Moves [target] to priority 0 (primary, enabled) and keeps remaining profiles in order. */
        fun promotePrimary(profiles: List<TransportProfile>, target: TransportProfile): List<TransportProfile> {
            val rest = normalizeOrder(profiles).filter { it.id != target.id && it.type != target.type }
            val ordered = listOf(target.copy(priority = 0, enabled = true)) +
                rest.mapIndexed { i, p -> p.copy(priority = i + 1) }
            return normalizeOrder(ordered)
        }

        /**
         * Ensures an enabled Tone Relay (E2E) (`mqtt`) backup profile with [fallbackE2eKey] exists
         * at the lowest priority whenever another transport is configured, preserving any custom broker/TURN.
         */
        fun ensureAutoMqttBackup(
            profiles: List<TransportProfile>,
            fallbackE2eKey: String,
            mqttBrokerUrl: String = "",
            turnUrl: String = "",
            turnUser: String = "",
            turnPass: String = ""
        ): List<TransportProfile> {
            val cleanKey = fallbackE2eKey.trim()
            val normalized = normalizeOrder(profiles).toMutableList()
            val existingIdx = normalized.indexOfFirst { it.type == "mqtt" }
            if (existingIdx >= 0) {
                val cur = normalized[existingIdx]
                val updatedKey = cur.e2eKey.ifBlank { cleanKey }
                normalized[existingIdx] = cur.copy(
                    enabled = cur.enabled,
                    e2eKey = updatedKey,
                    mqttBrokerUrl = cur.mqttBrokerUrl.ifBlank { mqttBrokerUrl.trim() },
                    turnUrl = cur.turnUrl.ifBlank { turnUrl.trim() },
                    turnUser = cur.turnUser.ifBlank { turnUser.trim() },
                    turnPass = cur.turnPass.ifBlank { turnPass.trim() }
                )
                return normalizeOrder(normalized)
            }
            if (cleanKey.isBlank()) return normalizeOrder(normalized)
            normalized.add(
                TransportProfile(
                    id = "mqtt",
                    type = "mqtt",
                    enabled = true,
                    priority = normalized.size,
                    e2eKey = cleanKey,
                    mqttBrokerUrl = mqttBrokerUrl.trim(),
                    turnUrl = turnUrl.trim(),
                    turnUser = turnUser.trim(),
                    turnPass = turnPass.trim()
                )
            )
            return normalizeOrder(normalized)
        }
    }
}

/**
 * Deterministic single-active failover scheduler using synchronized UTC time slots.
 *
 * When a transport dies unexpectedly and neither side can notify the other:
 * 1. Both Server and Client wait [gracePeriodMs] on the current active transport (to ride out brief glitches).
 * 2. After [gracePeriodMs], both independently select `enabledProfiles[floor(utcMs / slotDurationMs) % N]`.
 * 3. Because smartphones keep UTC within <1s via NTP/cellular, both sides converge on the same working
 *    profile within at most one rotation, then lock onto it as soon as the E2E handshake succeeds.
 */
object FailoverScheduler {
    const val DEFAULT_GRACE_MS = 25_000L
    const val DEFAULT_SLOT_MS = 35_000L
    const val MANAGED_SWITCH_ROLLBACK_MS = 20_000L
    const val AUTO_FAILBACK_INTERVAL_MS = 5 * 60_000L
    const val OFFLINE_RACE_TRIGGER_MS = 6_000L
    const val OFFLINE_RACE_MAX_DURATION_MS = 180_000L
    const val OFFLINE_RACE_IDLE_PAUSE_MS = 60_000L
    const val CLIENT_SWEEP_SLOT_MS = 14_000L
    const val CHANNEL_COOLDOWN_MS = 150_000L
    private val CANONICAL_TYPE_ORDER = listOf("p2p", "vps", "cf", "mqtt")

    /**
     * Client-side offline priority sweep used with Server Offline Parallel Race:
     * - Immediately skips locally unavailable channels (e.g. `p2p` when local Tailscale VPN is off).
     * - Deprioritizes channels in failure cooldown unless all available channels are in cooldown.
     * - Respects the user's / auto-priority's ordered list without fighting it on a global UTC modulo.
     * - Rotates cleanly to the next candidate after [sweepSlotMs] without getting stuck on a dead channel.
     */
    fun selectClientOfflineSweepProfile(
        enabledProfiles: List<TransportProfile>,
        currentProfileId: String,
        attemptStartedMs: Long,
        nowMs: Long,
        skippedTypes: Set<String> = emptySet(),
        cooldownTypes: Set<String> = emptySet(),
        sweepSlotMs: Long = CLIENT_SWEEP_SLOT_MS
    ): TransportProfile? {
        if (enabledProfiles.isEmpty()) return null
        val available = enabledProfiles.filter { it.type !in skippedTypes }.ifEmpty { enabledProfiles }
        val candidates = available.filter { it.type !in cooldownTypes }.ifEmpty { available }
        if (candidates.size == 1) return candidates[0]
        val curIdx = candidates.indexOfFirst { it.id == currentProfileId }
        if (curIdx < 0) return candidates[0]
        val slotMs = sweepSlotMs.coerceAtLeast(3_000L)
        if (attemptStartedMs > 0L && (nowMs - attemptStartedMs) < slotMs) {
            return candidates[curIdx]
        }
        return candidates[(curIdx + 1) % candidates.size]
    }

    /** Returns the deterministic UTC-slot profile index for [enabledCount] profiles. */
    fun utcSlotIndex(nowMs: Long, enabledCount: Int, slotDurationMs: Long = DEFAULT_SLOT_MS): Int {
        if (enabledCount <= 1) return 0
        val slot = (nowMs / slotDurationMs.coerceAtLeast(5_000L))
        return ((slot % enabledCount) + enabledCount).toInt() % enabledCount
    }

    /**
     * Picks which profile should be active while disconnected.
     * Even canonical 4-slot UTC cycles follow user priority order; odd canonical 4-slot cycles
     * probe CANONICAL_TYPE_ORDER on fixed global UTC slots so Client and Server always converge
     * regardless of differing enabled profile counts or priority orders.
     */
    fun pickFailoverProfile(
        enabledProfiles: List<TransportProfile>,
        currentProfileId: String,
        disconnectedSinceMs: Long,
        nowMs: Long,
        gracePeriodMs: Long = DEFAULT_GRACE_MS,
        slotDurationMs: Long = DEFAULT_SLOT_MS
    ): TransportProfile? {
        if (enabledProfiles.isEmpty()) return null
        if (enabledProfiles.size == 1) return enabledProfiles[0]
        val current = enabledProfiles.firstOrNull { it.id == currentProfileId }
        if (current != null && disconnectedSinceMs > 0L && (nowMs - disconnectedSinceMs) < gracePeriodMs) {
            return current
        }
        val slotMs = slotDurationMs.coerceAtLeast(5_000L)
        val slot = nowMs / slotMs
        val canonicalLen = CANONICAL_TYPE_ORDER.size.toLong()
        val isCanonicalCycle = (slot / canonicalLen) % 2L != 0L
        if (isCanonicalCycle) {
            val targetType = CANONICAL_TYPE_ORDER[((slot % canonicalLen) + canonicalLen).toInt() % CANONICAL_TYPE_ORDER.size]
            return enabledProfiles.firstOrNull { it.type == targetType }
                ?: enabledProfiles[utcSlotIndex(nowMs, enabledProfiles.size, slotMs)]
        }
        return enabledProfiles[utcSlotIndex(nowMs, enabledProfiles.size, slotMs)]
    }
}
