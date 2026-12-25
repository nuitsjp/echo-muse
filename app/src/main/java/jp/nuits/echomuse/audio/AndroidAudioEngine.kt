package jp.nuits.echomuse.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import jp.nuits.muse.protocol.RealtimeVoiceCall
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
            totalDurationMs = 270,
            tones = listOf(
                ToneSpec(freqHz = 523.25, durationMs = 115, startOffsetMs = 0, amplitude = 0.56, decayRate = 8.0),
                ToneSpec(freqHz = 783.99, durationMs = 185, startOffsetMs = 85, amplitude = 0.62, decayRate = 7.0),
            ),
        )
    }

    private val readyChimePcm: ByteArray by lazy {
        synthesize(
            totalDurationMs = 135,
            tones = listOf(
                ToneSpec(freqHz = 1046.50, durationMs = 130, startOffsetMs = 0, amplitude = 0.44, decayRate = 12.0),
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

    fun playWakeChime() = playPcmAsync(wakeChimePcm)
    fun playReadyChime() = playPcmAsync(readyChimePcm)
    fun playEndChime() = playPcmAsync(endChimePcm)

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

    private fun playPcmAsync(pcm: ByteArray) {
        executor.execute {
            var track: AudioTrack? = null
            try {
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
                track.play()
                val durationMs = (pcm.size / 2L) * 1000L / SAMPLE_RATE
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

class AndroidMic24kCapture {
    private val minBuf = AudioRecord.getMinBufferSize(
        RealtimeVoiceCall.SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
    ).coerceAtLeast(RealtimeVoiceCall.FRAME_BYTES * 8)

    @SuppressLint("MissingPermission")
    fun openRecord(): AudioRecord {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        for (src in sources) {
            try {
                val rec = AudioRecord(
                    src,
                    RealtimeVoiceCall.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2,
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                rec.release()
            } catch (_: Exception) {
            }
        }
        throw IllegalStateException("Failed to initialize microphone (check RECORD_AUDIO permission)")
    }

    companion object {
        fun shortsToLittleEndianBytes(shorts: ShortArray, count: Int = shorts.size): ByteArray {
            val bytes = ByteArray(count * 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts, 0, count)
            return bytes
        }

        fun shortRms(shorts: ShortArray, count: Int): Int {
            if (count <= 0) return 0
            var sumSq = 0.0
            for (i in 0 until count) {
                val v = shorts[i].toDouble()
                sumSq += v * v
            }
            return kotlin.math.sqrt(sumSq / count).toInt()
        }

        fun isPureDigitalSilence(shorts: ShortArray, count: Int): Boolean {
            if (count <= 0) return true
            for (i in 0 until count) {
                if (shorts[i].toInt() != 0) return false
            }
            return true
        }
    }
}
