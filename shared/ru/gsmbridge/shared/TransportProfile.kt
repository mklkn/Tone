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
    val turnPass: String = ""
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
    }

    companion object {
        const val CF_DEPLOY_URL = "https://deploy.workers.cloudflare.com/?url=https://github.com/mklkn/tone/tree/main/cf-relay"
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
                turnPass = o.optString("turn_pass").trim()
            )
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
            val rest = profiles.filter { it.id != target.id && it.type != target.type }
            val ordered = listOf(target.copy(priority = 0, enabled = true)) +
                rest.mapIndexed { i, p -> p.copy(priority = i + 1) }
            return normalizeOrder(ordered)
        }

        /** Moves profile at [index] by [delta] (-1 up, +1 down), keeping position 0 always enabled. */
        fun movePriority(profiles: List<TransportProfile>, index: Int, delta: Int): List<TransportProfile> {
            val list = normalizeOrder(profiles).toMutableList()
            val targetIdx = index + delta
            if (index !in list.indices || targetIdx !in list.indices) return list
            val item = list.removeAt(index)
            list.add(targetIdx, item)
            if (list.isNotEmpty() && !list[0].enabled) {
                list[0] = list[0].copy(enabled = true)
            }
            return list.mapIndexed { i, p -> p.copy(priority = i) }
        }

        /** Toggles backup participation for [index]; primary (index 0) always stays enabled. */
        fun setBackupEnabled(profiles: List<TransportProfile>, index: Int, enabled: Boolean): List<TransportProfile> {
            val list = normalizeOrder(profiles).toMutableList()
            if (index !in list.indices || index == 0) return list
            list[index] = list[index].copy(enabled = enabled)
            return list.mapIndexed { i, p -> p.copy(priority = i) }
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
    private val CANONICAL_TYPE_ORDER = listOf("p2p", "vps", "cf", "mqtt")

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
