package ru.gsmbridge.shared

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Cross-device audio compatibility protocol, telemetry schema, and deterministic diagnosis engine
 * shared by Tone Server and Tone Client (pure Kotlin + org.json, zero PII, 100% JVM unit-testable).
 */

object AudioCompatConstants {
    // Server RX AudioRecord sources
    const val RX_VOICE_DOWNLINK = "VOICE_DOWNLINK"
    const val RX_VOICE_CALL = "VOICE_CALL"
    const val RX_VOICE_COMMUNICATION = "VOICE_COMMUNICATION"

    // Server TX AudioTrack usages
    const val TX_USAGE_MEDIA = "MEDIA"
    const val TX_USAGE_SIGNALLING = "SIGNALLING"
    const val TX_USAGE_VOICE_COMM = "VOICE_COMM"
    const val TX_USAGE_CALL_ASSISTANT = "CALL_ASSISTANT"

    // Client AudioRecord microphone sources
    const val CLIENT_MIC_VOICE_COMM = "VOICE_COMM"
    const val CLIENT_MIC_RAW = "MIC"

    // Server earpiece/mic silence strategy
    const val SILENCE_AUTO = "AUTO"
    const val SILENCE_MTK_HAL = "MTK_HAL"
    const val SILENCE_AOSP_ONLY = "AOSP_ONLY"
    const val SILENCE_NONE = "NONE"

    // SoC families
    const val SOC_MTK = "mtk"
    const val SOC_QCOM = "qcom"
    const val SOC_EXYNOS = "exynos"
    const val SOC_TENSOR = "tensor"
    const val SOC_KIRIN = "kirin"
    const val SOC_OTHER = "other"

    // Wizard symptoms
    const val SYMPTOM_AUTO_HARD_FAIL = "AUTO_HARD_FAIL"
    const val SYMPTOM_NO_RX = "NO_RX"
    const val SYMPTOM_NO_TX = "NO_TX"
    const val SYMPTOM_ECHO = "ECHO"
    const val SYMPTOM_DISTORTED = "DISTORTED"

    // Telemetry issue codes
    const val ISSUE_RX_INIT_FAILED = "RX_INIT_FAILED"
    const val ISSUE_RX_SILENT = "RX_SILENT"
    const val ISSUE_TX_INIT_FAILED = "TX_INIT_FAILED"
    const val ISSUE_TX_NO_TELEPHONY_DEVICE = "TX_NO_TELEPHONY_DEVICE"
    const val ISSUE_TX_WRONG_ROUTE = "TX_WRONG_ROUTE"
    const val ISSUE_TX_CALL_MUTED = "TX_CALL_MUTED"
    const val ISSUE_TX_TRACK_GAIN_INF = "TX_TRACK_GAIN_INF"
    const val ISSUE_TX_MEDIA_VOLUME_ZERO = "TX_MEDIA_VOLUME_ZERO"
    const val ISSUE_SERVER_MIC_UNMUTED = "SERVER_MIC_UNMUTED"
    const val ISSUE_SERVER_VOICE_UNMUTED = "SERVER_VOICE_UNMUTED"
    const val ISSUE_CLIENT_NO_OUTBOUND_AUDIO = "CLIENT_NO_OUTBOUND_AUDIO"
    const val ISSUE_CLIENT_NO_INBOUND_AUDIO = "CLIENT_NO_INBOUND_AUDIO"
    const val ISSUE_CLIENT_BT_SCO_FAILED = "CLIENT_BT_SCO_FAILED"
    const val ISSUE_CLIENT_AUDIO_FOCUS_LOST = "CLIENT_AUDIO_FOCUS_LOST"

    // Candidate reason codes
    const val REASON_RX_VOICE_CALL = "SWITCH_RX_VOICE_CALL"
    const val REASON_RX_VOICE_DOWNLINK = "SWITCH_RX_VOICE_DOWNLINK"
    const val REASON_RX_VOICE_COMM = "SWITCH_RX_VOICE_COMM"
    const val REASON_RX_RATE_48K = "SWITCH_RX_RATE_48K"
    const val REASON_RX_RATE_16K = "SWITCH_RX_RATE_16K"
    const val REASON_RX_RATE_8K = "SWITCH_RX_RATE_8K"
    const val REASON_ENABLE_AFTER_ANSWER = "ENABLE_AFTER_ANSWER"
    const val REASON_DISABLE_AFTER_ANSWER = "DISABLE_AFTER_ANSWER"
    const val REASON_TX_MONO = "SWITCH_TX_MONO"
    const val REASON_TX_STEREO = "SWITCH_TX_STEREO"
    const val REASON_TX_RATE_16K = "SWITCH_TX_RATE_16K"
    const val REASON_TX_RATE_48K = "SWITCH_TX_RATE_48K"
    const val REASON_TX_RATE_8K = "SWITCH_TX_RATE_8K"
    const val REASON_TX_USAGE_CALL_ASSISTANT = "SWITCH_TX_USAGE_CALL_ASSISTANT"
    const val REASON_TX_USAGE_SIGNALLING = "SWITCH_TX_USAGE_SIGNALLING"
    const val REASON_TX_USAGE_VOICE_COMM = "SWITCH_TX_USAGE_VOICE_COMM"
    const val REASON_TX_USAGE_MEDIA = "SWITCH_TX_USAGE_MEDIA"
    const val REASON_SERVER_DISABLE_AGC = "SERVER_DISABLE_AGC"
    const val REASON_DISABLE_TELEPHONY_ROUTE = "DISABLE_TELEPHONY_ROUTE"
    const val REASON_ENABLE_TELEPHONY_ROUTE = "ENABLE_TELEPHONY_ROUTE"
    const val REASON_SILENCE_MTK_HAL = "SILENCE_MTK_HAL"
    const val REASON_SILENCE_AOSP_ONLY = "SILENCE_AOSP_ONLY"
    const val REASON_CLIENT_SW_AEC = "CLIENT_SW_AEC"
    const val REASON_CLIENT_HW_AEC = "CLIENT_HW_AEC"
    const val REASON_CLIENT_SW_NS = "CLIENT_SW_NS"
    const val REASON_CLIENT_MIC_RAW = "CLIENT_MIC_RAW"
    const val REASON_CLIENT_MIC_VOICE_COMM = "CLIENT_MIC_VOICE_COMM"
    const val REASON_CLIENT_LEGACY_BT_SCO = "CLIENT_LEGACY_BT_SCO"

    /** Android AudioDeviceInfo.TYPE_TELEPHONY constant (kept numeric for pure JVM compatibility). */
    const val AUDIO_DEVICE_TYPE_TELEPHONY = 18

    val HARD_FAILURE_ISSUES = setOf(
        ISSUE_RX_INIT_FAILED,
        ISSUE_TX_INIT_FAILED,
        ISSUE_TX_NO_TELEPHONY_DEVICE,
        ISSUE_TX_WRONG_ROUTE,
        ISSUE_TX_CALL_MUTED,
        ISSUE_TX_TRACK_GAIN_INF,
        ISSUE_TX_MEDIA_VOLUME_ZERO,
        ISSUE_CLIENT_BT_SCO_FAILED
    )
}

data class ServerAudioProfile(
    val rxSource: String = AudioCompatConstants.RX_VOICE_DOWNLINK,
    val rxSampleRate: Int = 16_000,
    val txUsage: String = AudioCompatConstants.TX_USAGE_MEDIA,
    val txSampleRate: Int = 48_000,
    val txStereo: Boolean = true,
    val afterAnswerFreshTrack: Boolean = true,
    val routeToTelephony: Boolean = true,
    val silenceMode: String = AudioCompatConstants.SILENCE_AUTO,
    val rxAgc: Boolean = true,
    val autoAdapted: Boolean = true
) {
    fun normalized(): ServerAudioProfile {
        val cleanRx = when (rxSource.trim().uppercase(Locale.ROOT)) {
            AudioCompatConstants.RX_VOICE_CALL -> AudioCompatConstants.RX_VOICE_CALL
            AudioCompatConstants.RX_VOICE_COMMUNICATION -> AudioCompatConstants.RX_VOICE_COMMUNICATION
            else -> AudioCompatConstants.RX_VOICE_DOWNLINK
        }
        val cleanRxRate = when (rxSampleRate) {
            8_000 -> 8_000
            48_000 -> 48_000
            else -> 16_000
        }
        val cleanTxUsage = when (txUsage.trim().uppercase(Locale.ROOT)) {
            AudioCompatConstants.TX_USAGE_CALL_ASSISTANT -> AudioCompatConstants.TX_USAGE_CALL_ASSISTANT
            AudioCompatConstants.TX_USAGE_SIGNALLING -> AudioCompatConstants.TX_USAGE_SIGNALLING
            AudioCompatConstants.TX_USAGE_VOICE_COMM -> AudioCompatConstants.TX_USAGE_VOICE_COMM
            else -> AudioCompatConstants.TX_USAGE_MEDIA
        }
        val cleanTxRate = when (txSampleRate) {
            8_000 -> 8_000
            16_000 -> 16_000
            else -> 48_000
        }
        val cleanSilence = when (silenceMode.trim().uppercase(Locale.ROOT)) {
            AudioCompatConstants.SILENCE_MTK_HAL -> AudioCompatConstants.SILENCE_MTK_HAL
            AudioCompatConstants.SILENCE_AOSP_ONLY -> AudioCompatConstants.SILENCE_AOSP_ONLY
            AudioCompatConstants.SILENCE_NONE -> AudioCompatConstants.SILENCE_NONE
            else -> AudioCompatConstants.SILENCE_AUTO
        }
        return copy(
            rxSource = cleanRx,
            rxSampleRate = cleanRxRate,
            txUsage = cleanTxUsage,
            txSampleRate = cleanTxRate,
            silenceMode = cleanSilence
        )
    }

    /** Stable fingerprint of active audio parameters (ignores autoAdapted flag). */
    fun profileKey(): String {
        val n = normalized()
        return "${n.rxSource}:${n.rxSampleRate}:${if (n.rxAgc) "agc" else "noagc"}|${n.txUsage}:${n.txSampleRate}:${if (n.txStereo) "2ch" else "1ch"}:" +
            "${if (n.afterAnswerFreshTrack) "aa" else "im"}:${if (n.routeToTelephony) "tel" else "def"}|${n.silenceMode}"
    }

    fun shortSummary(): String {
        val n = normalized()
        val rxShort = when (n.rxSource) {
            AudioCompatConstants.RX_VOICE_CALL -> "VOICE_CALL"
            AudioCompatConstants.RX_VOICE_COMMUNICATION -> "VOICE_COMM"
            else -> "DOWNLINK"
        }
        val agcSuffix = if (n.rxAgc) "" else " noAGC"
        val ch = if (n.txStereo) "Stereo" else "Mono"
        val aa = if (n.afterAnswerFreshTrack) "AA" else "Direct"
        val sil = when (n.silenceMode) {
            AudioCompatConstants.SILENCE_MTK_HAL -> "MTK HAL"
            AudioCompatConstants.SILENCE_AOSP_ONLY -> "AOSP"
            AudioCompatConstants.SILENCE_NONE -> "Off"
            else -> "Auto"
        }
        return "RX $rxShort ${n.rxSampleRate / 1000}k$agcSuffix · TX ${n.txUsage} ${n.txSampleRate / 1000}k $ch ($aa) · Mute $sil"
    }

    fun toJson(): JSONObject {
        val n = normalized()
        return JSONObject().apply {
            put("rx_source", n.rxSource)
            put("rx_sample_rate", n.rxSampleRate)
            put("tx_usage", n.txUsage)
            put("tx_sample_rate", n.txSampleRate)
            put("tx_stereo", n.txStereo)
            put("after_answer_fresh_track", n.afterAnswerFreshTrack)
            put("route_to_telephony", n.routeToTelephony)
            put("silence_mode", n.silenceMode)
            put("rx_agc", n.rxAgc)
            put("auto_adapted", n.autoAdapted)
        }
    }

    companion object {
        fun fromJson(obj: JSONObject?): ServerAudioProfile {
            if (obj == null) return ServerAudioProfile()
            return ServerAudioProfile(
                rxSource = obj.optString("rx_source", AudioCompatConstants.RX_VOICE_DOWNLINK),
                rxSampleRate = obj.optInt("rx_sample_rate", 16_000),
                txUsage = obj.optString("tx_usage", AudioCompatConstants.TX_USAGE_MEDIA),
                txSampleRate = obj.optInt("tx_sample_rate", 48_000),
                txStereo = obj.optBoolean("tx_stereo", true),
                afterAnswerFreshTrack = obj.optBoolean("after_answer_fresh_track", true),
                routeToTelephony = obj.optBoolean("route_to_telephony", true),
                silenceMode = obj.optString("silence_mode", AudioCompatConstants.SILENCE_AUTO),
                rxAgc = obj.optBoolean("rx_agc", true),
                autoAdapted = obj.optBoolean("auto_adapted", true)
            ).normalized()
        }

        fun fromJsonString(raw: String?): ServerAudioProfile? {
            if (raw.isNullOrBlank()) return null
            return runCatching { fromJson(JSONObject(raw)) }.getOrNull()
        }
    }
}

data class ClientAudioProfile(
    val hwAec: Boolean = true,
    val hwNs: Boolean = true,
    val legacyBtScoFallback: Boolean = false,
    val micSource: String = AudioCompatConstants.CLIENT_MIC_VOICE_COMM,
    val autoAdapted: Boolean = true
) {
    fun normalized(): ClientAudioProfile {
        val cleanMic = when (micSource.trim().uppercase(Locale.ROOT)) {
            AudioCompatConstants.CLIENT_MIC_RAW -> AudioCompatConstants.CLIENT_MIC_RAW
            else -> AudioCompatConstants.CLIENT_MIC_VOICE_COMM
        }
        return copy(micSource = cleanMic)
    }

    fun profileKey(): String {
        val n = normalized()
        return "${if (n.hwAec) "hwaec" else "swaec"}:${if (n.hwNs) "hwns" else "swns"}:${if (n.legacyBtScoFallback) "legbt" else "modbt"}:${n.micSource}"
    }

    fun shortSummary(): String {
        val n = normalized()
        val aec = if (n.hwAec) "HW AEC" else "SW AEC"
        val ns = if (n.hwNs) "HW NS" else "SW NS"
        val mic = if (n.micSource == AudioCompatConstants.CLIENT_MIC_RAW) " · Raw MIC" else ""
        val bt = if (n.legacyBtScoFallback) " · Legacy BT" else ""
        return "$aec · $ns$mic$bt"
    }

    fun toJson(): JSONObject {
        val n = normalized()
        return JSONObject().apply {
            put("hw_aec", n.hwAec)
            put("hw_ns", n.hwNs)
            put("legacy_bt_sco_fallback", n.legacyBtScoFallback)
            put("mic_source", n.micSource)
            put("auto_adapted", n.autoAdapted)
        }
    }

    companion object {
        fun fromJson(obj: JSONObject?): ClientAudioProfile {
            if (obj == null) return ClientAudioProfile()
            return ClientAudioProfile(
                hwAec = obj.optBoolean("hw_aec", true),
                hwNs = obj.optBoolean("hw_ns", true),
                legacyBtScoFallback = obj.optBoolean("legacy_bt_sco_fallback", false),
                micSource = obj.optString("mic_source", AudioCompatConstants.CLIENT_MIC_VOICE_COMM),
                autoAdapted = obj.optBoolean("auto_adapted", true)
            ).normalized()
        }

        fun fromJsonString(raw: String?): ClientAudioProfile? {
            if (raw.isNullOrBlank()) return null
            return runCatching { fromJson(JSONObject(raw)) }.getOrNull()
        }
    }
}

data class DeviceAudioCapabilities(
    val deviceModel: String = "",
    val manufacturer: String = "",
    val socFamily: String = AudioCompatConstants.SOC_OTHER,
    val romFamily: String = "AOSP",
    val sdkInt: Int = 0,
    val hasTelephonyTxDevice: Boolean = true,
    val telephonyTxRates: List<Int> = emptyList(),
    val telephonyTxStereo: Boolean = true,
    val telephonyTxMono: Boolean = true,
    val hasIncallMusicProfile: Boolean = false,
    val voiceDownlinkOk: Boolean? = null,
    val voiceCallOk: Boolean? = null,
    val privAudioReady: Boolean = false,
    val rootAvailable: Boolean = false,
    val policySource: String = "fallback",
    val probedAtMs: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("device_model", deviceModel)
        put("manufacturer", manufacturer)
        put("soc_family", socFamily)
        put("rom_family", romFamily)
        put("sdk_int", sdkInt)
        put("has_telephony_tx_device", hasTelephonyTxDevice)
        put("telephony_tx_rates", JSONArray(telephonyTxRates))
        put("telephony_tx_stereo", telephonyTxStereo)
        put("telephony_tx_mono", telephonyTxMono)
        put("has_incall_music_profile", hasIncallMusicProfile)
        if (voiceDownlinkOk != null) put("voice_downlink_ok", voiceDownlinkOk)
        if (voiceCallOk != null) put("voice_call_ok", voiceCallOk)
        put("priv_audio_ready", privAudioReady)
        put("root_available", rootAvailable)
        put("policy_source", policySource)
        put("probed_at_ms", probedAtMs)
    }

    companion object {
        fun fromJson(obj: JSONObject?): DeviceAudioCapabilities? {
            if (obj == null) return null
            val ratesArr = obj.optJSONArray("telephony_tx_rates")
            val rates = mutableListOf<Int>()
            if (ratesArr != null) {
                for (i in 0 until ratesArr.length()) {
                    val v = ratesArr.optInt(i, 0)
                    if (v > 0) rates.add(v)
                }
            }
            return DeviceAudioCapabilities(
                deviceModel = obj.optString("device_model", ""),
                manufacturer = obj.optString("manufacturer", ""),
                socFamily = obj.optString("soc_family", AudioCompatConstants.SOC_OTHER),
                romFamily = obj.optString("rom_family", "AOSP"),
                sdkInt = obj.optInt("sdk_int", 0),
                hasTelephonyTxDevice = obj.optBoolean("has_telephony_tx_device", true),
                telephonyTxRates = rates.distinct().sorted(),
                telephonyTxStereo = obj.optBoolean("telephony_tx_stereo", true),
                telephonyTxMono = obj.optBoolean("telephony_tx_mono", true),
                hasIncallMusicProfile = obj.optBoolean("has_incall_music_profile", false),
                voiceDownlinkOk = if (obj.has("voice_downlink_ok") && !obj.isNull("voice_downlink_ok")) obj.optBoolean("voice_downlink_ok") else null,
                voiceCallOk = if (obj.has("voice_call_ok") && !obj.isNull("voice_call_ok")) obj.optBoolean("voice_call_ok") else null,
                privAudioReady = obj.optBoolean("priv_audio_ready", false),
                rootAvailable = obj.optBoolean("root_available", false),
                policySource = obj.optString("policy_source", "fallback"),
                probedAtMs = obj.optLong("probed_at_ms", 0L)
            )
        }

        fun fromJsonString(raw: String?): DeviceAudioCapabilities? {
            if (raw.isNullOrBlank()) return null
            return runCatching { fromJson(JSONObject(raw)) }.getOrNull()
        }
    }
}

/** Privacy-safe per-call audio telemetry (contains zero phone numbers, contacts, IPs, or audio recordings). */
data class CallAudioReport(
    val callIdShort: String = "",
    val direction: String = "unknown",
    val durationSec: Int = 0,
    val timestampMs: Long = 0L,
    val rxInitError: String = "",
    val rxSilentMs: Long = 0L,
    val rxActiveMs: Long = 0L,
    val rxPeakDbfs: Int = -120,
    val txInitError: String = "",
    val txRoutedType: Int = -1,
    val txPreferredTelephonySet: Boolean = false,
    val txOutputDeviceAvailable: Boolean = true,
    val txCallMuted: Boolean = false,
    val txTrackGainInf: Boolean = false,
    val txFreshTrackUsed: Boolean = false,
    val txMediaVolumeZero: Boolean = false,
    val routingMode: String = "",
    val serverAudioMode: Int = 0,
    val serverMicMuted: Boolean = true,
    val serverTelecomMuted: Boolean = true,
    val serverVoiceMuted: Boolean = true,
    val halMuteApplied: Boolean = false,
    val clientInboundRtpPackets: Long = -1L,
    val clientOutboundRtpPackets: Long = -1L,
    val clientInboundAudioLevel: Double = -1.0,
    val clientOutboundAudioLevel: Double = -1.0,
    val clientIceConnected: Boolean = true,
    val clientAudioFocusLost: Boolean = false,
    val clientBtScoFailed: Boolean = false,
    val serverProfileUsed: ServerAudioProfile? = null,
    val clientProfileUsed: ClientAudioProfile? = null,
    val detectedIssues: List<String> = emptyList()
) {
    fun hasHardTechnicalFailure(): Boolean =
        detectedIssues.any { it in AudioCompatConstants.HARD_FAILURE_ISSUES }

    fun withAnalyzedIssues(): CallAudioReport =
        copy(detectedIssues = AudioCompatEngine.analyzeCallReport(this))

    fun toJson(): JSONObject = JSONObject().apply {
        put("call_id_short", callIdShort.take(12))
        put("direction", direction)
        put("duration_sec", durationSec)
        put("timestamp_ms", timestampMs)
        put("rx_init_error", rxInitError.take(120))
        put("rx_silent_ms", rxSilentMs)
        put("rx_active_ms", rxActiveMs)
        put("rx_peak_dbfs", rxPeakDbfs)
        put("tx_init_error", txInitError.take(120))
        put("tx_routed_type", txRoutedType)
        put("tx_preferred_telephony_set", txPreferredTelephonySet)
        put("tx_output_device_available", txOutputDeviceAvailable)
        put("tx_call_muted", txCallMuted)
        put("tx_track_gain_inf", txTrackGainInf)
        put("tx_fresh_track_used", txFreshTrackUsed)
        if (txMediaVolumeZero) put("tx_media_volume_zero", true)
        if (routingMode.isNotBlank()) put("routing_mode", routingMode)
        put("server_audio_mode", serverAudioMode)
        put("server_mic_muted", serverMicMuted)
        put("server_telecom_muted", serverTelecomMuted)
        put("server_voice_muted", serverVoiceMuted)
        put("hal_mute_applied", halMuteApplied)
        put("client_in_rtp_pkts", clientInboundRtpPackets)
        put("client_out_rtp_pkts", clientOutboundRtpPackets)
        put("client_in_audio_level", clientInboundAudioLevel)
        put("client_out_audio_level", clientOutboundAudioLevel)
        put("client_ice_connected", clientIceConnected)
        put("client_audio_focus_lost", clientAudioFocusLost)
        put("client_bt_sco_failed", clientBtScoFailed)
        serverProfileUsed?.let { put("server_profile", it.toJson()) }
        clientProfileUsed?.let { put("client_profile", it.toJson()) }
        put("detected_issues", JSONArray(detectedIssues))
    }

    companion object {
        fun fromJson(obj: JSONObject?): CallAudioReport? {
            if (obj == null) return null
            val issuesArr = obj.optJSONArray("detected_issues")
            val issues = mutableListOf<String>()
            if (issuesArr != null) {
                for (i in 0 until issuesArr.length()) {
                    val v = issuesArr.optString(i, "").trim()
                    if (v.isNotEmpty()) issues.add(v)
                }
            }
            return CallAudioReport(
                callIdShort = obj.optString("call_id_short", ""),
                direction = obj.optString("direction", "unknown"),
                durationSec = obj.optInt("duration_sec", 0),
                timestampMs = obj.optLong("timestamp_ms", 0L),
                rxInitError = obj.optString("rx_init_error", ""),
                rxSilentMs = obj.optLong("rx_silent_ms", 0L),
                rxActiveMs = obj.optLong("rx_active_ms", 0L),
                rxPeakDbfs = obj.optInt("rx_peak_dbfs", -120),
                txInitError = obj.optString("tx_init_error", ""),
                txRoutedType = obj.optInt("tx_routed_type", -1),
                txPreferredTelephonySet = obj.optBoolean("tx_preferred_telephony_set", false),
                txOutputDeviceAvailable = obj.optBoolean("tx_output_device_available", true),
                txCallMuted = obj.optBoolean("tx_call_muted", false),
                txTrackGainInf = obj.optBoolean("tx_track_gain_inf", false),
                txFreshTrackUsed = obj.optBoolean("tx_fresh_track_used", false),
                txMediaVolumeZero = obj.optBoolean("tx_media_volume_zero", false),
                routingMode = obj.optString("routing_mode", ""),
                serverAudioMode = obj.optInt("server_audio_mode", 0),
                serverMicMuted = obj.optBoolean("server_mic_muted", true),
                serverTelecomMuted = obj.optBoolean("server_telecom_muted", true),
                serverVoiceMuted = obj.optBoolean("server_voice_muted", true),
                halMuteApplied = obj.optBoolean("hal_mute_applied", false),
                clientInboundRtpPackets = obj.optLong("client_in_rtp_pkts", -1L),
                clientOutboundRtpPackets = obj.optLong("client_out_rtp_pkts", -1L),
                clientInboundAudioLevel = obj.optDouble("client_in_audio_level", -1.0),
                clientOutboundAudioLevel = obj.optDouble("client_out_audio_level", -1.0),
                clientIceConnected = obj.optBoolean("client_ice_connected", true),
                clientAudioFocusLost = obj.optBoolean("client_audio_focus_lost", false),
                clientBtScoFailed = obj.optBoolean("client_bt_sco_failed", false),
                serverProfileUsed = obj.optJSONObject("server_profile")?.let { ServerAudioProfile.fromJson(it) },
                clientProfileUsed = obj.optJSONObject("client_profile")?.let { ClientAudioProfile.fromJson(it) },
                detectedIssues = issues
            )
        }

        fun fromJsonString(raw: String?): CallAudioReport? {
            if (raw.isNullOrBlank()) return null
            return runCatching { fromJson(JSONObject(raw)) }.getOrNull()
        }
    }
}

data class AudioCompatCandidate(
    val serverProfile: ServerAudioProfile? = null,
    val clientProfile: ClientAudioProfile? = null,
    val reasonCode: String,
    val severity: String = "guided"
) {
    fun pairKey(fallbackServer: ServerAudioProfile, fallbackClient: ClientAudioProfile): String =
        "${(serverProfile ?: fallbackServer).profileKey()}||${(clientProfile ?: fallbackClient).profileKey()}"

    fun toJson(): JSONObject = JSONObject().apply {
        serverProfile?.let { put("server_profile", it.toJson()) }
        clientProfile?.let { put("client_profile", it.toJson()) }
        put("reason_code", reasonCode)
        put("severity", severity)
    }

    companion object {
        fun fromJson(obj: JSONObject?): AudioCompatCandidate? {
            if (obj == null) return null
            val reason = obj.optString("reason_code", "").trim()
            if (reason.isEmpty()) return null
            return AudioCompatCandidate(
                serverProfile = obj.optJSONObject("server_profile")?.let { ServerAudioProfile.fromJson(it) },
                clientProfile = obj.optJSONObject("client_profile")?.let { ClientAudioProfile.fromJson(it) },
                reasonCode = reason,
                severity = obj.optString("severity", "guided")
            )
        }
    }
}

data class PolicyProbeSummary(
    val hasIncallMusicProfile: Boolean = false,
    val hasTelephonyTxPort: Boolean = false,
    val rates: List<Int> = emptyList(),
    val supportsStereo: Boolean = true,
    val supportsMono: Boolean = true
)

enum class FlingerTxTrackState {
    UNKNOWN,
    ACTIVE_UNMUTED,
    MUTED_INF
}

object AudioCompatEngine {
    private val rateTokenRegex = Regex("""\b(8000|16000|24000|32000|44100|48000)\b""")
    private val flingerGainInfRegex = Regex("""(?i)(gaindb\s*=\s*-inf|volume[^,\n]*-inf|gain[^,\n]*-inf|\b0\.000\s+0\.000\b|(?:\s|^)-inf\b)""")
    private val flingerActiveFiniteGainRegex = Regex("""(?i)(?:\byes\b.*?-?\d+\.\d+\s+-?\d+\.\d+|gaindb\s*=\s*-?\d+(?:\.\d+)?)""")
    private val flingerInactiveTrackRegex = Regex("""(?i)^\s*(?:\d+\s+)?no\s+\d+\b""")
    private val callMutingRegex = Regex("""(?i)(call:\s*muting|mutebycall|muted\s+for\s+call|player\s+muted\s+by\s+call)""")
    private val unmutingRegex = Regex("""(?i)(call:\s*unmut|unmuting\s+player|unmute\s+player)""")
    private val releasingRegex = Regex("""(?i)(releasing\s+player|player\s+piid:\s*\d+\s+released|\bstate\s*:\s*released\b)""")
    private val newPlayerRegex = Regex("""(?i)\bnew\s+player\b""")
    private val piidRegex = Regex("""(?i)\bpiid[:=]\s*(\d+)\b""")
    private val sessionIdRegex = Regex("""(?i)\bsessionId[:=]\s*(\d+)\b""")
    private val stateStartedRegex = Regex("""(?i)\bstate\s*:\s*started\b""")
    private val mutedByCallLineRegex = Regex("""(?i)(mutedState\s*:\s*[^,\s]*call|mutedByCall)""")
    private val mutedPiidsListRegex = Regex("""(?i)muted\s+player\s+piids\s+due\s+to\s+call[^:\n]*:\s*(.*)""")
    private val digitsRegex = Regex("""\d+""")

    fun detectSocFamily(
        hardware: String,
        board: String,
        socManufacturer: String = "",
        socModel: String = ""
    ): String {
        if (SharedHelpers.isMediaTekHal(hardware, board, socManufacturer)) {
            return AudioCompatConstants.SOC_MTK
        }
        val joined = listOf(hardware, board, socManufacturer, socModel)
            .joinToString(" ")
            .lowercase(Locale.ROOT)
        return when {
            "qcom" in joined || "qualcomm" in joined || "snapdragon" in joined ||
                Regex("""\b(sm|sdm|msm|sd|lahaina|taro|kalama|pineapple|sun|kona|bengal|trinket)\d*\b""").containsMatchIn(joined) ->
                AudioCompatConstants.SOC_QCOM
            "exynos" in joined || "universal" in joined || "samsungexynos" in joined || "s5e" in joined ->
                AudioCompatConstants.SOC_EXYNOS
            "tensor" in joined || "gs101" in joined || "gs201" in joined || "zuma" in joined || "zumapro" in joined || "slider" in joined || "cloudripper" in joined ->
                AudioCompatConstants.SOC_TENSOR
            "kirin" in joined || "hi36" in joined || "hi62" in joined || "hisilicon" in joined ->
                AudioCompatConstants.SOC_KIRIN
            else -> AudioCompatConstants.SOC_OTHER
        }
    }

    /**
     * Parses `audio_policy_configuration.xml` OR `dumpsys media.audio_policy` text for `incall_music`
     * and `AUDIO_DEVICE_OUT_TELEPHONY_TX` supported sampling rates and channel masks.
     */
    fun parseAudioPolicyCapabilities(policyText: String): PolicyProbeSummary {
        if (policyText.isBlank()) return PolicyProbeSummary()
        val lines = policyText.lineSequence().toList()
        var hasIncall = false
        var hasTelTx = false
        val rates = LinkedHashSet<Int>()
        var sawStereo = false
        var sawMono = false

        for (i in lines.indices) {
            val line = lines[i]
            val lower = line.lowercase(Locale.ROOT)
            val isIncallLine = "incall_music" in lower || "incall music" in lower
            val isTelTxLine = "telephony_tx" in lower || "audio_device_out_telephony_tx" in lower
            if (!isIncallLine && !isTelTxLine) continue
            if (isIncallLine) hasIncall = true
            if (isTelTxLine) hasTelTx = true

            // Scan the matching XML tag / dumpsys block (up to 12 following lines or until closing tag).
            val endIdx = minOf(lines.size - 1, i + 12)
            for (j in i..endIdx) {
                val blockLine = lines[j]
                val blockLower = blockLine.lowercase(Locale.ROOT)
                for (m in rateTokenRegex.findAll(blockLine)) {
                    m.groupValues[1].toIntOrNull()?.let { rates.add(it) }
                }
                if ("channel_out_stereo" in blockLower || "stereo" in blockLower || "0x3" in blockLower) {
                    sawStereo = true
                }
                if ("channel_out_mono" in blockLower || "mono" in blockLower || "0x1" in blockLower) {
                    sawMono = true
                }
                if (j > i && ("</mixport>" in blockLower || "</deviceport>" in blockLower || blockLine.trim().isEmpty())) {
                    break
                }
            }
        }
        return PolicyProbeSummary(
            hasIncallMusicProfile = hasIncall,
            hasTelephonyTxPort = hasTelTx,
            rates = rates.sorted(),
            supportsStereo = if (sawStereo || sawMono) sawStereo else true,
            supportsMono = if (sawStereo || sawMono) sawMono else true
        )
    }

    /**
     * Inspects `dumpsys media.audio_flinger` (read-only root check) inside `incall_music` / `TELEPHONY_TX`
     * threads to distinguish an actively playing unmuted track from a `-inf` dB muted track.
     * Ignores inactive (`no`) tracks and never extracts PII.
     */
    fun parseFlingerTxState(
        flingerDump: String,
        uid: Int = -1,
        activeSessionId: Int = -1
    ): FlingerTxTrackState {
        if (flingerDump.isBlank()) return FlingerTxTrackState.UNKNOWN
        val lines = flingerDump.lineSequence().toList()
        val uidToken = if (uid > 0) Regex("""\b$uid\b""") else null
        val sessionToken = if (activeSessionId > 0) Regex("""\b$activeSessionId\b""") else null
        var inIncallOutput = false
        var sessionResult: FlingerTxTrackState? = null
        var uidResult: FlingerTxTrackState = FlingerTxTrackState.UNKNOWN

        for (i in lines.indices) {
            val line = lines[i]
            val lower = line.lowercase(Locale.ROOT)
            if ("output thread" in lower || "playback thread" in lower) {
                inIncallOutput = "incall_music" in lower || "telephony_tx" in lower
            } else if ("incall_music" in lower || "telephony_tx" in lower) {
                inIncallOutput = true
            }
            if (!inIncallOutput) continue
            if (flingerInactiveTrackRegex.containsMatchIn(line)) continue

            val matchesUid = uidToken == null || uidToken.containsMatchIn(line)
            if (!matchesUid) continue

            val nextLine = if (uid > 0 && i + 1 < lines.size) lines[i + 1] else ""
            val isMutedInf = flingerGainInfRegex.containsMatchIn(line) ||
                (nextLine.isNotBlank() && flingerGainInfRegex.containsMatchIn(nextLine))
            val isActiveUnmuted = !isMutedInf && flingerActiveFiniteGainRegex.containsMatchIn(line)
            val lineState = when {
                isMutedInf -> FlingerTxTrackState.MUTED_INF
                isActiveUnmuted -> FlingerTxTrackState.ACTIVE_UNMUTED
                else -> FlingerTxTrackState.UNKNOWN
            }
            if (lineState == FlingerTxTrackState.UNKNOWN) continue

            if (sessionToken != null && sessionToken.containsMatchIn(line)) {
                sessionResult = if (lineState == FlingerTxTrackState.ACTIVE_UNMUTED) {
                    FlingerTxTrackState.ACTIVE_UNMUTED
                } else {
                    sessionResult ?: FlingerTxTrackState.MUTED_INF
                }
            } else if (uidResult != FlingerTxTrackState.ACTIVE_UNMUTED) {
                uidResult = lineState
            }
        }
        return sessionResult ?: uidResult
    }

    /**
     * Parses `dumpsys media.audio_flinger` output (read-only root check) for an incall_music / TELEPHONY_TX
     * track muted at `-inf` dB gain. Never extracts phone numbers or user strings.
     */
    fun parseFlingerTxGainInf(flingerDump: String, uid: Int = -1, activeSessionId: Int = -1): Boolean =
        parseFlingerTxState(flingerDump, uid = uid, activeSessionId = activeSessionId) == FlingerTxTrackState.MUTED_INF

    /**
     * Parses `dumpsys audio` output for Android `PlaybackActivityMonitor` "call: muting" state
     * affecting our app's CURRENTLY active (`state:started`) player.
     *
     * Ignores stale/historical events in `dumpsys audio`'s rolling ring buffer belonging to
     * previously released tracks (e.g. replaced pre-call tracks or earlier calls).
     */
    fun parseAudioCallMuted(
        audioDump: String,
        uid: Int = -1,
        pid: Int = -1,
        activeSessionId: Int = -1
    ): Boolean {
        if (audioDump.isBlank()) return false
        val uidRegex = if (uid > 0) Regex("""(?i)(?:u(?:id)?/pid:$uid/|uid[:=]$uid\b)""") else null
        val pidRegex = if (pid > 0) Regex("""(?i)(?:u(?:id)?/pid:\d+/$pid\b|pid[:=]$pid\b)""") else null
        fun matchesOwner(line: String): Boolean {
            if (uidRegex == null && pidRegex == null) return true
            return uidRegex?.containsMatchIn(line) == true || pidRegex?.containsMatchIn(line) == true
        }

        val lines = audioDump.lineSequence().toList()
        var hasPlayersSection = false
        data class LivePlayer(val piid: Int, val sessionId: Int?, val explicitlyMutedByCall: Boolean)
        val startedPlayers = mutableListOf<LivePlayer>()
        var hasLiveMutedPiidsHeader = false
        val liveMutedPiids = HashSet<Int>()

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.equals("players:", ignoreCase = true) ||
                line.contains("AudioPlaybackConfiguration", ignoreCase = true)
            ) {
                hasPlayersSection = true
            }
            if (line.contains("AudioPlaybackConfiguration", ignoreCase = true) && matchesOwner(line)) {
                val piid = piidRegex.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                if (!stateStartedRegex.containsMatchIn(line)) continue
                val sid = sessionIdRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()
                val explicitMute = mutedByCallLineRegex.containsMatchIn(line)
                startedPlayers.add(LivePlayer(piid, sid, explicitMute))
                continue
            }
            val mutedListMatch = mutedPiidsListRegex.find(line)
            if (mutedListMatch != null) {
                hasLiveMutedPiidsHeader = true
                for (num in digitsRegex.findAll(mutedListMatch.groupValues[1])) {
                    num.value.toIntOrNull()?.let { liveMutedPiids.add(it) }
                }
            }
        }

        if (hasPlayersSection) {
            val scopedPlayers = if (activeSessionId > 0 && startedPlayers.any { it.sessionId != null }) {
                startedPlayers.filter { it.sessionId == activeSessionId }
            } else {
                startedPlayers
            }
            if (scopedPlayers.isEmpty()) return false
            if (scopedPlayers.any { it.explicitlyMutedByCall }) return true
            val activePiids = scopedPlayers.map { it.piid }.toSet()
            if (hasLiveMutedPiidsHeader) {
                return activePiids.any { it in liveMutedPiids }
            }
            val mutedByPiid = HashMap<Int, Boolean>()
            for (line in lines) {
                if (line.contains("AudioPlaybackConfiguration", ignoreCase = true)) continue
                val piid = piidRegex.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                if (piid !in activePiids) continue
                when {
                    callMutingRegex.containsMatchIn(line) -> mutedByPiid[piid] = true
                    unmutingRegex.containsMatchIn(line) || releasingRegex.containsMatchIn(line) -> mutedByPiid[piid] = false
                }
            }
            return mutedByPiid.values.any { it }
        }

        // Partial dump without live players: section — replay chronologically per piid so
        // unmuted or released players do not stay stuck as muted.
        val mutedByPiid = HashMap<Int, Boolean>()
        for (line in lines) {
            val piid = piidRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()
            when {
                callMutingRegex.containsMatchIn(line) && matchesOwner(line) -> {
                    mutedByPiid[piid ?: -1] = true
                }
                piid != null && (
                    unmutingRegex.containsMatchIn(line) ||
                        releasingRegex.containsMatchIn(line) ||
                        newPlayerRegex.containsMatchIn(line)
                    ) -> {
                    mutedByPiid.remove(piid)
                }
            }
        }
        return mutedByPiid.values.any { it }
    }

    /** Deterministically selects the best initial ServerAudioProfile from probed hardware capabilities. */
    fun recommendInitialServerProfile(caps: DeviceAudioCapabilities): ServerAudioProfile {
        val rxSource = when {
            caps.voiceDownlinkOk == false && caps.voiceCallOk != false -> AudioCompatConstants.RX_VOICE_CALL
            caps.voiceDownlinkOk == false && caps.voiceCallOk == false -> AudioCompatConstants.RX_VOICE_COMMUNICATION
            else -> AudioCompatConstants.RX_VOICE_DOWNLINK
        }
        val txRate = when {
            caps.telephonyTxRates.isEmpty() -> 48_000
            48_000 in caps.telephonyTxRates -> 48_000
            16_000 in caps.telephonyTxRates -> 16_000
            8_000 in caps.telephonyTxRates -> 8_000
            else -> 48_000
        }
        val txStereo = when {
            caps.telephonyTxStereo -> true
            caps.telephonyTxMono -> false
            else -> true
        }
        val silenceMode = when (caps.socFamily) {
            AudioCompatConstants.SOC_MTK -> AudioCompatConstants.SILENCE_MTK_HAL
            else -> AudioCompatConstants.SILENCE_AOSP_ONLY
        }
        return ServerAudioProfile(
            rxSource = rxSource,
            rxSampleRate = 16_000,
            txUsage = AudioCompatConstants.TX_USAGE_MEDIA,
            txSampleRate = txRate,
            txStereo = txStereo,
            afterAnswerFreshTrack = true,
            routeToTelephony = caps.hasTelephonyTxDevice,
            silenceMode = silenceMode,
            rxAgc = true,
            autoAdapted = true
        ).normalized()
    }

    fun recommendInitialClientProfile(romFamily: String, socFamily: String, sdkInt: Int): ClientAudioProfile {
        val legacyBt = romFamily.equals("OneUI", ignoreCase = true) && sdkInt in 31..33
        return ClientAudioProfile(
            hwAec = true,
            hwNs = true,
            legacyBtScoFallback = legacyBt,
            autoAdapted = true
        )
    }

    /** Analyzes raw per-call telemetry into structured, deterministic issue codes. */
    fun analyzeCallReport(r: CallAudioReport): List<String> {
        val issues = LinkedHashSet<String>()
        if (r.rxInitError.isNotBlank()) issues.add(AudioCompatConstants.ISSUE_RX_INIT_FAILED)
        if (r.txInitError.isNotBlank()) issues.add(AudioCompatConstants.ISSUE_TX_INIT_FAILED)
        if (!r.txOutputDeviceAvailable) issues.add(AudioCompatConstants.ISSUE_TX_NO_TELEPHONY_DEVICE)
        if (r.serverProfileUsed?.routeToTelephony != false &&
            r.txOutputDeviceAvailable &&
            r.txRoutedType >= 0 &&
            r.txRoutedType != AudioCompatConstants.AUDIO_DEVICE_TYPE_TELEPHONY
        ) {
            issues.add(AudioCompatConstants.ISSUE_TX_WRONG_ROUTE)
        }
        if (r.txCallMuted) issues.add(AudioCompatConstants.ISSUE_TX_CALL_MUTED)
        if (r.txTrackGainInf) issues.add(AudioCompatConstants.ISSUE_TX_TRACK_GAIN_INF)
        if (r.txMediaVolumeZero) issues.add(AudioCompatConstants.ISSUE_TX_MEDIA_VOLUME_ZERO)

        // Silence checks apply only to active calls long enough to carry speech (>= 4s).
        if (r.durationSec >= 4 && r.rxInitError.isBlank()) {
            val totalRxMs = r.rxSilentMs + r.rxActiveMs
            if (totalRxMs >= 3_000L && r.rxActiveMs == 0L && r.rxPeakDbfs <= -70) {
                issues.add(AudioCompatConstants.ISSUE_RX_SILENT)
            }
        }
        if (r.durationSec >= 4 && r.clientIceConnected) {
            if (r.clientOutboundRtpPackets == 0L) {
                issues.add(AudioCompatConstants.ISSUE_CLIENT_NO_OUTBOUND_AUDIO)
            }
            if (r.clientInboundRtpPackets == 0L) {
                issues.add(AudioCompatConstants.ISSUE_CLIENT_NO_INBOUND_AUDIO)
            }
        }
        val silenceExpected = r.routingMode != "phone_and_pc" &&
            r.serverProfileUsed?.silenceMode != AudioCompatConstants.SILENCE_NONE
        if (silenceExpected && r.durationSec >= 2 && !r.serverMicMuted && !r.serverTelecomMuted) {
            issues.add(AudioCompatConstants.ISSUE_SERVER_MIC_UNMUTED)
        }
        if (silenceExpected && r.durationSec >= 2 && !r.serverVoiceMuted && !r.halMuteApplied) {
            issues.add(AudioCompatConstants.ISSUE_SERVER_VOICE_UNMUTED)
        }
        if (r.clientBtScoFailed) issues.add(AudioCompatConstants.ISSUE_CLIENT_BT_SCO_FAILED)
        if (r.clientAudioFocusLost) issues.add(AudioCompatConstants.ISSUE_CLIENT_AUDIO_FOCUS_LOST)
        return issues.toList()
    }

    /**
     * Builds an ordered list of next compatibility candidates for a given [symptom] and optional [report],
     * skipping the currently active profile pair and any keys already in [triedKeys].
     */
    fun buildCandidateQueue(
        caps: DeviceAudioCapabilities?,
        currentServer: ServerAudioProfile,
        currentClient: ClientAudioProfile,
        symptom: String,
        report: CallAudioReport? = null,
        triedKeys: Set<String> = emptySet()
    ): List<AudioCompatCandidate> {
        val srv = currentServer.normalized()
        val cli = currentClient
        val currentPairKey = "${srv.profileKey()}||${cli.profileKey()}"
        val issues = report?.detectedIssues.orEmpty().toSet()
        val out = mutableListOf<AudioCompatCandidate>()
        val seenKeys = HashSet<String>(triedKeys).apply { add(currentPairKey) }

        fun addCandidate(
            nextServer: ServerAudioProfile? = null,
            nextClient: ClientAudioProfile? = null,
            reason: String,
            severity: String = "guided"
        ) {
            val s = nextServer?.copy(autoAdapted = false)?.normalized()
            val c = nextClient?.copy(autoAdapted = false)
            if (s == null && c == null) return
            val cand = AudioCompatCandidate(s, c, reason, severity)
            val key = cand.pairKey(srv, cli)
            if (seenKeys.add(key)) out.add(cand)
        }

        // 1. Telemetry-driven high-confidence hard failure fixes first!
        if (AudioCompatConstants.ISSUE_RX_INIT_FAILED in issues ||
            (symptom == AudioCompatConstants.SYMPTOM_NO_RX && AudioCompatConstants.ISSUE_RX_SILENT in issues)
        ) {
            if (srv.rxSource != AudioCompatConstants.RX_VOICE_CALL) {
                addCandidate(srv.copy(rxSource = AudioCompatConstants.RX_VOICE_CALL), reason = AudioCompatConstants.REASON_RX_VOICE_CALL, severity = "hard")
            }
            if (srv.rxSampleRate != 48_000) {
                addCandidate(srv.copy(rxSampleRate = 48_000), reason = AudioCompatConstants.REASON_RX_RATE_48K, severity = "hard")
            }
            if (srv.rxSource != AudioCompatConstants.RX_VOICE_COMMUNICATION) {
                addCandidate(srv.copy(rxSource = AudioCompatConstants.RX_VOICE_COMMUNICATION), reason = AudioCompatConstants.REASON_RX_VOICE_COMM, severity = "hard")
            }
        }

        if (AudioCompatConstants.ISSUE_TX_CALL_MUTED in issues ||
            AudioCompatConstants.ISSUE_TX_TRACK_GAIN_INF in issues ||
            AudioCompatConstants.ISSUE_TX_MEDIA_VOLUME_ZERO in issues
        ) {
            if (!srv.afterAnswerFreshTrack) {
                addCandidate(srv.copy(afterAnswerFreshTrack = true), reason = AudioCompatConstants.REASON_ENABLE_AFTER_ANSWER, severity = "hard")
            }
            if ((caps?.sdkInt ?: 0) >= 33 && srv.txUsage != AudioCompatConstants.TX_USAGE_CALL_ASSISTANT) {
                addCandidate(srv.copy(txUsage = AudioCompatConstants.TX_USAGE_CALL_ASSISTANT, afterAnswerFreshTrack = true), reason = AudioCompatConstants.REASON_TX_USAGE_CALL_ASSISTANT, severity = "hard")
            }
            if (srv.txUsage != AudioCompatConstants.TX_USAGE_SIGNALLING) {
                addCandidate(srv.copy(txUsage = AudioCompatConstants.TX_USAGE_SIGNALLING, afterAnswerFreshTrack = true), reason = AudioCompatConstants.REASON_TX_USAGE_SIGNALLING, severity = "hard")
            }
            if (srv.txUsage != AudioCompatConstants.TX_USAGE_VOICE_COMM) {
                addCandidate(srv.copy(txUsage = AudioCompatConstants.TX_USAGE_VOICE_COMM, afterAnswerFreshTrack = true), reason = AudioCompatConstants.REASON_TX_USAGE_VOICE_COMM, severity = "hard")
            }
        }

        if (AudioCompatConstants.ISSUE_TX_WRONG_ROUTE in issues || AudioCompatConstants.ISSUE_TX_INIT_FAILED in issues) {
            if (srv.txStereo) {
                addCandidate(srv.copy(txStereo = false), reason = AudioCompatConstants.REASON_TX_MONO, severity = "hard")
            }
            if (srv.txSampleRate != 16_000) {
                addCandidate(srv.copy(txSampleRate = 16_000), reason = AudioCompatConstants.REASON_TX_RATE_16K, severity = "hard")
            }
            if (srv.txUsage != AudioCompatConstants.TX_USAGE_SIGNALLING) {
                addCandidate(srv.copy(txUsage = AudioCompatConstants.TX_USAGE_SIGNALLING), reason = AudioCompatConstants.REASON_TX_USAGE_SIGNALLING, severity = "hard")
            }
            if (srv.txUsage != AudioCompatConstants.TX_USAGE_VOICE_COMM) {
                addCandidate(srv.copy(txUsage = AudioCompatConstants.TX_USAGE_VOICE_COMM), reason = AudioCompatConstants.REASON_TX_USAGE_VOICE_COMM, severity = "hard")
            }
        }

        if (AudioCompatConstants.ISSUE_TX_NO_TELEPHONY_DEVICE in issues && srv.routeToTelephony) {
            addCandidate(srv.copy(routeToTelephony = false), reason = AudioCompatConstants.REASON_DISABLE_TELEPHONY_ROUTE, severity = "hard")
        }

        if (AudioCompatConstants.ISSUE_CLIENT_BT_SCO_FAILED in issues && !cli.legacyBtScoFallback) {
            addCandidate(nextClient = cli.copy(legacyBtScoFallback = true), reason = AudioCompatConstants.REASON_CLIENT_LEGACY_BT_SCO, severity = "hard")
        }

        // For AUTO_HARD_FAIL mode, stop here: never guess subjective changes automatically!
        if (symptom == AudioCompatConstants.SYMPTOM_AUTO_HARD_FAIL) {
            return out
        }

        // 2. Symptom-guided systematic fallback ladder for interactive wizard.
        when (symptom) {
            AudioCompatConstants.SYMPTOM_NO_RX -> {
                if (srv.rxSource != AudioCompatConstants.RX_VOICE_CALL) {
                    addCandidate(srv.copy(rxSource = AudioCompatConstants.RX_VOICE_CALL), reason = AudioCompatConstants.REASON_RX_VOICE_CALL)
                }
                if (srv.rxSampleRate != 48_000) {
                    addCandidate(srv.copy(rxSampleRate = 48_000), reason = AudioCompatConstants.REASON_RX_RATE_48K)
                } else {
                    addCandidate(srv.copy(rxSampleRate = 16_000), reason = AudioCompatConstants.REASON_RX_RATE_16K)
                }
                if (srv.rxSampleRate != 8_000) {
                    addCandidate(srv.copy(rxSampleRate = 8_000), reason = AudioCompatConstants.REASON_RX_RATE_8K)
                }
                if (srv.rxSource != AudioCompatConstants.RX_VOICE_DOWNLINK) {
                    addCandidate(srv.copy(rxSource = AudioCompatConstants.RX_VOICE_DOWNLINK), reason = AudioCompatConstants.REASON_RX_VOICE_DOWNLINK)
                }
                if (srv.rxSource != AudioCompatConstants.RX_VOICE_COMMUNICATION) {
                    addCandidate(srv.copy(rxSource = AudioCompatConstants.RX_VOICE_COMMUNICATION), reason = AudioCompatConstants.REASON_RX_VOICE_COMM)
                }
                if (!cli.legacyBtScoFallback) {
                    addCandidate(nextClient = cli.copy(legacyBtScoFallback = true), reason = AudioCompatConstants.REASON_CLIENT_LEGACY_BT_SCO)
                }
            }

            AudioCompatConstants.SYMPTOM_NO_TX -> {
                if (!srv.afterAnswerFreshTrack) {
                    addCandidate(srv.copy(afterAnswerFreshTrack = true), reason = AudioCompatConstants.REASON_ENABLE_AFTER_ANSWER)
                }
                if ((caps?.sdkInt ?: 0) >= 33 && srv.txUsage != AudioCompatConstants.TX_USAGE_CALL_ASSISTANT) {
                    addCandidate(srv.copy(txUsage = AudioCompatConstants.TX_USAGE_CALL_ASSISTANT), reason = AudioCompatConstants.REASON_TX_USAGE_CALL_ASSISTANT)
                }
                if (srv.txStereo) {
                    addCandidate(srv.copy(txStereo = false), reason = AudioCompatConstants.REASON_TX_MONO)
                } else {
                    addCandidate(srv.copy(txStereo = true), reason = AudioCompatConstants.REASON_TX_STEREO)
                }
                if (srv.txSampleRate != 16_000) {
                    addCandidate(srv.copy(txSampleRate = 16_000), reason = AudioCompatConstants.REASON_TX_RATE_16K)
                } else {
                    addCandidate(srv.copy(txSampleRate = 48_000), reason = AudioCompatConstants.REASON_TX_RATE_48K)
                }
                if (srv.txUsage != AudioCompatConstants.TX_USAGE_SIGNALLING) {
                    addCandidate(srv.copy(txUsage = AudioCompatConstants.TX_USAGE_SIGNALLING), reason = AudioCompatConstants.REASON_TX_USAGE_SIGNALLING)
                }
                if (srv.txUsage != AudioCompatConstants.TX_USAGE_VOICE_COMM) {
                    addCandidate(srv.copy(txUsage = AudioCompatConstants.TX_USAGE_VOICE_COMM), reason = AudioCompatConstants.REASON_TX_USAGE_VOICE_COMM)
                }
                if (srv.txUsage != AudioCompatConstants.TX_USAGE_MEDIA) {
                    addCandidate(srv.copy(txUsage = AudioCompatConstants.TX_USAGE_MEDIA), reason = AudioCompatConstants.REASON_TX_USAGE_MEDIA)
                }
                if (srv.txSampleRate != 8_000 && (caps == null || caps.telephonyTxRates.isEmpty() || 8_000 in caps.telephonyTxRates)) {
                    addCandidate(srv.copy(txSampleRate = 8_000), reason = AudioCompatConstants.REASON_TX_RATE_8K)
                }
                if (cli.micSource != AudioCompatConstants.CLIENT_MIC_RAW) {
                    addCandidate(nextClient = cli.copy(micSource = AudioCompatConstants.CLIENT_MIC_RAW), reason = AudioCompatConstants.REASON_CLIENT_MIC_RAW)
                }
                if (cli.hwAec) {
                    addCandidate(nextClient = cli.copy(hwAec = false), reason = AudioCompatConstants.REASON_CLIENT_SW_AEC)
                }
                if (srv.routeToTelephony && caps?.hasTelephonyTxDevice == false) {
                    addCandidate(srv.copy(routeToTelephony = false), reason = AudioCompatConstants.REASON_DISABLE_TELEPHONY_ROUTE)
                }
                if (srv.afterAnswerFreshTrack) {
                    addCandidate(srv.copy(afterAnswerFreshTrack = false), reason = AudioCompatConstants.REASON_DISABLE_AFTER_ANSWER)
                }
            }

            AudioCompatConstants.SYMPTOM_ECHO -> {
                val isMtk = caps?.socFamily == AudioCompatConstants.SOC_MTK
                if (isMtk && srv.silenceMode != AudioCompatConstants.SILENCE_MTK_HAL) {
                    addCandidate(srv.copy(silenceMode = AudioCompatConstants.SILENCE_MTK_HAL), reason = AudioCompatConstants.REASON_SILENCE_MTK_HAL)
                }
                if (!isMtk && srv.silenceMode != AudioCompatConstants.SILENCE_AOSP_ONLY) {
                    addCandidate(srv.copy(silenceMode = AudioCompatConstants.SILENCE_AOSP_ONLY), reason = AudioCompatConstants.REASON_SILENCE_AOSP_ONLY)
                }
                if (cli.hwAec) {
                    addCandidate(nextClient = cli.copy(hwAec = false), reason = AudioCompatConstants.REASON_CLIENT_SW_AEC)
                } else {
                    addCandidate(nextClient = cli.copy(hwAec = true), reason = AudioCompatConstants.REASON_CLIENT_HW_AEC)
                }
                if (srv.rxSource == AudioCompatConstants.RX_VOICE_CALL) {
                    addCandidate(srv.copy(rxSource = AudioCompatConstants.RX_VOICE_DOWNLINK), reason = AudioCompatConstants.REASON_RX_VOICE_DOWNLINK)
                }
                if (srv.silenceMode != AudioCompatConstants.SILENCE_AOSP_ONLY) {
                    addCandidate(srv.copy(silenceMode = AudioCompatConstants.SILENCE_AOSP_ONLY), reason = AudioCompatConstants.REASON_SILENCE_AOSP_ONLY)
                }
            }

            AudioCompatConstants.SYMPTOM_DISTORTED -> {
                if (cli.hwNs) {
                    addCandidate(nextClient = cli.copy(hwNs = false), reason = AudioCompatConstants.REASON_CLIENT_SW_NS)
                }
                if (cli.hwAec) {
                    addCandidate(nextClient = cli.copy(hwAec = false), reason = AudioCompatConstants.REASON_CLIENT_SW_AEC)
                }
                if (srv.rxAgc) {
                    addCandidate(srv.copy(rxAgc = false), reason = AudioCompatConstants.REASON_SERVER_DISABLE_AGC)
                }
                if (cli.micSource != AudioCompatConstants.CLIENT_MIC_RAW) {
                    addCandidate(nextClient = cli.copy(micSource = AudioCompatConstants.CLIENT_MIC_RAW), reason = AudioCompatConstants.REASON_CLIENT_MIC_RAW)
                } else {
                    addCandidate(nextClient = cli.copy(micSource = AudioCompatConstants.CLIENT_MIC_VOICE_COMM), reason = AudioCompatConstants.REASON_CLIENT_MIC_VOICE_COMM)
                }
                if (srv.txStereo) {
                    addCandidate(srv.copy(txStereo = false), reason = AudioCompatConstants.REASON_TX_MONO)
                } else {
                    addCandidate(srv.copy(txStereo = true), reason = AudioCompatConstants.REASON_TX_STEREO)
                }
                if (srv.rxSampleRate != 48_000) {
                    addCandidate(srv.copy(rxSampleRate = 48_000), reason = AudioCompatConstants.REASON_RX_RATE_48K)
                } else {
                    addCandidate(srv.copy(rxSampleRate = 16_000), reason = AudioCompatConstants.REASON_RX_RATE_16K)
                }
                if (srv.txSampleRate != 16_000) {
                    addCandidate(srv.copy(txSampleRate = 16_000), reason = AudioCompatConstants.REASON_TX_RATE_16K)
                } else {
                    addCandidate(srv.copy(txSampleRate = 48_000), reason = AudioCompatConstants.REASON_TX_RATE_48K)
                }
            }
        }
        return out
    }

    /** Produces a strictly PII-free JSON report for sharing/debugging cross-device audio issues. */
    fun buildAnonymizedReportJson(
        caps: DeviceAudioCapabilities?,
        serverProfile: ServerAudioProfile,
        clientProfile: ClientAudioProfile,
        lastReport: CallAudioReport?,
        clientModel: String,
        clientManufacturer: String,
        clientRom: String,
        clientSoc: String,
        clientSdk: Int,
        clientVersion: String,
        serverVersion: String
    ): String {
        val root = JSONObject().apply {
            put("schema", "tone_audio_compat_v1")
            put("client_version", clientVersion)
            put("server_version", serverVersion)
            put("client_device", JSONObject().apply {
                put("model", clientModel)
                put("manufacturer", clientManufacturer)
                put("rom", clientRom)
                put("soc", clientSoc)
                put("sdk", clientSdk)
            })
            put("server_capabilities", caps?.toJson() ?: JSONObject())
            put("server_audio_profile", serverProfile.normalized().toJson())
            put("client_audio_profile", clientProfile.toJson())
            if (lastReport != null) {
                put("last_call_report", lastReport.toJson())
            }
        }
        return root.toString(2)
    }
}
