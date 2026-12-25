package jp.nuits.echomuse.service

import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import jp.nuits.muse.audio.AndroidMic24kCapture
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import jp.nuits.muse.wakeword.WakeWordBacklogException
import jp.nuits.muse.wakeword.WakeWordDetector
import java.util.concurrent.atomic.AtomicBoolean

internal class AudioCaptureLoop(
    private val scope: CoroutineScope,
    private val _state: MutableStateFlow<EchoMuseUiState>,
    private val preRollBuffer: PreRollFrameBuffer,
    private val detectorResetRequested: AtomicBoolean,
    private val isCallActive: () -> Boolean,
    private val canListen: () -> Boolean,
    private val onWake: () -> Unit,
    private val onOverflow: () -> Unit,
) {
    private var audioLoopJob: Job? = null

    fun restartAudioLoop() {
        val prev = audioLoopJob
        audioLoopJob = null
        ensureAudioLoop(waitForPrevious = prev)
    }

    fun ensureAudioLoop(waitForPrevious: Job? = null) {
        if (audioLoopJob?.isActive == true) return
        audioLoopJob = scope.launch {
            if (waitForPrevious != null) {
                try {
                    waitForPrevious.cancelAndJoin()
                } catch (_: Exception) {
                }
            }
            while (isActive) {
                if (!_state.value.hasMicPermission) {
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(2000L)
                    continue
                }
                var record: AndroidMic24kCapture? = null
                var detector: WakeWordDetector? = null
                try {
                    val sensitivity = _state.value.wakeSensitivity
                    detector = WakeWordDetector(sensitivity)
                    record = AndroidMic24kCapture()

                    val frameShorts = ShortArray(RealtimeVoiceCall.FRAME_SAMPLES)
                    var silentSamples = 0
                    val muteSamples = RealtimeVoiceCall.SAMPLE_RATE * 600 / 1000

                    while (isActive && _state.value.hasMicPermission) {
                        val pcmBytes = record.nextFrame()
                        val nowElapsed = SystemClock.elapsedRealtime()
                        silentSamples = if (pcmBytes.all { it == 0.toByte() }) {
                            (silentSamples + pcmBytes.size / 2).coerceAtMost(muteSamples)
                        } else 0
                        val hwMuted = silentSamples >= muteSamples

                        val callActive = isCallActive()
                        if (callActive) {
                            try {
                                preRollBuffer.pushFrame(pcmBytes, nowElapsed)
                            } catch (_: WakeWordBacklogException) {
                                onOverflow()
                                continue
                            }
                        }

                        if (detectorResetRequested.compareAndSet(true, false)) {
                            detector.reset()
                        }

                        val inCooldown = nowElapsed < _state.value.postHangupGuardUntilElapsedMs
                        val curState = _state.value
                        val shouldDetect = !callActive && canListen() &&
                            !inCooldown &&
                            curState.wakeWordEnabled &&
                            curState.suspendedVmId == null &&
                            curState.isPaired &&
                            curState.effectiveStage == ScreenStage.STANDBY &&
                            !hwMuted

                        var woke = false
                        if (shouldDetect) {
                            val readTotal = pcmBytes.size / 2
                            ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
                                .asShortBuffer().get(frameShorts, 0, readTotal)
                            woke = detector.feed24k(frameShorts, readTotal)
                        }

                        val cur = _state.value
                        if (woke || cur.wakeListeningActive != shouldDetect || cur.hardwareMicMuted != hwMuted) {
                            val score = if (woke) detector.takePeakScore() else 0f
                            _state.update { s ->
                                s.copy(
                                    wakeListeningActive = shouldDetect,
                                    hardwareMicMuted = hwMuted,
                                    lastWakeScore = if (score > 0f) score else s.lastWakeScore,
                                )
                            }
                        }

                        if (woke && !isCallActive()) {
                            detector.reset()
                            onWake()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("EchoMuse", "Audio capture loop restarting after error: ${e.message}")
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(1500L)
                } finally {
                    try {
                        record?.close()
                    } catch (_: Exception) {
                    }
                    try {
                        detector?.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}
