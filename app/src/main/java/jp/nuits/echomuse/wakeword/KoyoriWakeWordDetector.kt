package jp.nuits.echomuse.wakeword

import jp.nuits.echomuse.service.WakeTest
import jp.nuits.muse.wakeword.WakeDetector
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

object KoyoriWakeWordNative {
    init {
        System.loadLibrary("koyori_wakeword")
    }

    @JvmStatic
    external fun nativeCreate(threshold: Float): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long)

    @JvmStatic
    external fun nativeReset(handle: Long, threshold: Float): Boolean

    @JvmStatic
    external fun nativeResetWindow(handle: Long, threshold: Float): Boolean

    @JvmStatic
    external fun nativeSetSuppressed(handle: Long, suppressed: Boolean): Boolean

    @JvmStatic
    external fun nativeIsSuppressed(handle: Long): Boolean

    @JvmStatic
    external fun nativeSetThreshold(handle: Long, threshold: Float): Boolean

    @JvmStatic
    external fun nativeGetThreshold(handle: Long): Float

    @JvmStatic
    external fun nativeFeed16k(handle: Long, pcm16k: ShortArray, frames: Int): Int

    @JvmStatic
    external fun nativeFeed24k(handle: Long, pcm24k: ShortArray, frames: Int): Int

    @JvmStatic
    external fun nativeFeed48k(handle: Long, pcm48k: ShortArray, frames: Int): Int

    @JvmStatic
    external fun nativeFlush(handle: Long): Int

    @JvmStatic
    external fun nativeTakePeakScore(handle: Long): Float

    @JvmStatic
    external fun nativeTakePeakWindowMean(handle: Long): Float

    @JvmStatic
    external fun nativeTakeLastKana(handle: Long): String
}

class KoyoriWakeWordDetector(
    initialThreshold: Float = WakeTest.DEFAULT / 100f,
) : WakeDetector, Closeable {
    private val lock = Any()
    private val pcmScratch = ShortArray(2400)
    private var handle: Long = KoyoriWakeWordNative.nativeCreate(initialThreshold)

    init {
        if (handle == 0L) {
            throw IllegalStateException("Koyori-CMD wake-word runner unavailable")
        }
    }

    val threshold: Float
        get() = synchronized(lock) {
            check(handle != 0L) { "KoyoriWakeWordDetector is closed" }
            KoyoriWakeWordNative.nativeGetThreshold(handle)
        }

    override val isSuppressed: Boolean
        get() = synchronized(lock) {
            check(handle != 0L) { "KoyoriWakeWordDetector is closed" }
            KoyoriWakeWordNative.nativeIsSuppressed(handle)
        }

    override fun setSuppressed(suppressed: Boolean) {
        synchronized(lock) {
            check(handle != 0L) { "KoyoriWakeWordDetector is closed" }
            if (!KoyoriWakeWordNative.nativeSetSuppressed(handle, suppressed)) {
                throw IllegalStateException("Koyori-CMD suppression update failed")
            }
        }
    }

    override fun feed16k(pcm16k: ShortArray, frames: Int): Boolean =
        feedShorts(pcm16k, frames, KoyoriWakeWordNative::nativeFeed16k)

    override fun feed24k(pcm24k: ShortArray, frames: Int): Boolean =
        feedShorts(pcm24k, frames, KoyoriWakeWordNative::nativeFeed24k)

    override fun feed48k(pcm48k: ShortArray, frames: Int): Boolean =
        feedShorts(pcm48k, frames, KoyoriWakeWordNative::nativeFeed48k)

    override fun feedPcm(pcmLe: ByteArray, sampleRateHz: Int): Boolean {
        require(pcmLe.size % 2 == 0) { "Expected whole PCM16LE samples" }
        val nativeFeed: (Long, ShortArray, Int) -> Int = when (sampleRateHz) {
            16000 -> KoyoriWakeWordNative::nativeFeed16k
            24000 -> KoyoriWakeWordNative::nativeFeed24k
            48000 -> KoyoriWakeWordNative::nativeFeed48k
            else -> throw IllegalArgumentException(
                "Unsupported wake-word sample rate: $sampleRateHz Hz (expected 16000, 24000, or 48000)"
            )
        }
        synchronized(lock) {
            check(handle != 0L) { "KoyoriWakeWordDetector is closed" }
            val totalSamples = pcmLe.size / 2
            if (totalSamples == 0) {
                val rc = nativeFeed(handle, pcmScratch, 0)
                if (rc < 0) throw IllegalStateException("Koyori-CMD native inference failed; reset required")
                return rc == 1
            }
            var fired = false
            var sampleOffset = 0
            while (sampleOffset < totalSamples) {
                val chunk = minOf(pcmScratch.size, totalSamples - sampleOffset)
                var byteIdx = sampleOffset * 2
                for (i in 0 until chunk) {
                    val lo = pcmLe[byteIdx].toInt() and 0xff
                    val hi = pcmLe[byteIdx + 1].toInt() shl 8
                    pcmScratch[i] = (lo or hi).toShort()
                    byteIdx += 2
                }
                val rc = nativeFeed(handle, pcmScratch, chunk)
                if (rc < 0) {
                    throw IllegalStateException("Koyori-CMD native inference failed; reset required")
                }
                if (rc == 1) fired = true
                sampleOffset += chunk
            }
            return fired
        }
    }

    private inline fun feedShorts(
        pcm: ShortArray,
        frames: Int,
        nativeFeed: (Long, ShortArray, Int) -> Int,
    ): Boolean {
        synchronized(lock) {
            check(handle != 0L) { "KoyoriWakeWordDetector is closed" }
            require(frames in 0..pcm.size) { "Invalid PCM sample count" }
            val rc = nativeFeed(handle, pcm, frames)
            if (rc < 0) {
                throw IllegalStateException("Koyori-CMD native inference failed; reset required")
            }
            return rc == 1
        }
    }

    /** Flushes trailing speech at the end of a fixed test window by feeding silence and resetting. */
    fun flush(): Boolean = synchronized(lock) {
        check(handle != 0L) { "KoyoriWakeWordDetector is closed" }
        val rc = KoyoriWakeWordNative.nativeFlush(handle)
        if (rc < 0) {
            throw IllegalStateException("Koyori-CMD native flush failed; reset required")
        }
        rc == 1
    }

    fun takePeakScore(): Float = synchronized(lock) {
        if (handle == 0L) return 0f
        KoyoriWakeWordNative.nativeTakePeakScore(handle)
    }

    fun takePeakWindowMean(): Float = synchronized(lock) {
        check(handle != 0L) { "KoyoriWakeWordDetector is closed" }
        KoyoriWakeWordNative.nativeTakePeakWindowMean(handle)
    }

    fun takeLastKana(): String = synchronized(lock) {
        if (handle == 0L) return ""
        KoyoriWakeWordNative.nativeTakeLastKana(handle)
    }

    override fun reset() = resetRunner(0f)

    fun resetWithThreshold(threshold: Float) {
        require(threshold > 0f && threshold < 1f)
        resetRunner(threshold)
    }

    fun setThreshold(threshold: Float) {
        require(threshold > 0f && threshold < 1f)
        synchronized(lock) {
            check(handle != 0L) { "KoyoriWakeWordDetector is closed" }
            if (!KoyoriWakeWordNative.nativeSetThreshold(handle, threshold)) {
                throw IllegalStateException("Koyori-CMD native threshold update failed")
            }
        }
    }

    fun resetWindow(threshold: Float = 0f) {
        require(threshold == 0f || (threshold > 0f && threshold < 1f))
        synchronized(lock) {
            check(handle != 0L) { "KoyoriWakeWordDetector is closed" }
            if (!KoyoriWakeWordNative.nativeResetWindow(handle, threshold)) {
                throw IllegalStateException("Koyori-CMD native window reset failed")
            }
        }
    }

    private fun resetRunner(threshold: Float) {
        synchronized(lock) {
            check(handle != 0L) { "KoyoriWakeWordDetector is closed" }
            if (!KoyoriWakeWordNative.nativeReset(handle, threshold)) {
                throw IllegalStateException("Koyori-CMD native runner reset failed")
            }
        }
    }

    fun selfCheck() {
        fun testWave(rate: Int) = ShortArray(2 * rate) { i ->
            val t = i.toDouble() / rate
            if ((t * 2).toInt() % 2 == 0) 0 else
                (6000 * kotlin.math.sin(2 * Math.PI * (300 + 200 * t) * t)).toInt().toShort()
        }
        synchronized(lock) {
            check(handle != 0L) { "KoyoriWakeWordDetector is closed" }
            val savedCutoff = KoyoriWakeWordNative.nativeGetThreshold(handle)
            try {
                for (rate in intArrayOf(16000, 24000, 48000)) {
                    val audio = testWave(rate)
                    val bytes = ByteArray(audio.size * 2)
                    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(audio)
                    resetRunner(0.74f)
                    check(!feedPcm(bytes, sampleRateHz = rate)) { "Wake signal detected on self-test tones ($rate Hz)" }
                    check(!flush()) { "Wake signal detected on self-test flush ($rate Hz)" }
                    setSuppressed(true)
                    check(isSuppressed)
                    check(!feedPcm(bytes, sampleRateHz = rate))
                    setSuppressed(false)
                    check(!isSuppressed)
                    resetWindow(0.74f)
                }
            } finally {
                resetRunner(if (savedCutoff > 0f && savedCutoff < 1f) savedCutoff else 0f)
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (handle != 0L) {
                val h = handle
                handle = 0L
                KoyoriWakeWordNative.nativeDestroy(h)
            }
        }
    }
}
