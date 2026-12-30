package jp.nuits.echomuse.service

import org.junit.Assert.*
import org.junit.Test

class WakeMeasurementTest {
    @Test fun threeSecondsIncludeTheTriggerFrameAndKeepRawAndMeanPeaksSeparate() {
        val test = WakeMeasurement(WakeTest(10))
        repeat(74) { assertFalse(test.append(if (it == 8) 0.11f else 0f, it == 8)) }
        assertTrue(test.append(0.01f, false))
        val result = test.result(0.266f)
        assertFalse(result.running)
        assertTrue(result.detected)
        assertEquals(0.11f, result.peakMean, 0f)
        assertEquals(0.266f, result.peakScore, 0f)
        assertEquals(75, result.means.size)
    }

    @Test fun belowThresholdMeasurementsSurviveAndStaleCompletionsAreIgnored() {
        val request = WakeTest(WakeTest.HIGH)
        val test = WakeMeasurement(request)
        repeat(75) { test.append(0.11f, false) }
        val miss = test.result(0.266f)
        val state = EchoMuseUiState(wakeTuning = true, wakeTest = request)
        val done = state.finishWakeTest(request, miss)
        assertFalse(miss.detected)
        assertEquals(0.11f, done.wakeTest!!.peakMean, 0f)
        assertSame(done, done.finishWakeTest(request, request.copy(failed = true)))
        val retry = state.copy(wakeTest = request.copy())
        assertSame(retry, retry.finishWakeTest(request, miss))
        val closed = state.copy(wakeTuning = false, wakeTest = null)
        assertSame(closed, closed.finishWakeTest(request, miss))
    }

    @Test fun leavingTuningOnlyCommitsAnExplicitSave() {
        val ready = EchoMuseUiState(isPaired = true, hasSdkToken = true)
        EchoMuseRuntime.attachStoreForTest(null, initialState = ready)
        try {
            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.startWakeTest(45)
            assertTrue(EchoMuseRuntime.state.value.wakeTest!!.running)
            EchoMuseRuntime.endWakeTuning()
            assertEquals(ready, EchoMuseRuntime.state.value)
            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.endWakeTuning(65)
            assertEquals(ready.copy(wakeThreshold = 65), EchoMuseRuntime.state.value)
            EchoMuseRuntime.setWakeWordEnabled(false)
            assertFalse(EchoMuseRuntime.beginWakeTuning())
        } finally {
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }

    @Test fun preparationFollowsTheTapAndPrecedesTheThreeSeconds() {
        val test = WakeMeasurement(WakeTest(WakeTest.DEFAULT, startedAtElapsedMs = 1_000L))
        assertEquals(SettleStep.SETTLING, test.step(1_239L)) // Starts 1 ms before the tap has settled.
        repeat(WakeMeasurement.PREPARE_FRAMES - 1) { assertEquals(SettleStep.PREPARING, test.step(1_240L)) }
        assertEquals(SettleStep.PREPARED, test.step(null))
        assertEquals(SettleStep.READY, test.step(null))
    }

    @Test fun thresholdRangeSupportsKoyoriScaleAndClampsOutOfRangeInputs() {
        assertEquals(95, WakeTest.MAX_THRESHOLD)
        val ready = EchoMuseUiState(isPaired = true, hasSdkToken = true)
        EchoMuseRuntime.attachStoreForTest(null, initialState = ready)
        try {
            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.startWakeTest(95)
            assertEquals(95, EchoMuseRuntime.state.value.wakeTest!!.threshold)
            EchoMuseRuntime.endWakeTuning(95)
            assertEquals(95, EchoMuseRuntime.state.value.wakeThreshold)

            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.startWakeTest(99)
            EchoMuseRuntime.endWakeTuning(99)
            assertEquals(WakeTest.MAX_THRESHOLD, EchoMuseRuntime.state.value.wakeThreshold)

            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.endWakeTuning(10)
            assertEquals(WakeTest.MIN_THRESHOLD, EchoMuseRuntime.state.value.wakeThreshold)
        } finally {
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }

    @Test fun finalFrameFlushCapturesTrailingSpeechAndRecognizedKana() {
        val test = WakeMeasurement(WakeTest(WakeTest.DEFAULT))
        var completed: WakeTest? = null
        val prepared = WakeMeasurement.PREPARE_FRAMES
        var flushes = 0
        for (frame in 0 until prepared + 75) {
            completed = stepWakeTestFrame(
                test = test,
                captureEndElapsedMs = 1_000L + frame * 40L,
                resetWindow = {},
                feedAndMeasure = { false to 0f },
                takePeakScore = { 0.88f },
                flushFinalFrame = {
                    flushes++
                    true to 0.88f
                },
                takeRecognizedKana = { if (flushes > 0) "ねえみゅうず" else "" },
            )
        }
        assertEquals(1, flushes)
        assertNotNull(completed)
        assertTrue(completed!!.detected)
        assertEquals(0.88f, completed.peakMean, 0f)
        assertEquals("ねえみゅうず", completed.recognizedKana)
    }

    @Test fun preparingScoresAreDroppedAndTheThreeSecondsStartAfterTheWindowReset() {
        val test = WakeMeasurement(WakeTest(WakeTest.DEFAULT))
        val calls = mutableListOf<String>()
        val prepared = WakeMeasurement.PREPARE_FRAMES
        var completed: WakeTest? = null
        for (frame in 0 until prepared + 75) {
            assertNull(completed)
            completed = stepWakeTestFrame(
                test = test,
                captureEndElapsedMs = 1_000L + frame * 40L,
                resetWindow = { calls += "window@$frame:$it" },
                onPrepared = { calls += "speak@$frame" },
                // A call heard while preparing must not count; the one at frame 40 must.
                feedAndMeasure = { (frame == 5 || frame == 40) to if (frame == 5) 0.9f else if (frame == 40) 0.75f else 0.04f },
                takePeakScore = { 0.82f },
            )
        }
        assertEquals(listOf("window@${prepared - 1}:0.74", "speak@${prepared - 1}"), calls)
        assertTrue(completed!!.detected)
        assertEquals(75, completed.means.size)
        assertEquals(0.75f, completed.peakMean, 0f)
        assertEquals(0.82f, completed.peakScore, 0f)
    }

    @Test fun wakeTestTransitionsFromSettlingToReady() {
        val ready = EchoMuseUiState(isPaired = true, hasSdkToken = true)
        EchoMuseRuntime.attachStoreForTest(null, initialState = ready)
        try {
            assertTrue(EchoMuseRuntime.beginWakeTuning())
            assertFalse(EchoMuseRuntime.state.value.wakeTestSettling)
            EchoMuseRuntime.startWakeTest(WakeTest.DEFAULT)
            val started = EchoMuseRuntime.state.value
            val req = requireNotNull(started.wakeTest)
            assertTrue(req.running)
            assertTrue(started.wakeTestSettling)

            val readyToSpeak = started.markWakeTestReady(req)
            assertSame(req, readyToSpeak.wakeTest)
            assertFalse(readyToSpeak.wakeTestSettling)
            assertSame(started, started.markWakeTestReady(req.copy()))
        } finally {
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }

    @Test fun shortSoundEffectAndInterruptionHoldEchoSuppressionThrough220msTail() {
        val originalFactory = EchoMuseRuntime.soundPlayerFactory
        EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        try {
            val guard = jp.nuits.muse.audio.PlaybackEchoGuard(220L)
            var currentState = jp.nuits.muse.audio.SoundPlayer.State.IDLE
            val player = object : jp.nuits.muse.audio.SoundPlayer {
                override val state get() = currentState
                override val interruptions = 0L
                override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit): Int {
                    beforeStart()
                    guard.isActive(busy = true, nowElapsedMs = 5L)
                    guard.isActive(busy = true, nowElapsedMs = 35L)
                    return 30
                }
                override fun isPlayingOrInEchoTail(nowElapsedMs: Long): Boolean =
                    guard.isActive(busy = currentState == jp.nuits.muse.audio.SoundPlayer.State.BUSY, nowElapsedMs = nowElapsedMs)
            }
            EchoMuseRuntime.soundPlayerFactory = { player }

            // Short 30 ms sound [5 ms, 35 ms] completes between 0 ms and 40 ms mic reads.
            kotlinx.coroutines.runBlocking {
                EchoMuseRuntime.runtimeSoundPlayer.play(ByteArray(4), 30_000) {}
            }
            assertEquals(jp.nuits.muse.audio.SoundPlayer.State.IDLE, player.state)
            assertTrue(EchoMuseRuntime.runtimeSoundPlayer.isPlayingOrInEchoTail(40L))
            assertTrue(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 40L))
            assertTrue(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 240L))
            assertFalse(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 255L))

            // Closing an actively playing sound preserves the 220 ms room echo tail.
            currentState = jp.nuits.muse.audio.SoundPlayer.State.BUSY
            assertTrue(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 1_000L))
            EchoMuseRuntime.closeSoundPlayer(nowElapsedMs = 1_020L)
            currentState = jp.nuits.muse.audio.SoundPlayer.State.IDLE
            assertTrue(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 1_239L))
            assertFalse(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 1_240L))
            // Audio read after the tail but recorded during the sound is still the sound.
            assertTrue(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 1_250L, captureStartElapsedMs = 910L))
            assertFalse(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 1_550L, captureStartElapsedMs = 1_240L))
        } finally {
            EchoMuseRuntime.soundPlayerFactory = originalFactory
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }

    @Test fun framesRecordedDuringTheTapNeverReachTheDetectorHoweverLateTheyAreRead() {
        val test = WakeMeasurement(WakeTest(WakeTest.DEFAULT, startedAtElapsedMs = 1_000L))
        assertEquals(SettleStep.SETTLING, test.step(980L))
        assertEquals(SettleStep.SETTLING, test.step(null)) // Backlog without a timestamp.
        for (backlogMs in listOf(0L, 20L, 80L, 160L, 200L, 240L, 280L, 320L)) {
            val request = WakeTest(WakeTest.DEFAULT, startedAtElapsedMs = 1_000L)
            val measurement = WakeMeasurement(request)
            val fed = mutableListOf<Long>()
            var completed: WakeTest? = null
            var end = 1_000L - backlogMs
            while (completed == null && end < 1_000L + 8_000L) {
                completed = stepWakeTestFrame(
                    test = measurement,
                    captureEndElapsedMs = end,
                    resetWindow = {},
                    feedAndMeasure = { fed += end - 40L; false to 0.05f },
                    takePeakScore = { 0.05f },
                )
                end += 40L
            }
            assertNotNull("backlog=$backlogMs", completed)
            assertEquals("backlog=$backlogMs", WakeMeasurement.PREPARE_FRAMES + 75, fed.size)
            assertTrue("backlog=$backlogMs", fed.first() >= 1_200L)
            assertTrue("backlog=$backlogMs", end - 40L <= 1_000L + 4_000L)
        }
    }
}
