package jp.nuits.echomuse.service

import android.os.SystemClock
import android.util.Log
import jp.nuits.echomuse.BuildConfig
import jp.nuits.echomuse.customwake.CustomWakeAudioSession
import jp.nuits.echomuse.customwake.CustomWakeModel
import jp.nuits.echomuse.customwake.WakeEngine
import jp.nuits.muse.audio.AndroidMic24kCapture
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import jp.nuits.muse.wakeword.WakeWordBacklogException
import jp.nuits.muse.wakeword.WakeWordDetector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/** Live frame telemetry emitted while the unified S3 sensitivity & test screen is open. */
data class WakeLiveTelemetry(
    val score: Float = 0f,
    val micRms: Int = 0,
    val hitCount: Int = 0,
    val hitAtElapsedMs: Long = 0L,
    val seq: Long = 0L,
)

/** Each detector reset also invalidates any detection still waiting to start a call. */
internal class WakeCallGuard {
    private val revision = AtomicLong()
    val generation get() = revision.get()
    fun reset() { revision.incrementAndGet() }

    private var wakeCall: Long? = null

    fun register(call: Long, detection: Long?, enabled: Boolean): Boolean {
        if (detection != null && (!enabled || detection != generation)) return false
        wakeCall = if (detection != null) call else null
        return true
    }

    fun disable(activeCall: Long): Long? {
        reset()
        return wakeCall?.takeIf { it == activeCall }
    }
}

internal enum class WakeResetAction {
    NONE,
    COLD,
    WARM_WINDOW,
}

internal fun wakeDetectorResetAction(
    wasFeeding: Boolean,
    willFeed: Boolean,
    detectorGeneration: Long,
    currentGeneration: Long,
    previousRequest: WakeTest?,
    currentRequest: WakeTest?,
    wasTuning: Boolean = false,
    isTuning: Boolean = false,
): WakeResetAction = when {
    !willFeed -> WakeResetAction.NONE
    !wasFeeding -> WakeResetAction.COLD
    wasTuning && !isTuning -> WakeResetAction.COLD
    previousRequest !== currentRequest && currentRequest != null -> WakeResetAction.COLD
    detectorGeneration != currentGeneration -> WakeResetAction.WARM_WINDOW
    else -> WakeResetAction.NONE
}

internal fun shouldReleaseIdleDetectors(
    willFeed: Boolean,
    callActive: Boolean,
    trainingActive: Boolean,
    soundSuppressed: Boolean,
    inCooldown: Boolean,
    testOrCaptureConfigured: Boolean,
): Boolean = !willFeed && (
    callActive ||
        (!testOrCaptureConfigured && (trainingActive || (!soundSuppressed && !inCooldown)))
    )

internal fun stepWakeTestFrame(
    test: WakeMeasurement,
    captureEndElapsedMs: Long?,
    frameDurationMs: Long = WakeMeasurement.FRAME_MS,
    resetWindow: (Float) -> Unit,
    onPrepared: () -> Unit = {},
    feedAndMeasure: () -> Pair<Boolean, Float>,
    takePeakScore: () -> Float,
): WakeTest? {
    val threshold = test.request.threshold / 100f
    when (test.step(captureEndElapsedMs, frameDurationMs)) {
        SettleStep.SETTLING -> Unit
        SettleStep.PREPARING -> feedAndMeasure()
        SettleStep.PREPARED -> {
            feedAndMeasure()
            resetWindow(threshold)
            onPrepared()
        }
        SettleStep.READY -> {
            val (hit, peakWindowMean) = feedAndMeasure()
            if (test.append(peakWindowMean, hit)) return test.result(takePeakScore())
        }
    }
    return null
}

private fun isAllZeroBytes(bytes: ByteArray): Boolean {
    for (b in bytes) {
        if (b != 0.toByte()) return false
    }
    return true
}

private fun pcm16Rms(pcmBytes: ByteArray): Int {
    val samples = pcmBytes.size / 2
    if (samples <= 0) return 0
    var sum = 0.0
    var count = 0
    var i = 0
    while (i + 1 < pcmBytes.size) {
        val lo = pcmBytes[i].toInt() and 0xFF
        val hi = pcmBytes[i + 1].toInt()
        val sample = (hi shl 8) or lo
        sum += sample.toDouble() * sample.toDouble()
        count++
        i += 8 // stride 4 samples for ultra-lightweight UI RMS
    }
    return if (count > 0) sqrt(sum / count).toInt() else 0
}

/**
 * Host application audio loop: reads 16/24 kHz PCM once via [AndroidMic24kCapture] and multiplexes
 * between call input ([PreRollFrameBuffer]), standard "Hey Muse" detection & live test ([WakeWordDetector]),
 * and custom wake-word capture/test/standby ([CustomWakeAudioSession]).
 */
internal class AudioCaptureLoop(
    private val scope: CoroutineScope,
    private val _state: MutableStateFlow<EchoMuseUiState>,
    private val preRollBuffer: PreRollFrameBuffer,
    private val wakeCalls: WakeCallGuard,
    private val wakeEngine: () -> WakeEngine,
    private val isCallActive: () -> Boolean,
    private val canListen: () -> Boolean,
    private val muteCallInput: (captureStartElapsedMs: Long, nowElapsedMs: Long) -> Boolean = { _, _ -> false },
    private val standardLiveTestThreshold: () -> Int? = { null },
    private val suppressLiveUntilMs: () -> Long = { 0L },
    private val onLiveTelemetry: (WakeLiveTelemetry) -> Unit = {},
    private val wakeCaptureRecorder: () -> WakeCaptureRecorder? = { null },
    private val onWake: (Long, String?) -> Unit,
    private val onOverflow: () -> Unit,
) {
    private var audioLoopJob: Job? = null
    @Volatile
    private var activeRecord: AndroidMic24kCapture? = null
    val inputLatencyMs: Long
        get() = activeRecord?.inputLatencyMs ?: 0L

    fun ensureAudioLoop() {
        if (audioLoopJob?.isActive == true) return
        audioLoopJob = scope.launch {
            var loggedCaptureRate: Int? = null
            while (isActive) {
                if (!_state.value.hasMicPermission) {
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(2000L)
                    continue
                }
                var record: AndroidMic24kCapture? = null
                val engine = wakeEngine()
                var standardDetector: WakeWordDetector? = null
                var customSession: CustomWakeAudioSession? = null
                try {
                    customSession = engine.createAudioSession()
                    record = AndroidMic24kCapture()
                    activeRecord = record

                    var silentSamples = 0
                    var detectorGeneration = -1L
                    var measurement: WakeMeasurement? = null
                    var selectedCustomModel: CustomWakeModel? = null
                    var wasUsingCustom = false
                    var wasFeedingDetector = false
                    var wasTuning = false

                    var lastStdLiveCutoff = 0
                    var stdLiveHitCount = 0
                    var lastStdLiveHitMs = 0L
                    var telemetrySeq = 0L

                    // Dev-only burst score logger (active only while wake_capture is enabled).
                    var burstActive = false
                    var burstSource = ""
                    var burstMode = ""
                    var burstMaxScore = 0f
                    var burstMaxRms = 0
                    var burstThreshold = 0
                    var burstHit = false
                    var burstLastActiveMs = 0L
                    var burstLastLogMs = 0L

                    fun flushScoreBurst(nowMs: Long, force: Boolean) {
                        if (!burstActive) return
                        if (!force && nowMs - burstLastActiveMs < SCORE_BURST_END_MS) return
                        Log.i(
                            SCORE_LOG_TAG,
                            String.format(
                                Locale.ROOT,
                                "BURST src=%s mode=%s max_score=%.3f thresh=%.2f peak_rms=%d hit=%b",
                                burstSource,
                                burstMode,
                                burstMaxScore,
                                burstThreshold / 100f,
                                burstMaxRms,
                                burstHit,
                            ),
                        )
                        burstActive = false
                        burstMaxScore = 0f
                        burstMaxRms = 0
                        burstHit = false
                    }

                    fun observeDevScore(
                        source: String,
                        mode: String,
                        score: Float,
                        threshPercent: Int,
                        rms: Int,
                        hit: Boolean,
                        nowMs: Long,
                    ) {
                        if (wakeCaptureRecorder()?.config?.enabled != true) {
                            burstActive = false
                            return
                        }
                        if (score >= SCORE_LOG_MIN || hit) {
                            if (!burstActive || burstSource != source || burstMode != mode) {
                                flushScoreBurst(nowMs, force = true)
                                burstActive = true
                                burstSource = source
                                burstMode = mode
                                burstMaxScore = score
                                burstMaxRms = rms
                                burstThreshold = threshPercent
                                burstHit = hit
                                burstLastLogMs = 0L
                            } else {
                                if (score > burstMaxScore) burstMaxScore = score
                                if (rms > burstMaxRms) burstMaxRms = rms
                                burstThreshold = threshPercent
                                if (hit) burstHit = true
                            }
                            burstLastActiveMs = nowMs
                            if (hit || nowMs - burstLastLogMs >= SCORE_LOG_INTERVAL_MS) {
                                burstLastLogMs = nowMs
                                Log.i(
                                    SCORE_LOG_TAG,
                                    String.format(
                                        Locale.ROOT,
                                        "FRAME src=%s mode=%s score=%.3f burst_max=%.3f thresh=%.2f rms=%d hit=%b",
                                        source,
                                        mode,
                                        score,
                                        burstMaxScore,
                                        threshPercent / 100f,
                                        rms,
                                        hit,
                                    ),
                                )
                            }
                            if (hit) flushScoreBurst(nowMs, force = true)
                        } else {
                            flushScoreBurst(nowMs, force = false)
                        }
                    }

                    fun ensureStandardDetector(): WakeWordDetector =
                        standardDetector ?: WakeWordDetector().also { standardDetector = it }

                    fun closeStandardDetector() {
                        standardDetector?.close()
                        standardDetector = null
                    }

                    while (isActive && _state.value.hasMicPermission) {
                        val generation = wakeCalls.generation
                        val captured = record.nextCapturedFrame(produce24k = isCallActive())
                        val nowElapsed = SystemClock.elapsedRealtime()
                        if (loggedCaptureRate != captured.nativeSampleRate) {
                            Log.i("EchoMuse", "Microphone capture rate: ${captured.nativeSampleRate}Hz")
                            loggedCaptureRate = captured.nativeSampleRate
                        }
                        val nativeBytes = captured.nativePcm
                        val pcmBytes = captured.pcm24k
                        val frameDurationMs = (nativeBytes.size.toLong() * 1000L / (captured.nativeSampleRate * 2L))
                            .coerceAtLeast(1L)
                        val captureEndElapsed = captured.captureEndElapsedMs
                        val captureStartElapsed = (captureEndElapsed ?: nowElapsed) - frameDurationMs
                        val muteSamples = captured.nativeSampleRate * 600 / 1000
                        silentSamples = if (isAllZeroBytes(nativeBytes)) {
                            (silentSamples + nativeBytes.size / 2).coerceAtMost(muteSamples)
                        } else 0
                        val hwMuted = silentSamples >= muteSamples
                        val soundSuppressed = muteCallInput(
                            captured.earliestStartElapsedMs ?: captureStartElapsed,
                            nowElapsed,
                        )

                        val callActive = isCallActive()
                        if (callActive && pcmBytes.isNotEmpty()) {
                            val callFrame = if (soundSuppressed) ByteArray(pcmBytes.size) else pcmBytes
                            val callScale = if (soundSuppressed) 1.0 else captured.autoGainScale
                            try {
                                preRollBuffer.pushFrame(callFrame, captureStartElapsed, callScale)
                            } catch (_: WakeWordBacklogException) {
                                onOverflow()
                                continue
                            }
                        }

                        val tapSuppressed = nowElapsed < suppressLiveUntilMs()
                        val curState = _state.value
                        if (generation != wakeCalls.generation) continue

                        val customCaptureActive = !curState.wakeDataError && curState.wakeTuning && engine.isCaptureActive
                        if (customCaptureActive && (hwMuted || callActive)) {
                            engine.cancelActiveCapture(IllegalStateException("Microphone unavailable"))
                            wasFeedingDetector = false
                        }
                        val activeCustomCapture = customCaptureActive && !hwMuted && !callActive && !soundSuppressed

                        val activeStandardTest = curState.wakeTest?.takeIf { !curState.wakeDataError && it.running }
                        if (activeStandardTest != null && (hwMuted || callActive || soundSuppressed)) {
                            measurement = null
                            wasFeedingDetector = false
                            _state.update { it.finishWakeTest(activeStandardTest, activeStandardTest.copy(running = false, failed = true)) }
                        }
                        val standardTestRequest = if (hwMuted || callActive || soundSuppressed) null else activeStandardTest

                        val inCooldown = nowElapsed < curState.postHangupGuardUntilElapsedMs
                        val canMonitorAudio = !curState.wakeDataError && !callActive && canListen() &&
                            !inCooldown &&
                            !soundSuppressed &&
                            curState.wakeWordEnabled &&
                            curState.suspendedVmId == null &&
                            curState.isPaired &&
                            curState.effectiveStage == ScreenStage.STANDBY &&
                            !hwMuted
                        val shouldDetect = !curState.wakeTuning && canMonitorAudio

                        val activeCustomLiveTest = !curState.wakeDataError &&
                            curState.wakeTuning &&
                            !activeCustomCapture &&
                            standardTestRequest == null &&
                            engine.isLiveTestActive &&
                            !hwMuted &&
                            !callActive

                        val stdLiveCutoff = if (!curState.wakeDataError &&
                            curState.wakeTuning &&
                            !activeCustomCapture &&
                            !activeCustomLiveTest &&
                            standardTestRequest == null &&
                            !hwMuted &&
                            !callActive
                        ) {
                            standardLiveTestThreshold()
                        } else {
                            null
                        }
                        val activeStandardLiveTest = stdLiveCutoff != null
                        val liveSuppressed = soundSuppressed || tapSuppressed

                        customSession.setSuppressed(soundSuppressed || (activeCustomLiveTest && tapSuppressed))
                        standardDetector?.setSuppressed(soundSuppressed || (activeStandardLiveTest && tapSuppressed))

                        val activeStandbyCustomModel = if (!curState.wakeDataError && !engine.store.loadFailed) {
                            engine.store.library.active?.model
                        } else {
                            null
                        }

                        val useCustom = activeCustomCapture ||
                            activeCustomLiveTest ||
                            (shouldDetect && activeStandbyCustomModel != null)
                        val willFeed = shouldDetect ||
                            standardTestRequest != null ||
                            activeCustomCapture ||
                            activeCustomLiveTest ||
                            activeStandardLiveTest

                        val desiredCustomModel = if (shouldDetect && !activeCustomCapture && !activeCustomLiveTest) {
                            activeStandbyCustomModel
                        } else {
                            null
                        }
                        val targetChanged = useCustom != wasUsingCustom || selectedCustomModel !== desiredCustomModel
                        val thresholdPercent = standardTestRequest?.threshold
                            ?: stdLiveCutoff
                            ?: curState.wakeThreshold

                        val action = if (willFeed && targetChanged) {
                            WakeResetAction.COLD
                        } else {
                            wakeDetectorResetAction(
                                wasFeeding = wasFeedingDetector,
                                willFeed = willFeed,
                                detectorGeneration = detectorGeneration,
                                currentGeneration = generation,
                                previousRequest = measurement?.request,
                                currentRequest = standardTestRequest,
                                wasTuning = wasTuning,
                                isTuning = curState.wakeTuning,
                            )
                        }

                        val recorder = wakeCaptureRecorder()
                        when (action) {
                            WakeResetAction.COLD -> {
                                flushScoreBurst(nowElapsed, force = true)
                                recorder?.resetRing()
                                if (useCustom) {
                                    closeStandardDetector()
                                    customSession.selectModel(desiredCustomModel, thresholdPercent)
                                    customSession.reset()
                                } else {
                                    customSession.selectModel(null, thresholdPercent)
                                    val std = ensureStandardDetector()
                                    std.setSuppressed(soundSuppressed || (activeStandardLiveTest && tapSuppressed))
                                    std.resetWithThreshold(thresholdPercent / 100f)
                                }
                                selectedCustomModel = desiredCustomModel
                                wasUsingCustom = useCustom
                                detectorGeneration = generation
                                measurement = standardTestRequest?.let { WakeMeasurement(it) }
                                if (activeStandardLiveTest) {
                                    lastStdLiveCutoff = stdLiveCutoff ?: 0
                                    stdLiveHitCount = 0
                                    lastStdLiveHitMs = 0L
                                }
                            }
                            WakeResetAction.WARM_WINDOW -> {
                                if (useCustom) {
                                    customSession.resetWindow(thresholdPercent)
                                } else {
                                    ensureStandardDetector().resetWindow(thresholdPercent / 100f)
                                }
                                detectorGeneration = generation
                                measurement = standardTestRequest?.let { WakeMeasurement(it) }
                            }
                            WakeResetAction.NONE -> {
                                if (!willFeed) {
                                    flushScoreBurst(nowElapsed, force = true)
                                    recorder?.resetRing()
                                    measurement = null
                                    val testOrCaptureConfigured = engine.isSessionActive ||
                                        standardLiveTestThreshold() != null ||
                                        curState.wakeTest?.running == true
                                    if (shouldReleaseIdleDetectors(
                                            willFeed = false,
                                            callActive = callActive,
                                            trainingActive = curState.trainingPercent != null,
                                            soundSuppressed = soundSuppressed,
                                            inCooldown = inCooldown,
                                            testOrCaptureConfigured = testOrCaptureConfigured,
                                        )
                                    ) {
                                        closeStandardDetector()
                                        customSession.selectModel(null, thresholdPercent)
                                        selectedCustomModel = null
                                        wasUsingCustom = false
                                    }
                                }
                            }
                        }
                        if (!activeStandardLiveTest) {
                            lastStdLiveCutoff = 0
                        }
                        wasFeedingDetector = willFeed
                        wasTuning = curState.wakeTuning

                        var woke = false
                        var decisionScore = 0f
                        var peakScore = 0f
                        fun buildWakeTrigger(
                            source: String,
                            customMode: Boolean,
                            cutoffPercent: Int,
                            decision: Float,
                            peak: Float,
                        ): WakeCaptureTrigger {
                            val lib = if (customMode && !curState.wakeDataError && !engine.store.loadFailed) {
                                engine.store.library
                            } else {
                                null
                            }
                            val profile = lib?.active
                            return WakeCaptureTrigger(
                                triggerSource = source,
                                wakeMode = if (customMode) WakeCaptureRecorder.MODE_CUSTOM else WakeCaptureRecorder.MODE_STANDARD,
                                profileNumber = profile?.number,
                                profileName = profile?.name,
                                speakerCount = profile?.speakers?.size,
                                similarPhraseCount = profile?.similarPhrases?.size,
                                householdSoundCount = lib?.householdSounds?.size,
                                threshold = cutoffPercent,
                                recommendedThreshold = profile?.recommendedThreshold,
                                sensitivityLevel = profile?.sensitivityLevel,
                                decisionScore = decision,
                                peakScore = peak,
                                nativeSampleRateHz = captured.nativeSampleRate,
                                autoGainScale = captured.autoGainScale,
                                appVersion = BuildConfig.APP_VERSION,
                                customWakeVersion = BuildConfig.CUSTOM_WAKE_VERSION,
                            )
                        }
                        if (willFeed) {
                            val eligibleForCapture = (shouldDetect || activeCustomLiveTest || activeStandardLiveTest) &&
                                !activeCustomCapture && !soundSuppressed && !hwMuted
                            recorder?.onAudioFrame(
                                nativePcm = captured.nativePcm,
                                nativeSampleRateHz = captured.nativeSampleRate,
                                pcm24k = pcmBytes,
                                eligibleForCapture = eligibleForCapture,
                            )
                            if (useCustom) {
                                val prevCustomLiveHits = if (activeCustomLiveTest) engine.liveTestHit.value?.count ?: 0 else 0
                                val res = customSession.feedPcm(
                                    nativePcm = captured.nativePcm,
                                    nativeSampleRate = captured.nativeSampleRate,
                                    pcm24k = pcmBytes,
                                    captureStartElapsedMs = captureStartElapsed,
                                    captureEndElapsedMs = captureEndElapsed,
                                    nowElapsedMs = nowElapsed,
                                )
                                if (activeCustomLiveTest) {
                                    val hitState = engine.liveTestHit.value
                                    val currentLiveHits = hitState?.count ?: 0
                                    val liveHit = currentLiveHits > prevCustomLiveHits && !liveSuppressed
                                    val liveRms = pcm16Rms(nativeBytes)
                                    val liveScore = if (liveSuppressed) 0f else if (liveHit) (hitState?.score ?: res.decisionScore) else res.decisionScore
                                    observeDevScore(
                                        source = WakeCaptureRecorder.SOURCE_LIVE_TEST,
                                        mode = WakeCaptureRecorder.MODE_CUSTOM,
                                        score = liveScore,
                                        threshPercent = curState.wakeThreshold,
                                        rms = liveRms,
                                        hit = liveHit,
                                        nowMs = nowElapsed,
                                    )
                                    if (liveHit) {
                                        recorder?.captureTrigger(
                                            buildWakeTrigger(
                                                source = WakeCaptureRecorder.SOURCE_LIVE_TEST,
                                                customMode = true,
                                                cutoffPercent = curState.wakeThreshold,
                                                decision = hitState?.score ?: res.decisionScore,
                                                peak = res.peakScore,
                                            ),
                                        )
                                    }
                                    onLiveTelemetry(
                                        WakeLiveTelemetry(
                                            score = if (liveSuppressed) 0f else res.decisionScore,
                                            micRms = liveRms,
                                            hitCount = currentLiveHits,
                                            hitAtElapsedMs = hitState?.timestampMs ?: 0L,
                                            seq = ++telemetrySeq,
                                        ),
                                    )
                                } else if (activeCustomCapture) {
                                    onLiveTelemetry(
                                        WakeLiveTelemetry(
                                            score = 0f,
                                            micRms = pcm16Rms(nativeBytes),
                                            seq = ++telemetrySeq,
                                        ),
                                    )
                                } else if (shouldDetect) {
                                    observeDevScore(
                                        source = WakeCaptureRecorder.SOURCE_STANDBY,
                                        mode = WakeCaptureRecorder.MODE_CUSTOM,
                                        score = res.decisionScore,
                                        threshPercent = thresholdPercent,
                                        rms = pcm16Rms(nativeBytes),
                                        hit = res.detected,
                                        nowMs = nowElapsed,
                                    )
                                    if (res.detected) {
                                        woke = true
                                        decisionScore = res.decisionScore
                                        peakScore = res.peakScore
                                    }
                                }
                            } else {
                                val std = ensureStandardDetector()
                                val test = measurement
                                if (test != null) {
                                    val completed = stepWakeTestFrame(
                                        test = test,
                                        captureEndElapsedMs = captureEndElapsed,
                                        frameDurationMs = frameDurationMs,
                                        resetWindow = std::resetWindow,
                                        onPrepared = { _state.update { it.markWakeTestReady(test.request) } },
                                        feedAndMeasure = {
                                            val hit = std.feedPcm(captured.nativePcm, captured.nativeSampleRate)
                                            hit to std.takePeakWindowMean()
                                        },
                                        takePeakScore = std::takePeakScore,
                                    )
                                    if (completed != null) {
                                        _state.update { it.finishWakeTest(test.request, completed) }
                                    }
                                } else if (stdLiveCutoff != null) {
                                    if (lastStdLiveCutoff != stdLiveCutoff) {
                                        std.resetWindow(stdLiveCutoff / 100f)
                                        lastStdLiveCutoff = stdLiveCutoff
                                    }
                                    val hit = std.feedPcm(captured.nativePcm, captured.nativeSampleRate)
                                    val score = if (liveSuppressed) 0f else std.takePeakWindowMean()
                                    val liveRms = pcm16Rms(nativeBytes)
                                    val stdLiveHit = hit && !liveSuppressed && nowElapsed - lastStdLiveHitMs >= LIVE_TEST_DEBOUNCE_MS
                                    observeDevScore(
                                        source = WakeCaptureRecorder.SOURCE_LIVE_TEST,
                                        mode = WakeCaptureRecorder.MODE_STANDARD,
                                        score = score,
                                        threshPercent = stdLiveCutoff,
                                        rms = liveRms,
                                        hit = stdLiveHit,
                                        nowMs = nowElapsed,
                                    )
                                    if (stdLiveHit) {
                                        val livePeak = std.takePeakScore()
                                        recorder?.captureTrigger(
                                            buildWakeTrigger(
                                                source = WakeCaptureRecorder.SOURCE_LIVE_TEST,
                                                customMode = false,
                                                cutoffPercent = stdLiveCutoff,
                                                decision = score,
                                                peak = livePeak,
                                            ),
                                        )
                                        stdLiveHitCount++
                                        lastStdLiveHitMs = nowElapsed
                                        std.resetWindow(stdLiveCutoff / 100f)
                                    }
                                    onLiveTelemetry(
                                        WakeLiveTelemetry(
                                            score = score,
                                            micRms = liveRms,
                                            hitCount = stdLiveHitCount,
                                            hitAtElapsedMs = lastStdLiveHitMs,
                                            seq = ++telemetrySeq,
                                        ),
                                    )
                                } else {
                                    val hit = std.feedPcm(captured.nativePcm, captured.nativeSampleRate)
                                    if (shouldDetect && hit) {
                                        woke = true
                                        decisionScore = std.takePeakWindowMean()
                                        peakScore = std.takePeakScore()
                                    }
                                }
                            }
                        }

                        val cur = _state.value
                        val soundEffectInCall = callActive && soundSuppressed
                        if (woke ||
                            cur.wakeListeningActive != shouldDetect ||
                            cur.hardwareMicMuted != hwMuted ||
                            cur.soundEffectActive != soundEffectInCall
                        ) {
                            if (woke) {
                                Log.i(
                                    "EchoMuse",
                                    String.format(
                                        Locale.ROOT,
                                        "Wake triggered: score=%.3f peak=%.3f threshold=%.2f",
                                        decisionScore,
                                        peakScore,
                                        curState.wakeThreshold / 100f,
                                    ),
                                )
                            }
                            _state.update { s ->
                                s.copy(
                                    wakeListeningActive = shouldDetect,
                                    hardwareMicMuted = hwMuted,
                                    soundEffectActive = soundEffectInCall,
                                    lastWakeScore = if (woke && peakScore > 0f) peakScore else s.lastWakeScore,
                                )
                            }
                        }

                        if (woke && !isCallActive()) {
                            val captureId = recorder?.captureTrigger(
                                buildWakeTrigger(
                                    source = WakeCaptureRecorder.SOURCE_STANDBY,
                                    customMode = useCustom,
                                    cutoffPercent = thresholdPercent,
                                    decision = decisionScore,
                                    peak = peakScore,
                                ),
                            )
                            if (useCustom) customSession.reset() else standardDetector?.reset()
                            onWake(generation, captureId)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    engine.cancelActiveCapture(e)
                    Log.w("EchoMuse", "Audio capture loop restarting after error: ${e.message}")
                    _state.update { state ->
                        val test = state.wakeTest
                        state.copy(
                            wakeListeningActive = false,
                            wakeTestSettling = false,
                            wakeTest = if (test?.running == true) test.copy(running = false, failed = true) else test,
                        )
                    }
                    delay(1500L)
                } finally {
                    if (activeRecord === record) {
                        activeRecord = null
                    }
                    try {
                        record?.close()
                    } catch (_: Exception) {
                    }
                    try {
                        customSession?.close()
                    } catch (_: Exception) {
                    }
                    try {
                        standardDetector?.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    companion object {
        private const val LIVE_TEST_DEBOUNCE_MS = 1_400L
        private const val SCORE_LOG_TAG = "EchoMuseWakeScore"
        private const val SCORE_LOG_MIN = 0.03f
        private const val SCORE_LOG_INTERVAL_MS = 240L
        private const val SCORE_BURST_END_MS = 500L
    }
}
