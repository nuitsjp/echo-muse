package jp.nuits.echomuse.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.VoicePcmSink
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

object EarconPlayer {
    private const val SAMPLE_RATE = RealtimeVoiceCall.SAMPLE_RATE

    private data class ToneSpec(
        val freqHz: Double,
        val durationMs: Int,
        val startOffsetMs: Int,
        val amplitude: Double,
        val decayRate: Double = 7.5,
    )

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "echomuse-earcon").apply { isDaemon = true }
    }

    private val wakeChimePcm: ByteArray by lazy {
        synthesize(
            totalDurationMs = 135,
            tones = listOf(
                ToneSpec(freqHz = 523.25, durationMs = 130, startOffsetMs = 0, amplitude = 0.56, decayRate = 12.0),
            ),
        )
    }

    /** "Speak now", kept soft so repeated turn switches do not overpower Muse's voice. */
    private val turnChimePcm: ByteArray by lazy {
        synthesize(
            totalDurationMs = 190,
            tones = listOf(
                ToneSpec(freqHz = 659.25, durationMs = 80, startOffsetMs = 0, amplitude = 0.13, decayRate = 11.0),
                ToneSpec(freqHz = 880.00, durationMs = 110, startOffsetMs = 70, amplitude = 0.15, decayRate = 10.0),
            ),
        )
    }

    private val endChimePcm: ByteArray by lazy {
        synthesize(
            totalDurationMs = 250,
            tones = listOf(
                ToneSpec(freqHz = 783.99, durationMs = 100, startOffsetMs = 0, amplitude = 0.45, decayRate = 9.0),
                ToneSpec(freqHz = 523.25, durationMs = 165, startOffsetMs = 80, amplitude = 0.48, decayRate = 8.0),
            ),
        )
    }

    fun warmUp() {
        executor.execute {
            wakeChimePcm
            turnChimePcm
            endChimePcm
        }
    }

    fun playWakeChime(onStart: ((durationMs: Long) -> Unit)? = null) = playPcmAsync(wakeChimePcm, onStart)
    fun playTurnChime(onStart: ((durationMs: Long) -> Unit)? = null) = playPcmAsync(turnChimePcm, onStart)
    fun playEndChime(onStart: ((durationMs: Long) -> Unit)? = null) = playPcmAsync(endChimePcm, onStart)

    private fun synthesize(totalDurationMs: Int, tones: List<ToneSpec>): ByteArray {
        val totalSamples = (SAMPLE_RATE * totalDurationMs) / 1000
        val mix = DoubleArray(totalSamples)
        for (tone in tones) {
            val startIdx = (SAMPLE_RATE * tone.startOffsetMs) / 1000
            val lenSamples = (SAMPLE_RATE * tone.durationMs) / 1000
            val attackSamples = ((SAMPLE_RATE * 8) / 1000).coerceAtLeast(1)
            val releaseSamples = ((SAMPLE_RATE * 18) / 1000).coerceAtLeast(1)
            for (i in 0 until lenSamples) {
                val outIdx = startIdx + i
                if (outIdx >= totalSamples) break
                val t = i.toDouble() / SAMPLE_RATE
                val attack = if (i < attackSamples) {
                    0.5 * (1.0 - cos(PI * i / attackSamples))
                } else {
                    1.0
                }
                val rem = lenSamples - 1 - i
                val release = if (rem < releaseSamples) {
                    0.5 * (1.0 - cos(PI * rem / releaseSamples))
                } else {
                    1.0
                }
                val env = attack * release * exp(-tone.decayRate * t)
                val wave = 0.82 * sin(2.0 * PI * tone.freqHz * t) +
                    0.18 * sin(2.0 * PI * (tone.freqHz * 2.0) * t)
                mix[outIdx] += tone.amplitude * env * wave
            }
        }
        val bytes = ByteArray(totalSamples * 2)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalSamples) {
            val clamped = mix[i].coerceIn(-0.95, 0.95)
            bb.putShort((clamped * 32767.0).roundToInt().toShort())
        }
        return bytes
    }

    private fun playPcmAsync(pcm: ByteArray, onStart: ((durationMs: Long) -> Unit)? = null) {
        executor.execute {
            var track: AudioTrack? = null
            try {
                val durationMs = (pcm.size / 2L) * 1000L / SAMPLE_RATE
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(pcm.size)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(pcm, 0, pcm.size)
                onStart?.invoke(durationMs)
                track.play()
                Thread.sleep(durationMs + 90L)
            } catch (_: Exception) {
            } finally {
                try {
                    track?.stop()
                } catch (_: Exception) {
                }
                try {
                    track?.release()
                } catch (_: Exception) {
                }
            }
        }
    }
}

/**
 * Overlaps [jp.nuits.muse.audio.AndroidPcm24kTrack] native HAL construction with voice-call
 * transport/admission setup so `hatch.voice.call.start` is sent without waiting for AudioTrack init.
 */
internal class DeferredVoicePcmSink(
    private val createTrack: () -> VoicePcmSink,
    private val fallbackCapacityBytes: Int = RealtimeVoiceCall.FRAME_BYTES * 8,
    executor: ExecutorService = initExecutor,
) : VoicePcmSink, Closeable {
    private val lock = Any()
    @Volatile
    private var delegate: VoicePcmSink? = null
    @Volatile
    private var failure: Throwable? = null
    @Volatile
    private var closed = false
    private val ready = CountDownLatch(1)

    init {
        executor.execute {
            if (closed) {
                ready.countDown()
                return@execute
            }
            var created: VoicePcmSink? = null
            var err: Throwable? = null
            try {
                created = createTrack()
            } catch (t: Throwable) {
                err = t
            }
            var closeImmediately = false
            synchronized(lock) {
                if (closed) {
                    closeImmediately = true
                } else if (created != null) {
                    delegate = created
                } else {
                    failure = err
                }
            }
            ready.countDown()
            if (closeImmediately) {
                runCatching { (created as? Closeable)?.close() }
            }
        }
    }

    private fun awaitDelegate(): VoicePcmSink {
        delegate?.let { return it }
        if (closed) throw IOException("Audio output closed")
        try {
            ready.await()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Audio output interrupted", e)
        }
        delegate?.let { return it }
        failure?.let { throw if (it is IOException) it else IOException("Audio output unavailable", it) }
        throw IOException("Audio output closed")
    }

    override val queueCapacityBytes: Int
        get() = delegate?.queueCapacityBytes ?: fallbackCapacityBytes

    override val queuedBytes: Int
        get() = delegate?.queuedBytes ?: 0

    override val outputLatencyMs: Long
        get() = delegate?.outputLatencyMs ?: 0L

    override fun writePcm(pcm: ByteArray): Int = awaitDelegate().writePcm(pcm)

    override fun flushPcm(): Int = delegate?.flushPcm() ?: 0

    override fun close() {
        val toClose: VoicePcmSink?
        synchronized(lock) {
            if (closed) return
            closed = true
            toClose = delegate
            delegate = null
        }
        runCatching { (toClose as? Closeable)?.close() }
    }

    companion object {
        private val initExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "echomuse-track-init").apply { isDaemon = true }
        }
    }
}
