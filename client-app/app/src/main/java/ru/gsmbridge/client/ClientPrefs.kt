package ru.gsmbridge.client

import android.content.Context
import org.json.JSONObject

class ClientPrefs(context: Context) {
    // MODE_PRIVATE is used intentionally over deprecated EncryptedSharedPreferences for reliable unattended BOOT_COMPLETED recovery after power loss.
    private val prefs = context.getSharedPreferences("gsm_client_prefs", Context.MODE_PRIVATE)

    var connectionMode: String
        get() = prefs.getString("connection_mode", "p2p") ?: "p2p" // "p2p", "mqtt", "cf" or "vps"
        set(v) = prefs.edit().putString("connection_mode", v).apply()

    var cfWorkerUrl: String
        get() = prefs.getString("cf_worker_url", "")?.trim()?.trimEnd('/') ?: ""
        set(v) = prefs.edit().putString("cf_worker_url", v.trim().trimEnd('/')).apply()

    var cfClientToken: String
        get() = prefs.getString("cf_client_token", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("cf_client_token", v.trim()).apply()

    var cfE2eKey: String
        get() = prefs.getString("cf_e2e_key", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("cf_e2e_key", v.trim()).apply()

    var mqttToken: String
        get() = prefs.getString("mqtt_token", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("mqtt_token", v.trim()).apply()

    var mqttBrokerUrl: String
        get() = prefs.getString("mqtt_broker_url", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("mqtt_broker_url", v.trim()).apply()

    var turnUrl: String
        get() = prefs.getString("turn_url", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("turn_url", v.trim()).apply()

    var turnUser: String
        get() = prefs.getString("turn_user", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("turn_user", v.trim()).apply()

    var turnPass: String
        get() = prefs.getString("turn_pass", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("turn_pass", v.trim()).apply()

    var redmiAddr: String
        get() = prefs.getString("redmi_addr", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("redmi_addr", v.trim()).apply()

    var token: String
        get() = prefs.getString("token", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("token", v.trim()).apply()

    var vpsUrl: String
        get() = prefs.getString("vps_url", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("vps_url", v.trim()).apply()

    var vpsToken: String
        get() = prefs.getString("vps_token", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("vps_token", v.trim()).apply()

    var vpsE2eKey: String
        get() = prefs.getString("vps_e2e_key", "")?.trim() ?: ""
        set(v) = prefs.edit().putString("vps_e2e_key", v.trim()).apply()

    var defaultSimSlot: Int
        get() = ClientLogic.normalizeSimSlot(prefs.getInt("default_sim_slot", 0))
        set(v) = prefs.edit().putInt("default_sim_slot", ClientLogic.normalizeSimSlot(v)).apply()

    var activeSimSlots: List<Int>
        get() {
            val raw = prefs.getString("active_sim_slots", null)
            if (raw != null) return ClientLogic.parseSimSlots(raw)
            // Backward compatibility for existing dual-SIM installs prior to active_sim_slots
            return if (simCarrier(1).isNotBlank()) listOf(0, 1) else listOf(0)
        }
        set(v) {
            val clean = ClientLogic.mergeSimSlots(v)
            prefs.edit().putString("active_sim_slots", clean.joinToString(",")).apply()
        }

    var routingMode: String
        get() = prefs.getString("routing_mode", "pc_only_silent") ?: "pc_only_silent"
        set(v) = prefs.edit().putString("routing_mode", v).apply()

    var serverChargeLimitEnabled: Boolean
        get() = prefs.getBoolean("server_charge_limit_enabled", true)
        set(v) = prefs.edit().putBoolean("server_charge_limit_enabled", v).apply()

    var clientEnabled: Boolean
        get() = prefs.getBoolean("client_enabled", true)
        set(v) = prefs.edit().putBoolean("client_enabled", v).apply()

    // "dark" | "auto" | "light"
    var themeMode: String
        get() = prefs.getString("theme_mode", "auto") ?: "auto"
        set(v) = prefs.edit().putString("theme_mode", v).apply()

    // "" (system default) | "ru" | "en"
    var language: String
        get() = prefs.getString("language", "") ?: ""
        set(v) = prefs.edit().putString("language", v).apply()

    var setupCompleted: Boolean
        get() = prefs.getBoolean("setup_completed", false)
        set(v) = prefs.edit().putBoolean("setup_completed", v).apply()

    var autostartOpened: Boolean
        get() = prefs.getBoolean("autostart_opened", false)
        set(v) = prefs.edit().putBoolean("autostart_opened", v).apply()

    var autoUpdateEnabled: Boolean
        get() = prefs.getBoolean("auto_update_enabled", false)
        set(v) = prefs.edit().putBoolean("auto_update_enabled", v).apply()

    var lastUpdateCheckMs: Long
        get() = prefs.getLong("last_update_check_ms", 0L)
        set(v) = prefs.edit().putLong("last_update_check_ms", v).apply()

    var lastNotifiedUpdateKey: String
        get() = prefs.getString("last_notified_update_key", "") ?: ""
        set(v) = prefs.edit().putString("last_notified_update_key", v).apply()

    fun activeAddr(): String = when (connectionMode) {
        "vps" -> vpsUrl
        "cf" -> cfWorkerUrl
        "mqtt" -> mqttBrokerUrl.ifBlank { "EMQX+HiveMQ" }
        else -> redmiAddr
    }

    fun activeToken(): String = when (connectionMode) {
        "vps" -> vpsToken
        "cf" -> cfClientToken
        "mqtt" -> mqttToken
        else -> token
    }

    fun isConfigured(): Boolean = when (connectionMode) {
        "mqtt" -> mqttToken.isNotBlank()
        "cf" -> cfWorkerUrl.isNotBlank() && cfClientToken.isNotBlank() && cfE2eKey.isNotBlank()
        "vps" -> vpsUrl.isNotBlank() && vpsToken.isNotBlank() && vpsE2eKey.isNotBlank()
        else -> activeAddr().isNotBlank() && activeToken().isNotBlank()
    }

    private fun carrierKey(slot: Int): String = "sim${ClientLogic.normalizeSimSlot(slot)}_carrier"

    fun simCarrier(slot: Int): String {
        if (slot !in 0 until ClientLogic.MAX_SIM_SLOTS) return ""
        return prefs.getString(carrierKey(slot), "") ?: ""
    }

    fun updateFromTelemetry(t: JSONObject) {
        val sims = t.optJSONArray("sims") ?: return
        val editor = prefs.edit()
        val slots = mutableListOf<Int>()
        for (i in 0 until sims.length()) {
            val s = sims.optJSONObject(i) ?: continue
            val slot = s.optInt("sim_slot", -1)
            if (slot !in 0 until ClientLogic.MAX_SIM_SLOTS) continue
            slots.add(slot)
            val carrier = s.optString("carrier_name", "").trim()
            if (carrier.isNotBlank()) editor.putString(carrierKey(slot), carrier)
        }
        if (slots.isNotEmpty()) {
            editor.putString("active_sim_slots", ClientLogic.mergeSimSlots(slots).joinToString(","))
        }
        editor.apply()
    }

    /** Formats e.g. "SIM 2 (MegaFon)" or "SIM 2". */
    fun formatSimEndpoint(slot: Int): String {
        val carrier = simCarrier(slot)
        return if (carrier.isNotBlank()) "SIM ${slot + 1} ($carrier)" else "SIM ${slot + 1}"
    }

    fun formatSimShort(slot: Int): String {
        val carrier = simCarrier(slot)
        return if (carrier.isNotBlank()) "SIM ${slot + 1} · $carrier" else "SIM ${slot + 1}"
    }
}
