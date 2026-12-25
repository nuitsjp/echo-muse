package jp.nuits.echomuse.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import jp.nuits.muse.protocol.CallSilenceTimer
import jp.nuits.muse.protocol.VoiceCallEvent
import jp.nuits.muse.rtc.VideoCallEvent

internal class CallCoordinator(
    private val _state: MutableStateFlow<EchoMuseUiState>,
    private val active: () -> Boolean,
    private val silenceTimer: CallSilenceTimer,
    private val playReady: () -> Unit,
) {
    private val transcript = CallTranscript()

    private fun ready(transport: String? = null) {
        CallDiagnostics.record("call", if (transport == null) "voice_ready" else "video_ready")
        playReady()
        _state.update {
            if (active() && it.callPhase != CallPhase.IDLE)
                it.copy(callPhase = CallPhase.LISTENING, videoTransport = transport ?: it.videoTransport)
            else it
        }
    }

    fun onVoice(ev: VoiceCallEvent) {
        if (!active()) return
        when (ev) {
            is VoiceCallEvent.Ready -> ready()
            is VoiceCallEvent.WorkingChanged -> {
                _state.update { s ->
                    if (!active() || s.callPhase == CallPhase.IDLE) s
                    else if (ev.working && s.callPhase != CallPhase.SPEAKING) s.copy(callPhase = CallPhase.THINKING)
                    else if (!ev.working && s.callPhase == CallPhase.THINKING) s.copy(callPhase = CallPhase.LISTENING)
                    else s
                }
            }
            is VoiceCallEvent.TranscriptDelta -> {
                val cleaned = sanitizeDisplayText(ev.text)
                val textNow = transcript.update(ev.responseId, cleaned, final = false)
                silenceTimer.reply(textNow.takeLast(32))
                _state.update { s ->
                    if (active() && s.callPhase != CallPhase.IDLE)
                        s.copy(callPhase = CallPhase.SPEAKING, transcriptText = textNow)
                    else s
                }
            }
            is VoiceCallEvent.TranscriptDone -> {
                val cleaned = sanitizeDisplayText(ev.text)
                if (cleaned.isNotEmpty()) {
                    silenceTimer.reply(cleaned)
                    val textNow = transcript.update(ev.responseId, cleaned, final = true)
                    _state.update { s ->
                        if (active() && s.callPhase != CallPhase.IDLE) s.copy(transcriptText = textNow) else s
                    }
                }
            }
            is VoiceCallEvent.AudioLevel -> {
                _state.update { s ->
                    if (!active() || s.callPhase == CallPhase.IDLE) s
                    else {
                        val nextPhase = when {
                            ev.speaking -> CallPhase.SPEAKING
                            s.callPhase == CallPhase.SPEAKING -> CallPhase.LISTENING
                            else -> s.callPhase
                        }
                        s.copy(micRms = ev.micRms, callPhase = nextPhase)
                    }
                }
            }
            is VoiceCallEvent.PlaybackFlushed -> {
                _state.update { s ->
                    if (active() && s.callPhase != CallPhase.IDLE) {
                        s.copy(callPhase = CallPhase.LISTENING)
                    } else s
                }
            }
            is VoiceCallEvent.ResponseStarted,
            is VoiceCallEvent.ResponseDone,
            is VoiceCallEvent.AudioChunk,
            VoiceCallEvent.InputSuppressed -> Unit
        }
    }

    fun onVideo(ev: VideoCallEvent) {
        if (!active()) return
        when (ev) {
            is VideoCallEvent.Connected -> ready(ev.transport)
            is VideoCallEvent.VideoFrame -> {
                _state.update { s ->
                    if (active() &&
                        s.callPhase != CallPhase.IDLE &&
                        (s.liveVideoWidth != ev.width || s.liveVideoHeight != ev.height)
                    ) {
                        s.copy(liveVideoWidth = ev.width, liveVideoHeight = ev.height)
                    } else s
                }
            }
            is VideoCallEvent.AudioLevel -> {
                _state.update { s ->
                    if (!active() || s.callPhase == CallPhase.IDLE) s
                    else {
                        val nextPhase = if (ev.speaking) CallPhase.SPEAKING else CallPhase.LISTENING
                        s.copy(micRms = ev.micRms, callPhase = nextPhase)
                    }
                }
            }
        }
    }
}

internal class CallTranscript {
    private val responses = linkedMapOf<String, String>()
    private var anonymous = 0L

    fun update(id: String?, text: String, final: Boolean): String {
        val key = id?.let { "id:$it" } ?: "anonymous:$anonymous"
        responses[key] = (if (final) text else responses[key].orEmpty() + text).takeLast(2400)
        if (id == null && final) anonymous++
        while (responses.size > 1 && responses.values.drop(1).sumOf { it.length + 2 } >= 2400)
            responses.remove(responses.keys.first())
        return responses.values.joinToString("\n\n").takeLast(2400)
    }
}

internal fun sanitizeDisplayText(raw: String): String =
    buildString(raw.length) {
        for (ch in raw) {
            if (ch == '\n' || ch == '\t' || ch.code >= 0x20) append(ch)
        }
    }
