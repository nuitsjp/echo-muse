package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.VoicePcmSource
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import kotlinx.coroutines.delay

internal class CallInput(
    private val buffer: PreRollFrameBuffer,
    private val muteInput: () -> Boolean = { false },
    private val deviceLatencyMs: () -> Long = { 0L },
    private val active: () -> Boolean,
) : VoicePcmSource {
    @Volatile
    private var lastAutoGainScale: Double = 1.0

    override val realtime = true
    // Both entry points rely on CallSilenceTimer. The independent wake guard can reject quiet speech.
    override val wakePreRollBytes: Int? get() = null
    override val inputLatencyMs: Long
        get() = (deviceLatencyMs().coerceAtLeast(0L) +
            buffer.backlogBytes().toLong() * 1000L / (RealtimeVoiceCall.SAMPLE_RATE * 2L))
            .coerceAtMost(RealtimeVoiceCall.MAX_DEVICE_LATENCY_MS)
    override val autoGainScale: Double
        get() = lastAutoGainScale
    override fun backlogBytes() = buffer.backlogBytes()

    override suspend fun nextFrame(): ByteArray? {
        while (active()) {
            buffer.pollTriggeredBufferedFrame()?.let { frame ->
                if (muteInput()) {
                    lastAutoGainScale = 1.0
                    return ByteArray(frame.pcm.size)
                }
                val scale = frame.autoGainScale
                lastAutoGainScale = if (scale.isFinite() && scale > 1.0) scale else 1.0
                return frame.pcm
            }
            delay(10L)
        }
        return null
    }
}
