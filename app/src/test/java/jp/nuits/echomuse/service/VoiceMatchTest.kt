package jp.nuits.echomuse.service

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class VoiceMatchTest {
    /** Expected values come from kaldi-native-fbank with dither 0 and 80 bins. */
    @Test fun logMelMatchesKaldi() {
        val pcm = FloatArray(8000) {
            val t = it / 16000.0
            (0.3 * sin(2 * PI * (300 + 2000 * t) * t) + 0.1 * sin(2 * PI * 150 * t)).toFloat()
        }
        val features = VoiceFeatures.logMel(pcm)
        assertEquals(48 * VoiceFeatures.BINS, features.size)
        val bins = intArrayOf(0, 5, 20, 40, 60, 79)
        mapOf(
            0 to floatArrayOf(-6.739f, -1.129f, -10.474f, -15.942f, -15.942f, -15.942f),
            20 to floatArrayOf(-7.661f, -1.144f, -10.486f, -11.923f, -15.942f, -15.942f),
            47 to floatArrayOf(-8.394f, -1.144f, -15.54f, -7.758f, -15.554f, -15.942f),
        ).forEach { (frame, expected) ->
            bins.forEachIndexed { i, bin ->
                assertEquals("$frame/$bin", expected[i], features[frame * VoiceFeatures.BINS + bin], 0.05f)
            }
        }
    }

    @Test fun resamplingKeepsSpeechAndRemovesAliases() {
        fun level(hz: Int): Double {
            val out = VoiceFeatures.to16k(ShortArray(24_000) { (16384 * sin(2 * PI * hz * it / 24_000)).toInt().toShort() })
            assertEquals(16_000, out.size)
            return sqrt((1000 until 15_000).sumOf { (out[it] * out[it]).toDouble() } / 14_000)
        }
        assertEquals(0.3535, level(1000), 0.005)
        assertTrue(level(10_000) < 0.004)
    }

    @Test fun trimKeepsThePhraseWithMargins() {
        val pcm = FloatArray(25_600) { if (it in 8000 until 17_600) 0.5f else 0.001f }
        assertEquals(9600 + 3200, VoiceFeatures.trim(pcm).size)
        assertEquals(0, VoiceFeatures.trim(FloatArray(0)).size)
    }

    @Test fun recentAudioReturnsTheNewestSamplesInOrder() {
        val recent = RecentAudio(5)
        recent.push(shortArrayOf(1, 2, 3), 3)
        assertArrayEquals(shortArrayOf(1, 2, 3), recent.snapshot())
        recent.push(shortArrayOf(4, 5, 6, 7), 4)
        assertArrayEquals(shortArrayOf(3, 4, 5, 6, 7), recent.snapshot())
        recent.clear()
        assertEquals(0, recent.snapshot().size)
    }

    @Test fun profilesSurviveStorageAndRejectOtherVoices() {
        val mine = listOf(floatArrayOf(1f, 0.1f, 0f), floatArrayOf(1f, 0f, 0.1f)).map(VoiceProfile::normalize)
        val profile = VoiceProfile.average(mine)
        assertArrayEquals(profile, VoiceProfile.decode(VoiceProfile.encode(profile)), 0f)
        assertTrue(abs(VoiceProfile.score(profile, mine[0]) - 100) <= 1)
        val other = floatArrayOf(0f, 1f, 0f)
        assertTrue(VoiceProfile.belongs(emptyList(), other))
        assertTrue(VoiceProfile.belongs(mine, mine[1]))
        assertFalse(VoiceProfile.belongs(mine, other))
        assertThrows(IllegalArgumentException::class.java) { VoiceProfile.normalize(FloatArray(3)) }
    }

    @Test fun trainingBlocksTheSensitivityTestAndClosesCleanly() {
        val ready = EchoMuseUiState(isPaired = true, hasSdkToken = true)
        EchoMuseRuntime.attachStoreForTest(null, initialState = ready)
        try {
            assertTrue(EchoMuseRuntime.beginVoiceTraining())
            assertEquals(VoiceTraining.Phase.READY, EchoMuseRuntime.state.value.voiceTraining!!.phase)
            EchoMuseRuntime.startWakeTest(10)
            assertNull(EchoMuseRuntime.state.value.wakeTest)
            EchoMuseRuntime.startVoiceEnrollment()
            assertTrue(EchoMuseRuntime.state.value.voiceTraining!!.enrolling)
            EchoMuseRuntime.setVoiceMatchEnabled(true)
            assertFalse(EchoMuseRuntime.state.value.voiceMatchEnabled)
            EchoMuseRuntime.endWakeTuning()
            assertEquals(ready, EchoMuseRuntime.state.value)
        } finally {
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }
}
