package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.RealtimeVoiceCall

/** Thresholds use hundredths so that repeated +/- taps never drift. */
data class WakeTest(
    val threshold: Int,
    val running: Boolean = true,
    val detected: Boolean = false,
    val peakScore: Float = 0f,
    val peakMean: Float = 0f,
    val means: List<Float> = emptyList(),
    val failed: Boolean = false,
    val startedAtElapsedMs: Long = 0L,
) {
    companion object {
        const val LOW = 26
        const val DEFAULT = 22
        const val HIGH = 13
        const val MIN_THRESHOLD = 10
        const val MAX_THRESHOLD = 50
    }
}

internal enum class SettleStep {
    /** Not fed: the frame may contain the tap that started the test. */
    SETTLING,
    /** Room sound that readies the detector; its scores are dropped. */
    PREPARING,
    /** Last preparing frame: reset the score window so the three seconds start with the next frame. */
    PREPARED,
    READY,
}

/** Audio-thread only. Keep one maximum per 40 ms frame, never the microphone PCM. */
internal class WakeMeasurement(val request: WakeTest) {
    companion object {
        /** Post-tap settle window to ignore the finger-tap thud on screen. */
        const val TAP_SETTLE_MS = 200L
        /**
         * 600 ms of room sound between the cold reset and "say Hey Muse". A cold detector misses
         * calls that standby hears; without this the test would understate the threshold.
         */
        const val PREPARE_FRAMES = 15
        const val FRAME_MS = RealtimeVoiceCall.FRAME_MS
    }

    private val means = mutableListOf<Float>()
    private var detected = false
    private var preparedFrames = 0

    /**
     * [captureEndElapsedMs] is when the frame was recorded, not when it was read, so a late
     * reader cannot mistake the tap for new audio. Null (unknown) keeps settling.
     */
    fun step(captureEndElapsedMs: Long?, frameDurationMs: Long = FRAME_MS): SettleStep {
        if (preparedFrames == 0 && (captureEndElapsedMs == null ||
                captureEndElapsedMs - frameDurationMs < request.startedAtElapsedMs + TAP_SETTLE_MS)
        ) return SettleStep.SETTLING
        if (preparedFrames == PREPARE_FRAMES) return SettleStep.READY
        return if (++preparedFrames == PREPARE_FRAMES) SettleStep.PREPARED else SettleStep.PREPARING
    }

    fun append(mean: Float, woke: Boolean): Boolean {
        means.add(mean)
        detected = detected || woke
        return means.size * RealtimeVoiceCall.FRAME_SAMPLES >= 3 * RealtimeVoiceCall.SAMPLE_RATE
    }

    fun result(peakScore: Float) = request.copy(
        running = false, detected = detected, peakScore = peakScore,
        peakMean = means.max(), means = means.toList(),
    )
}

internal fun EchoMuseUiState.markWakeTestReady(request: WakeTest): EchoMuseUiState =
    if (wakeTuning && wakeTest === request) copy(wakeTestSettling = false) else this

internal fun EchoMuseUiState.finishWakeTest(request: WakeTest, result: WakeTest): EchoMuseUiState =
    if (wakeTuning && wakeTest === request) {
        copy(wakeTest = result, wakeTestSettling = false)
    } else this
