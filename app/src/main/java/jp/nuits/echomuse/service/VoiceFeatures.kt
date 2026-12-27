package jp.nuits.echomuse.service

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Audio-thread only. Holds the last moments of microphone PCM in memory and never writes it out. */
internal class RecentAudio(capacity: Int = 24_000 * 16 / 10) {
    private val ring = ShortArray(capacity)
    private var next = 0
    private var size = 0

    fun push(pcm: ShortArray, count: Int) {
        for (i in 0 until count) {
            ring[next] = pcm[i]
            next = (next + 1) % ring.size
        }
        size = minOf(ring.size, size + count)
    }

    fun clear() { size = 0 }

    fun snapshot() = ShortArray(size) { ring[(next - size + it + ring.size) % ring.size] }
}

/** Turns 24 kHz PCM into the Kaldi-style 80-bin log-mel features that the speaker model expects. */
internal object VoiceFeatures {
    const val BINS = 80
    private const val WINDOW = 400
    private const val SHIFT = 160
    private const val FFT = 512
    private const val TAPS = 16

    // Output sample n sits at input position 1.5n, so only two filter phases are needed.
    private val resampler = Array(2) { phase ->
        val cutoff = 2.0 * 7600 / 24_000
        val taps = DoubleArray(2 * TAPS) { i ->
            val t = phase * 0.5 - (i - TAPS + 1)
            val sinc = if (t == 0.0) 1.0 else sin(PI * cutoff * t) / (PI * cutoff * t)
            sinc * (0.5 + 0.5 * cos(PI * t / TAPS))
        }
        val gain = taps.sum()
        DoubleArray(taps.size) { taps[it] / gain }
    }

    private val window = DoubleArray(WINDOW) { (0.5 - 0.5 * cos(2 * PI * it / (WINDOW - 1))).pow(0.85) }

    private val filters = run {
        fun mel(hz: Double) = 1127.0 * ln(1.0 + hz / 700.0)
        val low = mel(20.0)
        val step = (mel(8000.0) - low) / (BINS + 1)
        Array(BINS) { bin ->
            val left = low + bin * step
            DoubleArray(FFT / 2) { i ->
                val m = mel(i * 16_000.0 / FFT)
                minOf((m - left) / step, (left + 2 * step - m) / step).coerceAtLeast(0.0)
            }
        }
    }

    fun to16k(pcm24k: ShortArray): FloatArray = FloatArray(pcm24k.size * 2 / 3) { n ->
        val base = n * 3 / 2
        val taps = resampler[n and 1]
        var sum = 0.0
        for (i in taps.indices) {
            val at = base + i - TAPS + 1
            if (at in pcm24k.indices) sum += taps[i] * pcm24k[at]
        }
        (sum / 32768).toFloat()
    }

    /** Drops quiet edges but keeps 0.1 s around the phrase. Short results fall back to the whole clip. */
    fun trim(pcm: FloatArray): FloatArray {
        val block = 400
        val levels = List(pcm.size / block) { b ->
            sqrt((b * block until (b + 1) * block).sumOf { (pcm[it] * pcm[it]).toDouble() } / block)
        }
        val gate = (levels.maxOrNull() ?: return pcm) * 0.1
        val from = (levels.indexOfFirst { it > gate } * block - 1600).coerceAtLeast(0)
        val to = ((levels.indexOfLast { it > gate } + 1) * block + 1600).coerceAtMost(pcm.size)
        return if (to - from < 6400) pcm else pcm.copyOfRange(from, to)
    }

    /** Row-major frames x [BINS]. */
    fun logMel(pcm: FloatArray): FloatArray {
        val frames = if (pcm.size < WINDOW) 0 else 1 + (pcm.size - WINDOW) / SHIFT
        val out = FloatArray(frames * BINS)
        val re = DoubleArray(FFT)
        val im = DoubleArray(FFT)
        for (f in 0 until frames) {
            re.fill(0.0)
            im.fill(0.0)
            var mean = 0.0
            for (i in 0 until WINDOW) mean += pcm[f * SHIFT + i]
            mean /= WINDOW
            for (i in 0 until WINDOW) re[i] = pcm[f * SHIFT + i] - mean
            for (i in WINDOW - 1 downTo 1) re[i] -= 0.97 * re[i - 1]
            re[0] -= 0.97 * re[0]
            for (i in 0 until WINDOW) re[i] *= window[i]
            fft(re, im)
            for (b in 0 until BINS) {
                var energy = 0.0
                for (i in 0 until FFT / 2) energy += filters[b][i] * (re[i] * re[i] + im[i] * im[i])
                out[f * BINS + b] = ln(energy.coerceAtLeast(1.1920929e-7)).toFloat()
            }
        }
        return out
    }

    fun subtractMean(features: FloatArray) {
        val frames = features.size / BINS
        for (b in 0 until BINS) {
            var mean = 0.0
            for (f in 0 until frames) mean += features[f * BINS + b]
            mean /= frames
            for (f in 0 until frames) features[f * BINS + b] -= mean.toFloat()
        }
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) re[i] = re[j].also { re[j] = re[i] }
        }
        var len = 2
        while (len <= n) {
            for (k in 0 until len / 2) {
                val wr = cos(-2 * PI * k / len)
                val wi = sin(-2 * PI * k / len)
                for (a in k until n step len) {
                    val b = a + len / 2
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                }
            }
            len *= 2
        }
    }
}
