package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.CallSilenceTimer
import jp.nuits.muse.protocol.VoiceCallEvent
import jp.nuits.muse.rtc.VideoCallEvent
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class CallCoordinatorTest {
    private val state = MutableStateFlow(EchoMuseUiState(callPhase = CallPhase.CONNECTING))
    private var active = true
    private var chimes = 0
    private val events = CallCoordinator(state, { active }, CallSilenceTimer {}) { chimes++ }

    @Test fun levelsDoNotSignalReadinessOrEndThinking() {
        events.onVideo(VideoCallEvent.AudioLevel(10, false))
        assertEquals(CallPhase.CONNECTING, state.value.callPhase)
        events.onVoice(VoiceCallEvent.Ready)
        events.onVoice(VoiceCallEvent.WorkingChanged(true))
        events.onVoice(VoiceCallEvent.AudioLevel(5, false))
        assertEquals(CallPhase.THINKING, state.value.callPhase)
        events.onVoice(VoiceCallEvent.AudioLevel(0, true))
        assertEquals(CallPhase.SPEAKING, state.value.callPhase)
        events.onVoice(VoiceCallEvent.AudioLevel(10, false))
        assertEquals(CallPhase.LISTENING, state.value.callPhase)
    }

    @Test fun closedAndReplacedCallsCannotUpdateTheScreenOrPlayReady() {
        events.onVideo(VideoCallEvent.Connected("udp"))
        assertEquals("udp", state.value.videoTransport)
        events.onVideo(VideoCallEvent.AudioLevel(30, true))
        assertEquals(CallPhase.SPEAKING, state.value.callPhase)
        active = false
        val before = state.value
        events.onVideo(VideoCallEvent.VideoFrame(320, 240))
        events.onVideo(VideoCallEvent.Connected("tcp"))
        assertSame(before, state.value)
        active = true
        state.value = EchoMuseUiState()
        events.onVoice(VoiceCallEvent.Ready)
        assertEquals(CallPhase.IDLE, state.value.callPhase)
        assertEquals(1, chimes)
    }

    @Test fun cachedTargetsRequireMatchingOwnerVmAndAge() {
        val target = LinkCoordinator.CachedVmTarget("a", "one", "", "", 10L)
        assertTrue(target.usableBy("a", null, 10L))
        assertTrue(target.usableBy("a", "one", 10L))
        assertFalse(target.usableBy("a", "two", 10L))
        assertFalse(target.usableBy("b", "one", 10L))
        assertFalse(target.usableBy("a", "one", 10L + 25 * 60_000L))
    }

    @Test fun soundEffectDuringListeningCallSuppressesSpeakPromptUntilEchoTailClears() {
        val listening = EchoMuseUiState(callPhase = CallPhase.LISTENING, soundEffectActive = false, transcriptText = "")
        assertFalse(listening.isSoundEffectPlayingInCall)
        assertTrue(listening.shouldShowListeningPrompt)

        val playingSound = listening.copy(soundEffectActive = true)
        assertTrue(playingSound.isSoundEffectPlayingInCall)
        assertFalse(playingSound.shouldShowListeningPrompt)

        val withCaption = listening.copy(transcriptText = "Hello")
        assertFalse(withCaption.shouldShowListeningPrompt)

        val resumed = playingSound.copy(soundEffectActive = false)
        assertFalse(resumed.isSoundEffectPlayingInCall)
        assertTrue(resumed.shouldShowListeningPrompt)
    }
}
