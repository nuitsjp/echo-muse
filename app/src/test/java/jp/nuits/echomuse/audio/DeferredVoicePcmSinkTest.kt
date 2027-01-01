package jp.nuits.echomuse.audio

import jp.nuits.muse.protocol.VoicePcmSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DeferredVoicePcmSinkTest {
    private class FakeSink(
        override val queueCapacityBytes: Int = 12_000,
    ) : VoicePcmSink, Closeable {
        val written = AtomicInteger(0)
        val closed = AtomicBoolean(false)
        override val queuedBytes: Int get() = written.get()
        override val outputLatencyMs: Long get() = 25L
        override fun writePcm(pcm: ByteArray): Int = written.addAndGet(pcm.size)
        override fun flushPcm(): Int = written.getAndSet(0)
        override fun close() {
            closed.set(true)
        }
    }

    @Test
    fun overlapsConstructionAndDelegatesOnceReady() {
        val exec = Executors.newSingleThreadExecutor()
        val gate = CountDownLatch(1)
        val fake = FakeSink()
        try {
            val sink = DeferredVoicePcmSink(
                createTrack = {
                    gate.await(2, TimeUnit.SECONDS)
                    fake
                },
                fallbackCapacityBytes = 15_360,
                executor = exec,
            )
            // Before construction finishes, non-blocking queries return safe defaults immediately.
            assertEquals(15_360, sink.queueCapacityBytes)
            assertEquals(0, sink.queuedBytes)
            assertEquals(0L, sink.outputLatencyMs)
            assertEquals(0, sink.flushPcm())

            gate.countDown()
            assertEquals(4, sink.writePcm(ByteArray(4)))
            assertEquals(12_000, sink.queueCapacityBytes)
            assertEquals(25L, sink.outputLatencyMs)
            assertEquals(4, sink.flushPcm())
            sink.close()
            assertTrue(fake.closed.get())
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun closingBeforeConstructionFinishesClosesTrackImmediatelyUponCompletion() {
        val exec = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val fake = object : VoicePcmSink, Closeable {
            override val queueCapacityBytes = 15_360
            override val queuedBytes = 0
            override fun writePcm(pcm: ByteArray) = 0
            override fun flushPcm() = 0
            override fun close() {
                closedLatch.countDown()
            }
        }
        try {
            val sink = DeferredVoicePcmSink(
                createTrack = {
                    started.countDown()
                    allowFinish.await(2, TimeUnit.SECONDS)
                    fake
                },
                executor = exec,
            )
            assertTrue(started.await(2, TimeUnit.SECONDS))
            sink.close()
            allowFinish.countDown()
            assertTrue("Expected late-created sink to close automatically", closedLatch.await(2, TimeUnit.SECONDS))
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun propagatesConstructionFailureAsIoException() {
        val exec = Executors.newSingleThreadExecutor()
        try {
            val sink = DeferredVoicePcmSink(
                createTrack = { throw IllegalStateException("AudioTrack init failed") },
                executor = exec,
            )
            try {
                sink.writePcm(ByteArray(4))
                fail("Expected IOException")
            } catch (_: IOException) {
                // expected
            } finally {
                sink.close()
            }
        } finally {
            exec.shutdownNow()
        }
    }
}
