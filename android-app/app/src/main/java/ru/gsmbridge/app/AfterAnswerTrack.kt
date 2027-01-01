package ru.gsmbridge.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.util.IdentityHashMap

/** Single-use ticket for one WebRTC audio output. Cancelled on close or failed start. */
internal class PendingStarts<T : Any> {
    private val pending = IdentityHashMap<Any, T>()

    @Synchronized
    fun arm(output: Any, value: T) {
        pending[output] = value
    }

    @Synchronized
    fun take(output: Any): T? = pending.remove(output)
}

/**
 * Replaces the pre-call stopped AudioTrack created during SDP negotiation with a fresh
 * AudioTrack right before WebRtcAudioTrack.startPlayout() calls AudioTrack.play().
 *
 * On Android 10+, AudioService/PlaybackActivityMonitor can permanently call-mute
 * USAGE_MEDIA players that already existed before the phone call entered MODE_IN_CALL.
 * Creating a fresh AudioTrack after the GSM call is ACTIVE avoids inheriting that mute
 * across both outgoing and incoming calls on all OEMs.
 */
internal object AfterAnswerTrack {
    private data class ArmTicket(
        val onLog: (String) -> Unit,
        val onReplaced: () -> Unit
    )

    private val starts = PendingStarts<ArmTicket>()

    fun arm(output: Any, onLog: (String) -> Unit = {}, onReplaced: () -> Unit = {}) {
        starts.arm(output, ArmTicket(onLog, onReplaced))
    }

    fun cancel(output: Any) {
        starts.take(output)
    }

    /**
     * Invoked via bytecode instrumentation at the start of WebRtcAudioTrack.startPlayout(),
     * on WebRTC's audio worker thread before AudioTrack.play() and before the writer thread starts.
     */
    @JvmStatic
    fun beforePlay(output: Any, original: AudioTrack?): AudioTrack? {
        val ticket = starts.take(output) ?: return original
        val onLog = ticket.onLog
        if (original == null) {
            onLog("WebRTC TX freshTrack skipped: missing AudioTrack")
            return null
        }
        var candidate: AudioTrack? = null
        val replacement = try {
            check(original.state == AudioTrack.STATE_INITIALIZED)
            check(original.playState == AudioTrack.PLAYSTATE_STOPPED && original.preferredDevice == null)
            val usage = original.audioAttributes.usage
            val allowedUsage = usage == AudioAttributes.USAGE_MEDIA ||
                usage == AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING ||
                usage == AudioAttributes.USAGE_VOICE_COMMUNICATION ||
                (android.os.Build.VERSION.SDK_INT >= 33 && usage == WebRtcBridge.SYSTEM_USAGE_CALL_ASSISTANT)
            check(
                allowedUsage &&
                    original.audioAttributes.contentType == AudioAttributes.CONTENT_TYPE_SPEECH &&
                    original.audioFormat == AudioFormat.ENCODING_PCM_16BIT
            )
            val bytes = original.bufferCapacityInFrames * original.channelCount * 2
            val fresh = AudioTrack(
                original.audioAttributes,
                original.format,
                bytes,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE
            )
            candidate = fresh
            check(
                fresh.state == AudioTrack.STATE_INITIALIZED &&
                    fresh.format == original.format &&
                    fresh.audioAttributes.usage == original.audioAttributes.usage &&
                    fresh.audioAttributes.contentType == original.audioAttributes.contentType
            )
            ticket.onReplaced()
            onLog(
                "WebRTC TX fresh AudioTrack: oldSession=${original.audioSessionId} " +
                    "session=${fresh.audioSessionId} hz=${fresh.sampleRate} ch=${fresh.channelCount}"
            )
            fresh
        } catch (e: Exception) {
            runCatching { candidate?.release() }
            onLog("WebRTC TX freshTrack fallback: ${e.javaClass.simpleName}: ${e.message}")
            return original
        }
        runCatching { original.release() }
            .onFailure { onLog("WebRTC TX old AudioTrack release err: ${it.message}") }
        return replacement
    }
}
