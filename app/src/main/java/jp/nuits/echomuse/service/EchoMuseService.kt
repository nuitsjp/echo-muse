package jp.nuits.echomuse.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import jp.nuits.echomuse.R
import jp.nuits.echomuse.audio.DeferredVoicePcmSink
import jp.nuits.echomuse.audio.EarconPlayer
import jp.nuits.echomuse.audio.WakeCuePlayer
import jp.nuits.echomuse.ui.MainActivity
import jp.nuits.muse.audio.AndroidPcm24kTrack
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import jp.nuits.muse.audio.AndroidSoundPlayer
import jp.nuits.muse.audio.PlaybackEchoGuard
import jp.nuits.muse.audio.SoundPlayer
import jp.nuits.muse.audio.soundPlayCommand
import jp.nuits.muse.ble.AndroidBlePairingServer
import jp.nuits.muse.protocol.AuthRejectionGate
import jp.nuits.muse.protocol.AvatarAssets
import jp.nuits.muse.protocol.AvatarSync
import jp.nuits.muse.protocol.CallSilenceConfig
import jp.nuits.muse.protocol.CallSilenceTimer
import jp.nuits.muse.protocol.Command
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.CommandSlots
import jp.nuits.muse.protocol.DEFAULT_OVERALL_GRACE_SEC
import jp.nuits.muse.protocol.DeviceDescription
import jp.nuits.muse.protocol.GadgetIdentity
import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.LinkOutcome
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.MuseApi
import jp.nuits.muse.protocol.MuseVmEntry
import jp.nuits.muse.protocol.EndCallResult
import jp.nuits.muse.protocol.RealtimeCall
import jp.nuits.muse.protocol.Parameter
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.SavedPairing
import jp.nuits.muse.protocol.SavedPairingState
import jp.nuits.muse.protocol.ServerHosts
import jp.nuits.muse.protocol.chat
import jp.nuits.muse.protocol.streamTts
import jp.nuits.muse.protocol.sendEndCall
import jp.nuits.muse.rtc.RealtimeVideoCall
import jp.nuits.muse.video.AndroidH264SurfaceDecoder
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import jp.nuits.echomuse.customwake.WakeEngine
import jp.nuits.echomuse.customwake.WakeProfile
import jp.nuits.echomuse.customwake.WakeSensitivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@SuppressLint("StaticFieldLeak")
object EchoMuseRuntime {
    private const val TAG = "EchoMuse"
    private const val CALL_OVERALL_GRACE_SEC = DEFAULT_OVERALL_GRACE_SEC
    private val runtimeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Unhandled background coroutine exception", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + runtimeExceptionHandler)
    private val _state = MutableStateFlow(EchoMuseUiState())
    val state: StateFlow<EchoMuseUiState> = _state.asStateFlow()
    private val _wakeLiveTelemetry = MutableStateFlow(WakeLiveTelemetry())
    val wakeLiveTelemetry: StateFlow<WakeLiveTelemetry> = _wakeLiveTelemetry.asStateFlow()
    @Volatile
    private var standardLiveTestCutoff: Int? = null
    @Volatile
    private var liveTestSuppressedUntilMs: Long = 0L
    internal val commandPermissions = CommandPermissions()

    private var appContext: Context? = null

    private fun s(resId: Int, fallback: String): String = AppStrings.get(appContext, resId, fallback)

    private fun sf(resId: Int, fallback: String, vararg args: Any): String =
        AppStrings.format(appContext, resId, fallback, *args)

    private fun mainChatNames(): Set<String> =
        setOfNotNull(appContext?.getString(R.string.chat_main), appContext?.getString(R.string.chat_main_full))

    private var store: GadgetStateStore? = null
    private var storeDir: File? = null
    private val soundPlayerLock = Any()
    private val soundInterruptions = AtomicLong()
    private val commandSlots = CommandSlots()
    private var soundPlayer: SoundPlayer? = null
    internal var soundPlayerFactory: () -> SoundPlayer = ::AndroidSoundPlayer
    private var bleServer: AndroidBlePairingServer? = null
    private var pairingCountdownJob: Job? = null
    private val nextControlSessionSeq = AtomicLong(0L)
    private data class OwnedControlSession(
        val ownerKey: String,
        val session: LinkSession,
        val seq: Long,
    )

    private fun GadgetStateStore.matchesPairing(pairingId: String): Boolean =
        loadPairing()?.pairingId == pairingId

    private fun obtainSoundPlayer(): SoundPlayer = synchronized(soundPlayerLock) {
        val current = soundPlayer
        if (current != null && current.state != SoundPlayer.State.CLOSED) {
            current
        } else {
            soundPlayerFactory().also { soundPlayer = it }
        }
    }

    internal val runtimeSoundPlayer: SoundPlayer = object : SoundPlayer {
        override val interruptions get() = soundInterruptions.get()
        override val state: SoundPlayer.State
            get() {
                if (isMediaMuted()) return SoundPlayer.State.MUTED
                return synchronized(soundPlayerLock) {
                    soundPlayer?.state?.takeIf { it != SoundPlayer.State.CLOSED } ?: SoundPlayer.State.IDLE
                }
            }

        override fun isPlayingOrInEchoTail(nowElapsedMs: Long): Boolean =
            synchronized(soundPlayerLock) {
                soundPlayer?.takeIf { it.state != SoundPlayer.State.CLOSED }
                    ?.isPlayingOrInEchoTail(nowElapsedMs) == true
            }

        override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit): Int =
            obtainSoundPlayer().play(mp3, limitMs) {
                if (isMediaMuted()) throw CommandFailure("muted", "Sound is muted")
                beforeStart()
                if (isCallActive) {
                    _state.update { if (isCallActive && !it.soundEffectActive) it.copy(soundEffectActive = true) else it }
                }
            }
    }

    internal fun shouldMuteCallMicForSound(): Boolean =
        shouldMuteCallMicForSound(nowElapsedMs = SystemClock.elapsedRealtime())

    internal fun shouldMuteCallMicForSound(
        nowElapsedMs: Long,
        player: SoundPlayer? = synchronized(soundPlayerLock) { soundPlayer },
        captureStartElapsedMs: Long = nowElapsedMs,
    ): Boolean = soundEchoGuard.overlaps(player, captureStartElapsedMs, nowElapsedMs)

    internal fun callSilenceConfigFor(
        wakeGeneration: Long?,
        naming: Boolean = false,
    ): CallSilenceConfig =
        CallSilenceConfig(
            initialTimeoutMs = when {
                naming -> NAMING_INITIAL_SILENCE_MS
                wakeGeneration != null -> WAKE_CALL_INITIAL_SILENCE_MS
                else -> MANUAL_CALL_INITIAL_SILENCE_MS
            },
        )

    private fun isMediaMuted(): Boolean {
        val audio = appContext?.getSystemService(AudioManager::class.java) ?: return false
        return audio.isStreamMute(AudioManager.STREAM_MUSIC) || audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
    }

    internal fun closeSoundPlayer(
        clearEchoTail: Boolean = false,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
    ) {
        val current = synchronized(soundPlayerLock) {
            soundInterruptions.incrementAndGet()
            val active = soundPlayer.also { soundPlayer = null }
            if (clearEchoTail) {
                soundEchoGuard.clear()
                _state.update { if (it.soundEffectActive) it.copy(soundEffectActive = false) else it }
            } else if (active?.isPlayingOrInEchoTail(nowElapsedMs) == true) {
                soundEchoGuard.isActive(busy = true, nowElapsedMs = nowElapsedMs)
            }
            active
        }
        try {
            (current as? Closeable)?.close()
        } catch (_: Exception) {
        }
    }

    private var linkLoopJob: Job? = null
    private var linkStopDeferred: CompletableDeferred<Unit>? = null
    private val activeControlLink = AtomicReference<OwnedControlSession?>(null)
    @Volatile
    private var activeLinkOwnerKey: String = ""
    @Volatile
    private var avatarSyncOwnerKey: String = ""
    private var tokenRotateJob: Job? = null

    private val callLock = Any()
    private var nextCallGen: Long = 0L
    @Volatile
    private var activeCallGen: Long = 0L
    @Volatile
    private var activeCallOwnerKey: String = ""
    private var activeCallHangupReason: String? = null
    private var activeCallJob: Job? = null
    @Volatile
    private var closingCallJob: Job? = null

    private val pendingEndCalls = PendingEndCalls(
        currentOwner = { store?.let { it.loadPairing()?.pairingId.orEmpty() } },
    )
    // Text as shown, so the warning is still recognized after a device locale change.
    @Volatile
    private var endWarningText: String = ""
    private val endCallFlushMutex = Mutex()

    private val links = LinkCoordinator(
        scope, { store }, { _state.value.linkConnected }, { isCallActive },
        ::isNetworkOnline, ::buildDeviceDescription, ::refreshCachedVmTargetForPrewarm,
    )

    private suspend fun refreshCachedVmTargetForPrewarm(ownerKey: String): LinkCoordinator.CachedVmTarget? {
        val st = store ?: return null
        val pairing = st.loadPairing()?.takeIf { it.pairingId == ownerKey } ?: return null
        val connectedVm = activeControlLink.get()?.takeIf { it.ownerKey == ownerKey }?.session?.vmId ?: return null
        val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
        var (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
        if (status == 401) {
            val (updated, _) = rotateDeviceTokenWithStatus(pairing, clearPrewarm = false)
            if (!updated || !st.matchesPairing(ownerKey)) return null
            val refreshed = st.loadPairing()?.takeIf { it.pairingId == ownerKey } ?: return null
            vms = MuseApi.fetchVmsWithStatus(refreshed.accessToken, apiRoot).first
        }
        val vm = MuseApi.requireVm(vms, connectedVm)
        return links.cacheVmTarget(ownerKey, connectedVm, vm.vmAuthToken, ServerHosts.noiseHost(pairing.noiseHost))
    }
    private const val POST_HANGUP_GUARD_MS = 1_000L
    private const val WAKE_CHIME_MUTE_MS = 190L
    private const val TURN_CHIME_MUTE_MS = 250L
    private const val END_CHIME_MUTE_MS = 470L
    private const val CUE_ECHO_TAIL_MS = 80L
    private const val SOUND_ECHO_TAIL_MS = 220L
    private const val ENROLLMENT_HANDOFF_REASON = "enrollment_handoff"
    private const val WAKE_CALL_INITIAL_SILENCE_MS = 5_000L
    private const val MANUAL_CALL_INITIAL_SILENCE_MS = 7_000L
    private const val NAMING_INITIAL_SILENCE_MS = 20_000L
    private const val NAME_SET = "name.set"
    private const val NAMING_LINK_WAIT_MS = 10_000L
    private const val NAMING_REPLY_TIMEOUT_MS = 20_000L
    private const val NAMING_SPEECH_TIMEOUT_MS = 12_000L
    private const val AVATAR_SYNC_INTERVAL_MS = 10_000L
    private const val CALL_AVATAR_SYNC_INTERVAL_MS = 2_000L

    private val soundEchoGuard = PlaybackEchoGuard(SOUND_ECHO_TAIL_MS)

    @Volatile
    private var currentCall: RealtimeCall? = null
    private var avatarSyncJob: Job? = null
    private var avatarSyncLoopJob: Job? = null
    private val h264Decoder = AndroidH264SurfaceDecoder(
        onFirstFrameRendered = { w, h ->
            Log.i(TAG, "First live H.264 character frame rendered (${w}x${h})")
            _state.update { s ->
                if (isCallActive && s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoActive = true, liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
        onVideoSizeChanged = { w, h ->
            _state.update { s ->
                if (isCallActive && s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
    )
    private val preRollBuffer = PreRollFrameBuffer()
    private val wakeCalls = WakeCallGuard()
    internal var wakeEngine: WakeEngine? = null
        private set
    @Volatile
    private var wakeCaptureRecorder: WakeCaptureRecorder? = null

    private const val WAKE_DEV_PREFS = "wake_dev"
    private const val PREF_WAKE_CAPTURE_ENABLED = "capture_enabled"
    private const val PREF_WAKE_CAPTURE_MAX_ENTRIES = "capture_max_entries"
    private const val PREF_WAKE_CAPTURE_INCLUDE_LIVE_TEST = "capture_include_live_test"
    private const val PREF_WAKE_CAPTURE_INCLUDE_STANDARD = "capture_include_standard"

    internal fun requireWakeEngine(): WakeEngine = checkNotNull(wakeEngine) { "WakeEngine not initialized" }

    private val wakeCommandController = WakeCommandController(
        engineProvider = { wakeEngine },
        standardWakeLabel = { s(R.string.wake_default, "Hey Muse") },
        defaultMemberLabel = { num -> sf(R.string.cw_member_default, "Member %1\$d", num) },
        onEnrollmentRequested = ::onWakeEnrollmentRequested,
        onMemberRemovedRetrain = { trainInBackground(it) },
        onAllMembersRemoved = {
            cancelTraining()
            clearCustomTrainedSignature()
            clearWakeCaptures()
        },
        onStandardSelected = { synchronized(trainingLock) { selectWhenTrained = false } },
    )

    private val trainingLock = Any()
    private var activeTrainingJob: Job? = null
    private var runningTrainingJob: Job? = null
    private var selectWhenTrained = false
    private var trainingPaused = false

    /** Trains in the background and keeps going when the screen that started it is closed. */
    fun trainInBackground(modelNumber: Int, select: Boolean = false) {
        val engine = wakeEngine ?: return
        val oldActive: Job?
        val previous: Job?
        val job: Job
        synchronized(trainingLock) {
            oldActive = activeTrainingJob
            previous = runningTrainingJob
            selectWhenTrained = selectWhenTrained || select
            trainingPaused = false
            _state.update { it.copy(trainingPercent = 0, trainingFailed = false) }
            job = scope.launch(start = CoroutineStart.LAZY) {
                val self = coroutineContext[Job]
                try {
                    previous?.join()
                    ensureActive()
                    synchronized(trainingLock) {
                        if (activeTrainingJob !== self) return@launch
                        _state.update { it.copy(trainingPercent = 0, trainingFailed = false) }
                    }
                    val profile = engine.store.library.profileOrNull(modelNumber) ?: run {
                        synchronized(trainingLock) { if (activeTrainingJob === self) selectWhenTrained = false }
                        return@launch
                    }
                    val level = profile.sensitivityLevel
                        .coerceIn(WakeSensitivity.MIN_LEVEL, WakeSensitivity.MAX_LEVEL)
                    val candidate = engine.trainOnDevice(modelNumber = modelNumber) { percent ->
                        if (isActive) {
                            synchronized(trainingLock) {
                                if (activeTrainingJob === self) {
                                    _state.update { it.copy(trainingPercent = percent) }
                                }
                            }
                        }
                    }
                    ensureActive()
                    if (engine.store.library.profileOrNull(modelNumber) == null) {
                        synchronized(trainingLock) { if (activeTrainingJob === self) selectWhenTrained = false }
                        return@launch
                    }
                    val cutoff = WakeSensitivity.thresholdForLevel(candidate.evaluation.recommendedThreshold, level)
                    val shouldSelect = synchronized(trainingLock) {
                        if (activeTrainingJob !== self) return@launch
                        selectWhenTrained.also { selectWhenTrained = false }
                    }
                    val updated = engine.applyTrainedCandidate(candidate, cutoff, level, select = shouldSelect)
                    markCustomProfileTrained(updated.profile(modelNumber), updated.householdSounds.size)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "Wake-word training failed: ${t.message}")
                    synchronized(trainingLock) {
                        if (activeTrainingJob === self) {
                            selectWhenTrained = false
                            _state.update { it.copy(trainingPercent = null, trainingFailed = true) }
                        }
                    }
                } finally {
                    synchronized(trainingLock) {
                        if (runningTrainingJob === self) runningTrainingJob = null
                        if (activeTrainingJob === self) {
                            activeTrainingJob = null
                            _state.update { it.copy(trainingPercent = null) }
                        }
                    }
                }
            }
            activeTrainingJob = job
            runningTrainingJob = job
        }
        oldActive?.cancel()
        previous?.cancel()
        job.start()
    }

    /** Training competes with recording for the processor, so it stops first and [resumeTraining] starts it again. */
    fun pauseTraining() {
        val toCancel = synchronized(trainingLock) {
            trainingPaused = trainingPaused || activeTrainingJob != null || _state.value.trainingPercent != null
            activeTrainingJob.also {
                activeTrainingJob = null
                _state.update { s -> s.copy(trainingPercent = null, trainingFailed = false) }
            }
        }
        toCancel?.cancel()
    }

    fun resumeTraining() {
        val shouldResume = synchronized(trainingLock) {
            trainingPaused.also { trainingPaused = false }
        }
        if (!shouldResume) return
        wakeEngine?.store?.library?.primaryCustomProfile()?.let { trainInBackground(it.number) }
    }

    /** Stops training permanently when all custom wake-word profiles are cleared or reset. */
    fun cancelTraining() {
        val (active, running) = synchronized(trainingLock) {
            selectWhenTrained = false
            trainingPaused = false
            val pair = activeTrainingJob to runningTrainingJob
            activeTrainingJob = null
            _state.update { it.copy(trainingPercent = null, trainingFailed = false) }
            pair
        }
        active?.cancel()
        running?.cancel()
    }

    internal suspend fun awaitCallClosed() {
        closingCallJob?.join()
    }

    /** Switches between "Hey Muse" and the custom wake word, training the custom one first when needed. */
    fun useCustomWake(custom: Boolean) {
        val engine = wakeEngine ?: return
        val profile = engine.store.library.primaryCustomProfile()
        when {
            !custom || profile == null -> {
                synchronized(trainingLock) { selectWhenTrained = false }
                engine.selectProfile(null)
            }
            profile.model != null -> engine.selectProfile(profile.number)
            else -> trainInBackground(profile.number, select = true)
        }
    }

    private val capture = AudioCaptureLoop(
        scope = scope,
        _state = _state,
        preRollBuffer = preRollBuffer,
        wakeCalls = wakeCalls,
        wakeEngine = ::requireWakeEngine,
        isCallActive = { isCallActive },
        canListen = { closingCallJob?.isCompleted != false && !pendingEndCalls.paused && _state.value.naming == null },
        muteCallInput = { captureStart, now ->
            shouldMuteCallMicForSound(nowElapsedMs = now, captureStartElapsedMs = captureStart)
        },
        standardLiveTestThreshold = { standardLiveTestCutoff },
        suppressLiveUntilMs = { liveTestSuppressedUntilMs },
        onLiveTelemetry = { _wakeLiveTelemetry.value = it },
        wakeCaptureRecorder = { wakeCaptureRecorder },
        onWake = { generation, captureId -> startVoiceCall(wakeGeneration = generation, wakeCaptureId = captureId) },
    ) {
        hangupCall("input_overflow")
        _state.update {
            it.copy(
                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                errorMessage = s(R.string.error_input_overflow, "Recording buffer limit exceeded while waiting for call connection"),
            )
        }
    }

    private val isCallActive: Boolean
        get() = activeCallGen != 0L

    private fun isCallGenActive(gen: Long): Boolean =
        gen != 0L && activeCallGen == gen

    private fun deviceGuide(firstMsg: String): String = """# Amazon Echo Show 5 (2nd Gen)

A bedside and desk smart display running Echo Muse on LineageOS 18.1 with a 960x480 touchscreen, dual-microphone array, speaker, and local wake-word detection.

- Supports hands-free realtime voice conversations and live captions on screen.
- Echo Muse can start realtime voice and video calls in side chats. The first text message creates the chat. Echo Muse then targets it by thread ID when starting a call. Users do not need to supply IDs. Never speak IDs.
- When asked to use a side chat for calls, check `chat.list` for local names. For an existing name use `chat.switch`. To return to main, switch to Main. Use `chat.current` to distinguish the active call from the next one.
- For a new side chat, ask for any missing local name and whether to use it for future calls. Explain that creation sends "$firstMsg" to the new chat and ask permission. If declined, stop. Only after explicit consent call `chat.create` with confirmed=true and select=true for a requested switch (select=false for creation only).
- Example request "Use a side chat called Living Room from next time" means select Living Room for future calls. If missing, follow the creation steps above. Report success only from the result. Never retry a failed creation automatically.
- Changing the destination keeps the live call in its original chat. Tell the user to end the call and say their configured wake word or tap to start the next one. The selection persists. History is not copied.
- Supports `echomuse.health` to inspect `app_version`, `sdk_version`, `custom_wake_version`, uptime, memory, and wake-word status.
- Supports `display.card` to pin or clear a short reminder or status note on the ambient clock screen.
- Supports `sound.play` to play an MP3 file stored on this VM (up to 512 KiB and 30 seconds).
- Use `audio.set_volume` for media volume and `display.set_brightness` for system brightness. Both take an integer percent (0-100).
- Use `media.play`, `media.pause`, `media.next`, `media.previous`, and `media.now_playing` for the active Android media player. Use pause for stop requests. These commands cannot launch a player.
${WakeCommandController.deviceGuideSection(s(R.string.wake_default, "Hey Muse"))}
- On permission_required, explain the requested access and ask the user to allow it and return to Echo Muse. On permission_pending, wait for the user. Do not repeat the command or claim success. The device retries once on return and displays the result locally."""

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        synchronized(this) {
            if (appContext == null) {
                appContext = ctx
                EarconPlayer.warmUp()
                WakeCuePlayer.onCuePlayback = { durationMs ->
                    soundEchoGuard.suppressFor(durationMs + CUE_ECHO_TAIL_MS)
                }
                val engine = WakeEngine(
                    context = ctx,
                    onLibraryChanged = ::refreshFamilySettings,
                )
                runCatching { engine.verifyRequiredAssets() }
                    .onFailure { Log.e(TAG, "Custom wake-word assets missing: ${it.message}") }
                wakeEngine = engine
                val devPrefs = ctx.getSharedPreferences(WAKE_DEV_PREFS, Context.MODE_PRIVATE)
                val captureConfig = WakeCaptureConfig(
                    enabled = devPrefs.getBoolean(PREF_WAKE_CAPTURE_ENABLED, false),
                    maxEntries = devPrefs.getInt(PREF_WAKE_CAPTURE_MAX_ENTRIES, WakeCaptureConfig.DEFAULT_MAX_ENTRIES),
                    includeLiveTest = devPrefs.getBoolean(PREF_WAKE_CAPTURE_INCLUDE_LIVE_TEST, false),
                    includeStandard = devPrefs.getBoolean(PREF_WAKE_CAPTURE_INCLUDE_STANDARD, false),
                )
                wakeCaptureRecorder = WakeCaptureRecorder(
                    rootDir = File(ctx.noBackupFilesDir, "wake-captures"),
                    wakeStoreFile = File(ctx.noBackupFilesDir, "family-wake.json"),
                    scope = scope,
                    initialConfig = captureConfig,
                )
                val prefs = ctx.getSharedPreferences("wake", Context.MODE_PRIVATE)
                val wakeEnabled = prefs.getBoolean("enabled", true)
                val minutes = ctx.getSharedPreferences("call", Context.MODE_PRIVATE)
                    .getInt("limitMinutes", _state.value.callLimitMinutes)
                if (engine.store.loadFailed) {
                    _state.update { it.copy(wakeDataError = true, wakeWordEnabled = false, callLimitMinutes = minutes) }
                } else {
                    _state.update { it.copy(wakeWordEnabled = wakeEnabled, callLimitMinutes = minutes) }
                    refreshFamilySettings()
                }
                val dir = File(ctx.filesDir, "musegadget")
                storeDir = dir
                store = GadgetStateStore(dir)
            }
        }
        refreshStateFromDisk()
        ensureBackgroundLoops()
    }

    internal fun onConfigurationChanged() = refreshStateFromDisk()

    fun refreshPermissions() {
        val ctx = appContext ?: return
        val hasMic = ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        _state.update { it.copy(hasMicPermission = hasMic) }
        if (hasMic) {
            capture.ensureAudioLoop()
        }
    }

    fun attachVideoSurface(surface: Surface?) {
        h264Decoder.attachSurface(surface)
        if (surface != null) {
            (currentCall as? RealtimeVideoCall)?.requestKeyframe()
        }
    }

    fun setCallLimitMinutes(minutes: Int) {
        appContext?.getSharedPreferences("call", Context.MODE_PRIVATE)
            ?.edit()?.putInt("limitMinutes", minutes)?.apply()
        _state.update { it.copy(callLimitMinutes = minutes) }
    }

    fun toggleVideoCallMode() {
        _state.update { it.copy(videoCallEnabled = !it.videoCallEnabled) }
    }

    internal fun attachStoreForTest(
        testStore: GadgetStateStore?,
        testStoreDir: File? = null,
        initialState: EchoMuseUiState? = null,
        testWakeEngine: WakeEngine? = wakeEngine,
    ) {
        closeSoundPlayer(clearEchoTail = true, nowElapsedMs = 0L)
        linkStopDeferred?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        avatarSyncJob?.cancel()
        avatarSyncJob = null
        links.clearPrewarmedVoiceLink(clearVmCache = true)
        pendingEndCalls.clear()
        activeControlLink.set(null)
        activeLinkOwnerKey = ""
        avatarSyncOwnerKey = ""
        activeCallOwnerKey = ""
        store = testStore
        storeDir = testStoreDir
        wakeEngine = testWakeEngine
        if (initialState != null) {
            _state.value = initialState
        }
    }

    fun refreshStateFromDisk() = refreshStateFromDiskInternal(null)

    internal fun refreshStateFromDiskInternal(
        onDuringDiskLoadForTest: (() -> Unit)? = null,
        onBeforeAvatarReconcileForTest: (() -> Unit)? = null,
    ) {
        val st = store ?: return
        val baseDir = storeDir
        val ident = st.loadOrCreateIdentity()
        val token = try { st.loadSdkToken() } catch (_: Exception) { null }
        val initialPairing = st.loadPairing()
        onBeforeAvatarReconcileForTest?.invoke()
        val (reconciledOwner, cachedAvatar) = if (baseDir != null) {
            AvatarSync.reconcileAndLoadCache(baseDir) {
                st.loadPairing()?.pairingId ?: ""
            }
        } else {
            (st.loadPairing()?.pairingId ?: "") to AvatarAssets()
        }
        val pairing = if ((initialPairing?.pairingId ?: "") == reconciledOwner) {
            initialPairing
        } else {
            st.loadPairing()
        }
        val ownerKey = pairing?.pairingId ?: ""
        val effectiveCachedAvatar = if (cachedAvatar.ownerKey == ownerKey) cachedAvatar else AvatarAssets()
        val hasMic = appContext?.let {
            it.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        } ?: _state.value.hasMicPermission
        val masked = if (!token.isNullOrBlank() && token.length >= 16) {
            "${token.take(9)}••••${token.takeLast(4)}"
        } else {
            ""
        }
        onDuringDiskLoadForTest?.invoke()

        _state.update { prev ->
            if ((st.loadPairing()?.pairingId ?: "") != ownerKey) {
                return@update prev
            }
            val sameOwner = ownerKey.isNotEmpty() && prev.pairedOwnerKey == ownerKey
            val hasLiveSession = ownerKey.isNotEmpty() && hasLiveControlSession(ownerKey)
            val effectiveConnected = sameOwner && hasLiveSession && prev.linkConnected
            val effectiveName = if (sameOwner) prev.museName else "Muse"
            prev.copy(
                initialized = true,
                hasMicPermission = hasMic,
                bleName = ident.bleName,
                nodeId = ident.nodeId,
                hasSdkToken = !token.isNullOrBlank(),
                sdkTokenFingerprint = if (token.isNullOrBlank()) {
                    s(R.string.token_not_set, "Not set")
                } else {
                    GadgetStateStore.sdkTokenFingerprint(token)
                },
                sdkTokenMasked = masked,
                isPaired = pairing != null,
                needsPairingRepair = pairing == null && st.hasUnreadablePairing(),
                pairedOwnerKey = ownerKey,
                chats = if (sameOwner) prev.chats else ChatTargets.load(baseDir, ownerKey, mainChatNames()),
                pairedUsername = pairing?.username ?: "",
                museName = effectiveName,
                linkConnected = effectiveConnected,
                suspendedVmId = if (sameOwner) prev.suspendedVmId else null,
                avatarAssets = if (!sameOwner) {
                    effectiveCachedAvatar
                } else if (prev.avatarAssets.ownerKey == ownerKey && prev.avatarAssets.hasAnyMedia) {
                    prev.avatarAssets
                } else if (effectiveCachedAvatar.hasAnyMedia) {
                    effectiveCachedAvatar
                } else {
                    prev.avatarAssets
                },
                pinnedNotice = if (sameOwner) prev.pinnedNotice else "",
                transcriptText = if (sameOwner) prev.transcriptText else "",
                transcriptUserParts = if (sameOwner) prev.transcriptUserParts else emptyList(),
                linkStatusText = if (pairing == null) {
                    s(R.string.status_unpaired, "Unpaired")
                } else if (effectiveConnected) {
                    sf(R.string.status_connected, "%1\$s connected", effectiveName)
                } else {
                    sf(R.string.status_waiting_connection, "%1\$s waiting to connect", effectiveName)
                },
                errorSeverity = if (pairing != null && prev.errorSeverity == ErrorSeverity.AUTH_REQUIRED) ErrorSeverity.NONE else prev.errorSeverity,
                errorMessage = if (pairing != null && prev.errorSeverity == ErrorSeverity.AUTH_REQUIRED) "" else prev.errorMessage,
            )
        }
    }

    fun setSdkToken(rawToken: String): Result<Unit> {
        val st = store ?: return Result.failure(IllegalStateException("Not initialized"))
        return try {
            st.saveSdkToken(rawToken)
            refreshStateFromDisk()
            _state.update {
                it.copy(
                    setupOverrideStep = if (!it.isPaired) 2 else it.setupOverrideStep,
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun openSetupStep(step: Int?) {
        _state.update { it.copy(setupOverrideStep = step) }
        if (step == null && _state.value.pairingWindowOpen) {
            stopBlePairing()
        }
    }

    fun setWakeWordEnabled(enabled: Boolean) {
        if (_state.value.wakeDataError) return
        appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)
            ?.edit()?.putBoolean("enabled", enabled)?.apply()
        if (enabled) pendingEndCalls.resumeListening()
        val stop = synchronized(callLock) {
            _state.update {
                it.copy(
                    wakeWordEnabled = enabled,
                    wakeTuning = false,
                    wakeTest = null,
                    wakeTestSettling = false,
                ).clearEndWarning()
            }
            if (enabled) {
                wakeCalls.reset()
                null
            } else wakeCalls.disable(activeCallGen)
        }
        if (stop != null) hangupCall(expectedCall = stop)
    }

    fun beginWakeTuning(allowWhenDisabled: Boolean = false): Boolean = synchronized(callLock) {
        val state = _state.value
        if (isCallActive ||
            (!allowWhenDisabled && !state.wakeWordEnabled && !state.wakeDataError) ||
            state.effectiveStage != ScreenStage.STANDBY
        ) {
            return false
        }
        _state.update {
            it.copy(
                wakeTuning = true,
                wakeTest = null,
                wakeTestSettling = false,
                wakeListeningActive = false,
            )
        }
        wakeCalls.reset()
        true
    }

    fun startStandardLiveTest(thresholdPercent: Int) {
        val clamped = thresholdPercent.coerceIn(WakeTest.MIN_THRESHOLD, WakeTest.MAX_THRESHOLD)
        _wakeLiveTelemetry.value = WakeLiveTelemetry()
        standardLiveTestCutoff = clamped
        suppressLiveTestFor(220L)
    }

    fun updateStandardLiveTestThreshold(thresholdPercent: Int) {
        val clamped = thresholdPercent.coerceIn(WakeTest.MIN_THRESHOLD, WakeTest.MAX_THRESHOLD)
        if (standardLiveTestCutoff != null) {
            standardLiveTestCutoff = clamped
        }
        suppressLiveTestFor(220L)
    }

    fun stopStandardLiveTest() {
        standardLiveTestCutoff = null
        _wakeLiveTelemetry.value = WakeLiveTelemetry()
    }

    fun suppressLiveTestFor(durationMs: Long) {
        val until = SystemClock.elapsedRealtime() + durationMs.coerceAtLeast(0L)
        if (until > liveTestSuppressedUntilMs) {
            liveTestSuppressedUntilMs = until
        }
    }

    fun getStandardWakeThreshold(): Int =
        (appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)
            ?.getInt("threshold", WakeTest.DEFAULT) ?: _state.value.wakeThreshold)
            .coerceIn(WakeTest.MIN_THRESHOLD, WakeTest.MAX_THRESHOLD)

    fun setStandardWakeThreshold(threshold: Int) {
        val clamped = threshold.coerceIn(WakeTest.MIN_THRESHOLD, WakeTest.MAX_THRESHOLD)
        appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)
            ?.edit()?.putInt("threshold", clamped)?.apply()
        val lib = wakeEngine?.takeIf { !it.store.loadFailed }?.store?.library
        if (lib?.active == null) {
            _state.update { it.copy(wakeThreshold = clamped) }
        }
    }

    private fun trainingSignature(profile: WakeProfile, householdCount: Int): String =
        "${profile.number}|${profile.speakers.joinToString(",") { "${it.number}:${it.clips.size}:${it.talkClips.size}" }}|${profile.similarPhrases.size}|$householdCount"

    fun markCustomProfileTrained(profile: WakeProfile, householdCount: Int) {
        val sig = trainingSignature(profile, householdCount)
        appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)
            ?.edit()?.putString("custom_trained_sig", sig)?.apply()
    }

    fun clearCustomTrainedSignature() {
        appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)
            ?.edit()?.remove("custom_trained_sig")?.apply()
    }

    fun clearWakeCaptures() {
        wakeCaptureRecorder?.clearAll()
    }

    internal fun configureWakeCapture(
        enabled: Boolean? = null,
        maxEntries: Int? = null,
        includeLiveTest: Boolean? = null,
        includeStandard: Boolean? = null,
        clear: Boolean = false,
    ): WakeCaptureStats? {
        val recorder = wakeCaptureRecorder ?: return null
        val current = recorder.config
        val next = WakeCaptureConfig(
            enabled = enabled ?: current.enabled,
            maxEntries = maxEntries ?: current.maxEntries,
            includeLiveTest = includeLiveTest ?: current.includeLiveTest,
            includeStandard = includeStandard ?: current.includeStandard,
        ).normalized()
        val applied = recorder.updateConfig(next)
        appContext?.getSharedPreferences(WAKE_DEV_PREFS, Context.MODE_PRIVATE)
            ?.edit()
            ?.putBoolean(PREF_WAKE_CAPTURE_ENABLED, applied.enabled)
            ?.putInt(PREF_WAKE_CAPTURE_MAX_ENTRIES, applied.maxEntries)
            ?.putBoolean(PREF_WAKE_CAPTURE_INCLUDE_LIVE_TEST, applied.includeLiveTest)
            ?.putBoolean(PREF_WAKE_CAPTURE_INCLUDE_STANDARD, applied.includeStandard)
            ?.apply()
        if (clear) {
            recorder.clearAllBlocking()
        }
        return recorder.stats()
    }

    internal fun wakeCaptureSummary(): String? = wakeCaptureRecorder?.stats()?.formatSummary()

    internal fun retrainCustomWake(): Pair<Boolean, String> {
        val engine = wakeEngine ?: return false to "ERROR: wake engine unavailable"
        if (engine.store.loadFailed) return false to "ERROR: wake data unreadable"
        val lib = engine.store.library
        val profile = lib.primaryCustomProfile() ?: return false to "ERROR: no custom wake profile"
        if (!lib.canTrain(profile)) return false to "ERROR: not enough training clips"
        trainInBackground(profile.number, select = lib.activeNumber == profile.number)
        return true to "OK: retraining model=${profile.number} speakers=${profile.speakers.size}"
    }

    fun isCustomProfileDirty(profile: WakeProfile, householdCount: Int): Boolean {
        if (profile.model == null) return true
        val prefs = appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE) ?: return false
        val currentSig = trainingSignature(profile, householdCount)
        val savedSig = prefs.getString("custom_trained_sig", null)
        if (savedSig == null) {
            // Existing pre-upgrade trained profile starts clean.
            prefs.edit().putString("custom_trained_sig", currentSig).apply()
            return false
        }
        return savedSig != currentSig
    }

    fun startWakeTest(threshold: Int, kind: WakeTest.Kind = WakeTest.Kind.STANDARD) {
        val clamped = if (kind == WakeTest.Kind.STANDARD) {
            threshold.coerceIn(WakeTest.MIN_THRESHOLD, WakeTest.MAX_THRESHOLD)
        } else {
            threshold.coerceIn(5, 99)
        }
        val request = WakeTest(
            threshold = clamped,
            startedAtElapsedMs = SystemClock.elapsedRealtime(),
            kind = kind,
        )
        synchronized(callLock) {
            if (!_state.value.wakeTuning || _state.value.wakeTest?.running == true) return
            _state.update {
                it.copy(wakeTest = request, wakeTestSettling = true)
            }
        }
        // A stalled or unavailable microphone must not leave the screen waiting forever.
        scope.launch {
            delay(6000L)
            _state.update { it.finishWakeTest(request, request.copy(running = false, failed = true)) }
        }
    }

    fun endWakeTuning(threshold: Int? = null) {
        val clamped = threshold?.coerceIn(WakeTest.MIN_THRESHOLD, WakeTest.MAX_THRESHOLD)
        standardLiveTestCutoff = null
        _wakeLiveTelemetry.value = WakeLiveTelemetry()
        synchronized(callLock) {
            if (!_state.value.wakeTuning) return
            if (clamped != null) {
                appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)
                    ?.edit()?.putInt("threshold", clamped)?.apply()
            }
            _state.update {
                it.copy(
                    wakeTuning = false,
                    wakeTest = null,
                    wakeTestSettling = false,
                    wakeThreshold = clamped ?: it.wakeThreshold,
                )
            }
            wakeCalls.reset()
        }
    }

    internal fun refreshFamilySettings() {
        val engine = wakeEngine ?: return
        if (engine.store.loadFailed) return
        val library = engine.store.library
        val active = library.active
        val std = s(R.string.wake_default, "Hey Muse")
        val label = active?.let { library.modelLabel(it.number, std) }
        val cutoff = active?.threshold ?:
            (appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)
                ?.getInt("threshold", WakeTest.DEFAULT) ?: WakeTest.DEFAULT)
                .coerceIn(WakeTest.MIN_THRESHOLD, WakeTest.MAX_THRESHOLD)
        synchronized(callLock) {
            _state.update {
                it.copy(
                    customWakeName = label,
                    customWakeSensitivityLevel = active?.sensitivityLevel,
                    wakeThreshold = cutoff,
                    wakeWordEnabled = it.wakeWordEnabled || it.wakeDataError,
                    wakeDataError = false,
                )
            }
            wakeCalls.reset()
        }
    }

    private var enrollmentHangupJob: Job? = null

    private fun onWakeEnrollmentRequested(request: WakeEnrollmentRequest) {
        _state.update { it.copy(pendingWakeEnrollment = request) }
        hangUpAfterClosingSentence()
    }

    private fun hangUpAfterClosingSentence() {
        enrollmentHangupJob?.cancel()
        val callGenToEnd = synchronized(callLock) { activeCallGen }
        if (callGenToEnd == 0L) return
        enrollmentHangupJob = scope.launch {
            // Give Muse a brief window to finish speaking its closing sentence, then hang up cleanly.
            var sawSpeaking = _state.value.callPhase == CallPhase.SPEAKING
            val deadline = SystemClock.elapsedRealtime() + 9_500L
            val minWait = SystemClock.elapsedRealtime() + 1_200L
            while (isCallGenActive(callGenToEnd) && SystemClock.elapsedRealtime() < deadline) {
                val phase = _state.value.callPhase
                if (phase == CallPhase.SPEAKING) sawSpeaking = true
                if (sawSpeaking && phase == CallPhase.LISTENING && SystemClock.elapsedRealtime() >= minWait) {
                    delay(450L)
                    break
                }
                delay(150L)
            }
            if (isCallGenActive(callGenToEnd)) {
                hangupCall(reason = ENROLLMENT_HANDOFF_REASON, expectedCall = callGenToEnd)
            }
        }
    }

    private val nextNamingId = AtomicLong(0L)
    private var namingJob: Job? = null

    /** Muse asks for a name in the selected chat, then sets it with `name.set` from the spoken answer. */
    fun startNaming(kind: NamingKind, subject: String = "", speaker: Int? = null, startsOver: Boolean = false) {
        val previous = namingJob
        previous?.cancel()
        if (_state.value.naming != null) endNamingCall()
        val naming = Naming(kind, subject, speaker, startsOver, id = nextNamingId.incrementAndGet())
        _state.update { it.copy(naming = naming, errorSeverity = ErrorSeverity.NONE, errorMessage = "") }
        namingJob = scope.launch {
            previous?.join()
            runNaming(naming)
        }
    }

    fun stopNaming() {
        if (_state.value.naming == null) return
        namingJob?.cancel()
        endNamingCall()
        _state.update { it.copy(naming = null) }
    }

    private fun endNamingCall() {
        if (isCallActive) hangupCall("naming_closed") else closeSoundPlayer()
    }

    private fun updateNaming(id: Long, change: (Naming) -> Naming) =
        _state.update { s -> if (s.naming?.id == id) s.copy(naming = change(s.naming)) else s }

    private suspend fun runNaming(naming: Naming) {
        fun step(step: NamingStep) = updateNaming(naming.id) { it.copy(step = step) }
        // Muse must not ask while the answer cannot be heard.
        state.first { !it.hardwareMicMuted }
        withTimeoutOrNull(NAMING_LINK_WAIT_MS) { state.first { it.canTalkWithMuse } }
        closingCallJob?.join()
        val session = activeControlLink.get()?.session?.takeIf { it.isReadyAndOpen && _state.value.canTalkWithMuse }
        val chats = _state.value.chats
        if (session == null || chats == null) return step(NamingStep.OFFLINE)
        val question = when (naming.kind) {
            NamingKind.ADD_VOICE -> s(R.string.naming_question_add, "Whose voice are we adding?")
            NamingKind.RENAME_VOICE -> sf(R.string.naming_question_rename, "What should I call \"%1\$s\" from now on?", naming.subject)
            NamingKind.NEW_CHAT -> s(R.string.naming_question_chat, "What should the new chat be called?")
        }
        val startedAt = SystemClock.elapsedRealtime()
        val speech = try {
            val reply = session.chat(
                message = Naming.prompt(naming.kind, question, naming.subject),
                sessionId = chats.threadId,
                voice = true,
                timeoutMs = NAMING_REPLY_TIMEOUT_MS,
            ).last()
            val mp3 = java.io.ByteArrayOutputStream()
            withTimeout(NAMING_SPEECH_TIMEOUT_MS) { session.streamTts(reply.messageId) { mp3.write(it) } }
            mp3.toByteArray()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Muse could not ask for the name: ${e.javaClass.simpleName}")
            return step(NamingStep.OFFLINE)
        }
        Log.i(TAG, "Name question ready in ${SystemClock.elapsedRealtime() - startedAt}ms")
        step(NamingStep.ASKING)
        // The question is also on the screen, so a muted speaker does not stop the conversation.
        try {
            runtimeSoundPlayer.play(speech, limitMs = 30_000) {}
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Name question was not played: ${e.message}")
        }
        currentCoroutineContext().ensureActive()
        // Connect while the question plays. The microphone stays muted until it has finished.
        if (!startVoiceCall(naming = true)) return step(NamingStep.OFFLINE)
        val connected = state.first { it.callPhase != CallPhase.CONNECTING && it.callPhase != CallPhase.WAKING_VM }
            .callPhase != CallPhase.IDLE
        val ended = state.first { it.callPhase == CallPhase.IDLE }
        val failed = !connected || ended.errorSeverity != ErrorSeverity.NONE
        _state.update { s ->
            if (s.naming?.id != naming.id) s else s.copy(
                naming = if (s.naming.step == NamingStep.DECIDED) s.naming
                else s.naming.copy(step = if (failed) NamingStep.OFFLINE else NamingStep.NO_NAME),
                errorSeverity = if (s.showsEndWarning()) s.errorSeverity else ErrorSeverity.NONE,
                errorMessage = if (s.showsEndWarning()) s.errorMessage else "",
            )
        }
    }

    private fun setNameFromMuse(params: JSONObject, ownerKey: String?): JSONObject {
        if (ownerKey == null || store?.matchesPairing(ownerKey) != true) throw CommandFailure("unpaired", "unpaired")
        val naming = _state.value.naming?.takeIf { it.step == NamingStep.ASKING }
            ?: throw CommandFailure("not_asked", "Echo Muse is not asking for a name now")
        val raw = params.opt("name") as? String ?: throw CommandFailure("invalid_params", "name must be a string")
        val profile = wakeEngine?.takeIf { !it.store.loadFailed }?.store?.library?.primaryCustomProfile()
        val taken = when (naming.kind) {
            NamingKind.NEW_CHAT -> _state.value.chats?.threads?.keys.orEmpty() + mainChatNames() +
                ChatTargets.RESERVED_MAIN_NAMES
            else -> if (naming.startsOver) emptyList() else profile?.speakers.orEmpty()
                .filter { it.number != naming.speaker }.map { it.alias }
        }
        val name = try {
            Naming.check(raw, taken)
        } catch (e: CommandFailure) {
            if (e.code == "duplicate_name") updateNaming(naming.id) { it.copy(duplicate = Naming.clean(raw)) }
            throw e
        }
        if (naming.kind == NamingKind.RENAME_VOICE) {
            val engine = requireWakeEngine()
            engine.renameSpeaker(requireNotNull(profile).number, requireNotNull(naming.speaker), name)
        }
        updateNaming(naming.id) { it.copy(step = NamingStep.DECIDED, name = name) }
        hangUpAfterClosingSentence()
        return JSONObject().put("ok", true).put("name", name)
            .put("next_step", "Say one short closing sentence, then stop speaking.")
    }

    fun consumePendingWakeEnrollment(id: Long): WakeEnrollmentRequest? {
        var consumed: WakeEnrollmentRequest? = null
        _state.update { s ->
            if (s.pendingWakeEnrollment?.id == id) {
                consumed = s.pendingWakeEnrollment
                s.copy(pendingWakeEnrollment = null)
            } else {
                s
            }
        }
        return consumed
    }

    internal fun clearFamilyTest() {
        standardLiveTestCutoff = null
        _wakeLiveTelemetry.value = WakeLiveTelemetry()
        wakeEngine?.clearActiveSessionState()
        clearWakeMeasurement()
        wakeCalls.reset()
    }

    internal fun clearWakeMeasurement() {
        _state.update { it.copy(wakeTest = null, wakeTestSettling = false) }
    }

    fun toggleNightDim() {
        _state.update { it.copy(nightDimEnabled = !it.nightDimEnabled) }
    }

    fun startBlePairing(timeoutSec: Int = 600, force: Boolean = false) {
        val ctx = appContext ?: return
        val st = store ?: return
        stopBlePairing()

        val server = AndroidBlePairingServer(
            context = ctx,
            store = st,
            onStatusUpdate = { msg ->
                _state.update { it.copy(pairingStatusText = msg) }
            },
            onProvisionCommitted = {
                handleProvisionCommitted()
            },
            onPairedSuccess = { saved ->
                handlePairingCompleted(expectedOwnerKey = saved.pairingId)
            },
            onClosed = ::handleBleServerClosed,
        )
        try {
            val ident: GadgetIdentity = server.start(timeoutSec, force = force)
            bleServer = server
            _state.update {
                it.copy(
                    bleName = ident.bleName,
                    pairingWindowOpen = true,
                    pairingRemainingSec = timeoutSec,
                    pairingStatusText = s(R.string.ble_starting, "Starting BLE advertising…"),
                )
            }
            pairingCountdownJob?.cancel()
            pairingCountdownJob = scope.launch {
                var rem = timeoutSec
                while (rem > 0 && isActive && _state.value.pairingWindowOpen) {
                    delay(1000L)
                    rem -= 1
                    _state.update { s -> if (s.pairingWindowOpen) s.copy(pairingRemainingSec = rem) else s }
                }
            }
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    pairingWindowOpen = false,
                    pairingStatusText = sf(R.string.ble_start_error, "BLE start error: %1\$s", e.message ?: e.javaClass.simpleName),
                )
            }
        }
    }

    internal fun handleBleServerClosed(reason: String) {
        pairingCountdownJob?.cancel()
        _state.update {
            it.copy(
                pairingWindowOpen = false,
                pairingRemainingSec = 0,
                pairingStatusText = if (reason.isNotEmpty()) reason else it.pairingStatusText,
            )
        }
    }

    fun stopBlePairing() {
        pairingCountdownJob?.cancel()
        bleServer?.stop()
        bleServer = null
        _state.update { it.copy(pairingWindowOpen = false, pairingRemainingSec = 0) }
    }

    internal fun pendingEndCallsFor(ownerKey: String, vmId: String) = pendingEndCalls.snapshot(ownerKey, vmId)

    private fun evictStaleOwnerResources(newOwnerKey: String) {
        pendingEndCalls.retainOwner(newOwnerKey)
        if (newOwnerKey.isEmpty() || (activeLinkOwnerKey.isNotEmpty() && activeLinkOwnerKey != newOwnerKey)) {
            closeSoundPlayer()
        }
        if (newOwnerKey.isEmpty() || (avatarSyncOwnerKey.isNotEmpty() && avatarSyncOwnerKey != newOwnerKey)) {
            avatarSyncJob?.cancel()
            avatarSyncJob = null
            avatarSyncOwnerKey = ""
        }
        if (isCallActive && activeCallOwnerKey != newOwnerKey) {
            hangupCall("owner_switched")
        }
        val liveOwner = store?.loadPairing()?.pairingId ?: newOwnerKey
        val cachedOwner = links.cachedVmTarget?.ownerKey
        val prewarmOwner = links.owner
        if (liveOwner.isEmpty() ||
            (cachedOwner != null && cachedOwner != liveOwner) ||
            (prewarmOwner != null && prewarmOwner != liveOwner)
        ) {
            links.clearPrewarmedVoiceLink(clearVmCache = true)
        }
    }

    private fun hasLiveControlSession(ownerKey: String? = null): Boolean {
        val cur = activeControlLink.get() ?: return false
        if (!cur.session.isReadyAndOpen) {
            activeControlLink.compareAndSet(cur, null)
            return false
        }
        return ownerKey == null || cur.ownerKey == ownerKey
    }

    internal fun handleProvisionCommitted() {
        val ownerKey = store?.loadPairing()?.pairingId ?: return
        evictStaleOwnerResources(ownerKey)
        activeControlLink.updateAndGet { cur ->
            val liveOwner = store?.loadPairing()?.pairingId ?: ""
            if (liveOwner.isNotEmpty() && cur?.ownerKey == liveOwner && cur.session.isReadyAndOpen) cur else null
        }
        refreshStateFromDisk()
        if (store?.matchesPairing(ownerKey) != true) return
        val alreadyConnected = hasLiveControlSession(ownerKey)
        if (!alreadyConnected && (activeLinkOwnerKey != ownerKey || linkLoopJob?.isActive != true)) {
            restartLinkLoop(forOwnerKey = ownerKey, clearVmCache = links.cachedVmTarget?.ownerKey != ownerKey)
        }
    }

    internal fun handlePairingCompleted(
        expectedOwnerKey: String? = null,
        onDuringDiskLoadForTest: (() -> Unit)? = null,
    ) {
        val st = store
        val current = st?.loadPairing() ?: return
        val ownerKey = current.pairingId
        if (ownerKey.isEmpty() || (expectedOwnerKey != null && expectedOwnerKey != ownerKey)) return
        evictStaleOwnerResources(ownerKey)
        activeControlLink.updateAndGet { cur ->
            val liveOwner = st.loadPairing()?.pairingId ?: ""
            if (liveOwner.isNotEmpty() && cur?.ownerKey == liveOwner && cur.session.isReadyAndOpen) cur else null
        }
        refreshStateFromDiskInternal(onDuringDiskLoadForTest)
        if (!st.matchesPairing(ownerKey)) return
        _state.update { prev ->
            if (!prev.isPaired || prev.pairedOwnerKey != ownerKey || !st.matchesPairing(ownerKey)) {
                prev
            } else {
                prev.copy(
                    pairingWindowOpen = false,
                    pairingRemainingSec = 0,
                    setupOverrideStep = 3,
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
        }
        if (!st.matchesPairing(ownerKey)) return
        val alreadyConnected = hasLiveControlSession(ownerKey)
        if (!alreadyConnected && (activeLinkOwnerKey != ownerKey || linkLoopJob?.isActive != true)) {
            restartLinkLoop(forOwnerKey = ownerKey, clearVmCache = links.cachedVmTarget?.ownerKey != ownerKey)
        }
    }

    fun reconnectNow() {
        _state.update { it.copy(errorSeverity = ErrorSeverity.NONE, errorMessage = "") }
        restartLinkLoop()
    }

    fun applyUiPreview(mode: String) {
        when (mode) {
            "standby" -> {
                hangupCall("ui_preview")
                _state.update {
                    it.copy(
                        hasSdkToken = true,
                        isPaired = true,
                        linkConnected = true,
                        linkStatusText = sf(R.string.status_connected, "%1\$s connected", "Muse"),
                        wakeWordEnabled = true,
                        callPhase = CallPhase.IDLE,
                        hangupSeconds = 0,
                        setupOverrideStep = null,
                        errorSeverity = ErrorSeverity.NONE,
                    )
                }
            }
            "speaking" -> _state.update {
                it.copy(
                    callPhase = CallPhase.SPEAKING,
                    transcriptText = s(R.string.preview_transcript, "Good morning. It's sunny today with a high of 14°C. You have a design review scheduled at 10:00 AM. Are there any notes or items you'd like to prepare?"),
                    transcriptUserParts = emptyList(),
                )
            }
            "listening" -> _state.update {
                it.copy(
                    callPhase = CallPhase.LISTENING,
                    transcriptText = "",
                    transcriptUserParts = emptyList(),
                    micRms = 1100,
                )
            }
            "reset" -> {
                hangupCall("ui_preview")
                _state.update {
                    it.copy(
                        callPhase = CallPhase.IDLE,
                        hangupSeconds = 0,
                        transcriptText = "",
                        transcriptUserParts = emptyList(),
                        setupOverrideStep = null,
                        errorSeverity = ErrorSeverity.NONE,
                        errorMessage = "",
                    )
                }
                refreshStateFromDisk()
            }
        }
    }

    fun startVoiceCall(
        threadId: String? = null,
        wakeGeneration: Long? = null,
        naming: Boolean = false,
        wakeCaptureId: String? = null,
    ): Boolean {
        fun failStart(): Boolean {
            wakeCaptureId?.let { wakeCaptureRecorder?.recordCallOutcome(it, started = false, endReason = "not_started") }
            return false
        }
        if (threadId != null && threadId.isBlank()) return failStart()
        if (_state.value.suspendedVmId != null) return failStart()
        if (!naming && _state.value.naming != null) return failStart()
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!naming && nowElapsed < _state.value.postHangupGuardUntilElapsedMs) {
            return failStart()
        }
        val st = store ?: return failStart()
        val pairing = st.loadPairing()
        if (pairing == null) {
            _state.update { it.copy(setupOverrideStep = if (it.hasSdkToken) 2 else 1) }
            return failStart()
        }
        if (!_state.value.hasMicPermission) {
            _state.update {
                it.copy(
                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                    errorMessage = s(R.string.error_mic_permission, "Microphone permission is not granted"),
                )
            }
            return failStart()
        }

        // Capture once, before any connection work. Changes while dialing apply to the next call.
        val state = _state.value
        if (state.pairedOwnerKey != pairing.pairingId) return failStart()
        val chats = state.chats
        if (threadId == null && chats == null) {
            _state.update { it.copy(errorMessage = s(R.string.error_cannot_load_chats, "Cannot start call because chat destinations could not be loaded")) }
            return failStart()
        }
        val destination = threadId ?: chats?.threadId
        val callGen: Long
        synchronized(callLock) {
            if ((_state.value.wakeTuning && !naming) || activeCallGen != 0L || closingCallJob?.isCompleted == false) {
                return failStart()
            }
            if (!naming && SystemClock.elapsedRealtime() < _state.value.postHangupGuardUntilElapsedMs) {
                return failStart()
            }
            callGen = ++nextCallGen
            if (!wakeCalls.register(callGen, wakeGeneration, _state.value.wakeWordEnabled)) return failStart()
            // Arm capture before exposing the call so a concurrent disable cannot be undone.
            preRollBuffer.startCapture(
                includePreRoll = false,
                muteUntilElapsedMs = SystemClock.elapsedRealtime() + if (naming) 0L else WAKE_CHIME_MUTE_MS,
            )
            wakeCalls.reset()
            activeCallGen = callGen
            activeCallOwnerKey = pairing.pairingId
            activeCallHangupReason = null
        }

        // Muse is still reading out the question when a naming call starts.
        if (!naming) closeSoundPlayer()

        if (!isCallGenActive(callGen)) return failStart()
        CallDiagnostics.record("call", if (naming) "naming" else if (wakeGeneration != null) "wake" else "manual")
        if (!naming) {
            EarconPlayer.playWakeChime { durationMs ->
                if (isCallGenActive(callGen)) {
                    preRollBuffer.muteUntil(SystemClock.elapsedRealtime() + durationMs + CUE_ECHO_TAIL_MS)
                }
            }
        }

        enrollmentHangupJob?.cancel()
        enrollmentHangupJob = null
        _state.update { s ->
            if (isCallGenActive(callGen)) {
                s.copy(
                    callPhase = CallPhase.CONNECTING,
                    activeChatName = if (threadId != null) s(R.string.chat_temporary, "Temporary") else requireNotNull(chats).selected,
                    pendingWakeEnrollment = null,
                    hangupSeconds = 0,
                    transcriptText = "",
                    transcriptUserParts = emptyList(),
                    liveVideoActive = false,
                    videoTransport = "",
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            } else s
        }
        if (!naming) {
            scope.launch { wakeDisplayAndBringToFront() }
        }

        val timeoutSec = _state.value.callLimitMinutes * 60.0
        val wakeLockMs = ((timeoutSec + CALL_OVERALL_GRACE_SEC + 10.0) * 1000).toLong()
        val launchedJob = scope.launch {
            val callStartMs = SystemClock.elapsedRealtime()
            val pm = appContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wakeLockGuard = Any()
            var wakeLocksReleased = false
            var wl: PowerManager.WakeLock? = null
            var screenWl: PowerManager.WakeLock? = null
            if (pm != null) {
                launch {
                    val partial = runCatching {
                        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "echomuse:voicecall").apply {
                            acquire(wakeLockMs)
                        }
                    }.getOrNull()
                    @Suppress("DEPRECATION")
                    val screen = runCatching {
                        pm.newWakeLock(
                            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                                PowerManager.ON_AFTER_RELEASE,
                            "echomuse:callscreen",
                        ).apply {
                            acquire(wakeLockMs)
                        }
                    }.getOrNull()
                    val releaseNow = synchronized(wakeLockGuard) {
                        if (wakeLocksReleased) {
                            true
                        } else {
                            wl = partial
                            screenWl = screen
                            false
                        }
                    }
                    if (releaseNow) {
                        runCatching { if (screen?.isHeld == true) screen.release() }
                        runCatching { if (partial?.isHeld == true) partial.release() }
                    }
                }
            }
            var track: Closeable? = null
            var voiceLinkStop: CompletableDeferred<Unit>? = null
            var callEndReason: String? = null
            try {
                val ownerKey = pairing.pairingId
                val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                flushPendingEndCalls(ownerKey)

                fun connectedVmId() = activeControlLink.get()?.takeIf { it.ownerKey == ownerKey }?.session?.vmId

                suspend fun openFreshVoiceSession(allowCache: Boolean): Pair<LinkSession, CompletableDeferred<Unit>>? {
                    if (!isCallGenActive(callGen)) return null
                    val connectedVm = connectedVmId()
                    val cached = if (allowCache) links.cachedTarget(ownerKey, connectedVm) else null
                    var target = cached ?: run {
                        var (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                        if (!isCallGenActive(callGen)) return null
                        if (status == 401) {
                            val (updated, _) = rotateDeviceTokenWithStatus(pairing)
                            if (!isCallGenActive(callGen) || !st.matchesPairing(ownerKey)) return null
                            if (!updated) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen)) s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = s(R.string.error_token_refresh_failed, "Could not refresh token. Please try again shortly."),
                                    ) else s
                                }
                                return null
                            }
                            val refreshed = st.loadPairing()?.takeIf { it.pairingId == ownerKey } ?: return null
                            val retry = MuseApi.fetchVmsWithStatus(refreshed.accessToken, apiRoot)
                            vms = retry.first
                            status = retry.second
                        }
                        if (!isCallGenActive(callGen)) return null
                        if (vms.isEmpty()) {
                            _state.update { s ->
                                if (isCallGenActive(callGen)) {
                                    s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = if (isNetworkOnline()) {
                                            sf(
                                                R.string.error_fetch_vms_failed,
                                                "Could not fetch Muse VMs (HTTP %1\$s)",
                                                status ?: s(R.string.error_connection_failed_short, "connection failed"),
                                            )
                                        } else {
                                            s(R.string.error_wifi_disconnected, "Wi-Fi is disconnected")
                                        },
                                    )
                                } else s
                            }
                            return null
                        }
                        val targetVm: MuseVmEntry = if (connectedVm != null) MuseApi.requireVm(vms, connectedVm)
                            else requireNotNull(MuseApi.selectVm(vms, pairing.preferredVmId))
                        val targetVmId = MuseApi.vmSessionId(targetVm)
                        if (targetVmId.isEmpty()) {
                            _state.update { s ->
                                if (isCallGenActive(callGen)) {
                                    s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = s(R.string.error_vm_id_unresolved, "Could not resolve target Muse VM ID"),
                                    )
                                } else s
                            }
                            return null
                        }
                        links.cacheVmTarget(ownerKey, targetVmId, targetVm.vmAuthToken, ServerHosts.noiseHost(pairing.noiseHost))
                    }

                    val targetVmId = target.vmId
                    for (attempt in 1..2) {
                        if (!isCallGenActive(callGen)) return null
                        val stopDef = CompletableDeferred<Unit>()
                        val candidate = links.callSession(target, pairing.nodeId, st)
                        val sessJob = launch {
                            val outcome = candidate.run(stopDef)
                            if (outcome == LinkOutcome.UNREACHABLE && attempt == 1 && isCallGenActive(callGen)) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                        s.copy(callPhase = CallPhase.WAKING_VM)
                                    } else s
                                }
                                st.wake(pairing, targetVmId)
                            }
                        }
                        try {
                            candidate.waitTransportReady(20_000L)
                            if (!isCallGenActive(callGen)) {
                                stopDef.complete(Unit)
                                sessJob.cancel()
                                return null
                            }
                            return candidate to stopDef
                        } catch (e: CancellationException) {
                            stopDef.complete(Unit)
                            sessJob.cancel()
                            throw e
                        } catch (_: Exception) {
                            stopDef.complete(Unit)
                            sessJob.join()
                            if (!isCallGenActive(callGen)) return null
                            if (attempt == 1) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                        s.copy(callPhase = CallPhase.WAKING_VM)
                                    } else s
                                }
                                delay(4000L)
                                if (!isCallGenActive(callGen)) return null
                                val latestAccess = st.loadPairing()?.takeIf { it.pairingId == ownerKey }?.accessToken ?: return null
                                val refreshedVms = MuseApi.fetchVmsWithStatus(latestAccess, apiRoot).first
                                val updated = MuseApi.requireVm(refreshedVms, targetVmId)
                                target = links.cacheVmTarget(ownerKey, targetVmId, updated.vmAuthToken, target.noiseHost)
                            }
                        }
                    }
                    _state.update { s ->
                        if (isCallGenActive(callGen)) {
                            s.copy(
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = s(R.string.error_vm_connect_timeout, "Timed out connecting to Muse VM. Please try again shortly."),
                            )
                        } else s
                    }
                    return null
                }

                if (!isCallGenActive(callGen)) return@launch
                val createdTrack = DeferredVoicePcmSink(::AndroidPcm24kTrack)
                synchronized(callLock) {
                    if (!isCallGenActive(callGen)) {
                        createdTrack.close()
                        return@launch
                    }
                    track = createdTrack
                }

                val pcmSource = CallInput(
                    buffer = preRollBuffer,
                    muteInput = ::shouldMuteCallMicForSound,
                    deviceLatencyMs = { capture.inputLatencyMs },
                ) { isCallGenActive(callGen) }

                val silenceTimer = CallSilenceTimer(
                    config = callSilenceConfigFor(wakeGeneration, naming),
                    isBusy = ::shouldMuteCallMicForSound,
                ) { seconds ->
                    if (isCallGenActive(callGen)) {
                        _state.update { if (isCallGenActive(callGen)) it.copy(hangupSeconds = seconds) else it }
                        Log.i(TAG, "Silence countdown: $seconds")
                    }
                }
                val events = CallCoordinator(
                    _state, { isCallGenActive(callGen) }, silenceTimer, soundPlaying = ::shouldMuteCallMicForSound,
                ) {
                    // No turn follows Muse's closing sentence.
                    val s = _state.value
                    if (s.pendingWakeEnrollment == null && s.naming?.step != NamingStep.DECIDED) {
                        preRollBuffer.muteUntil(SystemClock.elapsedRealtime() + TURN_CHIME_MUTE_MS)
                        EarconPlayer.playTurnChime { durationMs ->
                            if (isCallGenActive(callGen)) {
                                preRollBuffer.muteUntil(SystemClock.elapsedRealtime() + durationMs + CUE_ECHO_TAIL_MS)
                            }
                        }
                    }
                }
                fun cleanupFailure(session: LinkSession): (String, ByteArray) -> Unit = { id, body ->
                    enqueuePendingEndCall(ownerKey, session.vmId, id, body)
                }
                var admissionSent = false

                val useVideoCall = _state.value.videoCallEnabled && !naming
                h264Decoder.resetSession()

                suspend fun runOnSession(session: LinkSession) {
                    if (!isCallGenActive(callGen)) return
                    val control = activeControlLink.get()
                    check(control == null || control.ownerKey == ownerKey && control.session.vmId == session.vmId) {
                        "Call aborted because connection target changed"
                    }
                    if (threadId == null && destination != null) {
                        check(chats?.vmId == session.vmId) { "Call aborted because chat destination Muse changed" }
                    }
                    val call: RealtimeCall = if (useVideoCall) {
                        RealtimeVideoCall(
                            session = session,
                            deviceId = pairing.nodeId,
                            videoSink = h264Decoder,
                            threadId = destination,
                            halfDuplex = true,
                            silenceTimer = silenceTimer,
                            overallTimeoutSec = timeoutSec,
                            overallGraceSec = CALL_OVERALL_GRACE_SEC,
                            onRemoteCleanupFailed = cleanupFailure(session),
                            onEvent = events::onVideo,
                        )
                    } else {
                        RealtimeVoiceCall(
                            session = session,
                            deviceId = pairing.nodeId,
                            threadId = destination,
                            screen = true,
                            halfDuplex = true,
                            holdMicDuringReplyTurn = true,
                            silenceTimer = silenceTimer,
                            overallTimeoutSec = timeoutSec,
                            overallGraceSec = CALL_OVERALL_GRACE_SEC,
                            onRemoteCleanupFailed = cleanupFailure(session),
                            onEvent = events::onVoice,
                        )
                    }
                    synchronized(callLock) {
                        if (!isCallGenActive(callGen)) return
                        currentCall = call
                    }
                    val chat = if (useVideoCall) launch { callChat(ownerKey, session.vmId, destination, events).run() } else null
                    val reason = try {
                        call.run(pcmSource, createdTrack)
                    } finally {
                        chat?.cancel()
                        admissionSent = call.admissionSent
                    }
                    callEndReason = reason
                    CallDiagnostics.record("call", reason)
                }

                val prewarmed = links.takePrewarmedVoiceLink(ownerKey, connectedVmId())
                if (prewarmed != null) {
                    voiceLinkStop = prewarmed.stopSignal
                    Log.i(TAG, "startVoiceCall: fast-path prewarmed Noise session (${SystemClock.elapsedRealtime() - callStartMs}ms, video=$useVideoCall)")
                    try {
                        runOnSession(prewarmed.session)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (admissionSent || !isCallGenActive(callGen)) throw e
                        Log.w(TAG, "Prewarmed transport failed before admission, reopening")
                        synchronized(callLock) {
                            if (isCallGenActive(callGen)) {
                                currentCall = null
                            }
                        }
                        voiceLinkStop?.complete(Unit)
                        voiceLinkStop = null
                        links.cachedVmTarget = null
                        val fresh = openFreshVoiceSession(allowCache = false) ?: run {
                            callEndReason = "connect_failed"
                            return@launch
                        }
                        voiceLinkStop = fresh.second
                        runOnSession(fresh.first)
                    }
                } else {
                    val fresh = openFreshVoiceSession(allowCache = true) ?: run {
                        callEndReason = "connect_failed"
                        return@launch
                    }
                    voiceLinkStop = fresh.second
                    Log.i(TAG, "startVoiceCall: fresh Noise transport ready in ${SystemClock.elapsedRealtime() - callStartMs}ms (video=$useVideoCall)")
                    runOnSession(fresh.first)
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                callEndReason = "timeout"
                CallDiagnostics.record("call", "timeout")
                if (isCallGenActive(callGen)) _state.update {
                    if (it.showsEndWarning()) it else it.copy(
                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                        errorMessage = s(R.string.error_call_timeout, "Call processing timed out"),
                    )
                }
            } catch (_: CancellationException) {
                if (callEndReason == null) {
                    callEndReason = synchronized(callLock) { activeCallHangupReason } ?: "cancelled"
                }
            } catch (e: Exception) {
                callEndReason = "failed"
                CallDiagnostics.record("call", "failed")
                if (isCallGenActive(callGen)) {
                    _state.update {
                        if (it.showsEndWarning()) it else it.copy(
                            errorSeverity = ErrorSeverity.NETWORK_WARNING,
                            errorMessage = sf(R.string.error_call_failed, "Call error: %1\$s", e.message ?: s(R.string.error_disconnected_short, "disconnected")),
                        )
                    }
                }
            } finally {
                var endedAsActiveCall = false
                var hangupReason: String? = null
                synchronized(callLock) {
                    hangupReason = activeCallHangupReason
                    if (activeCallGen == callGen) {
                        endedAsActiveCall = true
                        activeCallGen = 0L
                        activeCallOwnerKey = ""
                        closingCallJob = activeCallJob
                        activeCallJob = null
                        currentCall = null
                    }
                }
                wakeCaptureId?.let { id ->
                    wakeCaptureRecorder?.recordCallOutcome(
                        captureId = id,
                        started = true,
                        endReason = callEndReason ?: hangupReason ?: "ended",
                        durationMs = SystemClock.elapsedRealtime() - callStartMs,
                    )
                }
                voiceLinkStop?.complete(Unit)
                try {
                    track?.close()
                } catch (_: Exception) {
                }
                if (endedAsActiveCall) {
                    enrollmentHangupJob?.cancel()
                    enrollmentHangupJob = null
                    closeSoundPlayer()
                    resetCallState(SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS)
                    playEndChime()
                    resumeAfterCall(500L)
                }
                val (heldScreenWl, heldWl) = synchronized(wakeLockGuard) {
                    wakeLocksReleased = true
                    val pair = screenWl to wl
                    screenWl = null
                    wl = null
                    pair
                }
                try {
                    if (heldScreenWl?.isHeld == true) heldScreenWl.release()
                } catch (_: Exception) {
                }
                try {
                    if (heldWl?.isHeld == true) heldWl.release()
                } catch (_: Exception) {
                }
            }
        }
        synchronized(callLock) {
            if (activeCallGen == callGen) {
                activeCallJob = launchedJob
            } else {
                launchedJob.cancel()
            }
        }
        return true
    }

    /** Uses the control connection, which stays open next to the call. */
    private fun callChat(ownerKey: String, vmId: String, threadId: String?, events: CallCoordinator) = CallChat(
        threadId = threadId,
        session = {
            activeControlLink.get()
                ?.takeIf { it.ownerKey == ownerKey && it.session.vmId == vmId && it.session.isReadyAndOpen }?.session
        },
        onUserLine = events::onVideoUserLine,
        onReplyLine = events::onVideoReplyLine,
    )

    private fun wakeDisplayAndBringToFront() {
        val ctx = appContext ?: return
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            @Suppress("DEPRECATION")
            val pulse = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "echomuse:wakeword_wakeup",
            )
            pulse?.acquire(10_000L)
        } catch (_: Exception) {
        }
        try {
            val launch = Intent(ctx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            ctx.startActivity(launch)
        } catch (_: Exception) {
        }
    }

    fun bargeInCall() {
        closeSoundPlayer()
        val call = currentCall ?: return
        scope.launch {
            try {
                call.bargeIn()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    fun hangupCall(reason: String = "user_hangup", expectedCall: Long? = null) {
        var jobToCancel: Job? = null
        var callToStop: RealtimeCall? = null
        var wasActive = false
        val guardUntil = SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS

        val keepEnrollment = reason == ENROLLMENT_HANDOFF_REASON
        synchronized(callLock) {
            if (expectedCall != null && activeCallGen != expectedCall) return
            if (activeCallGen != 0L || _state.value.callPhase != CallPhase.IDLE) {
                wasActive = true
                activeCallHangupReason = reason
                activeCallGen = 0L
                activeCallOwnerKey = ""
                jobToCancel = activeCallJob
                activeCallJob = null
                callToStop = currentCall
                currentCall = null
                closingCallJob = jobToCancel
            }
        }
        if (!keepEnrollment) {
            enrollmentHangupJob?.cancel()
            enrollmentHangupJob = null
        }

        resetCallState(guardUntil, clearPendingEnrollment = !keepEnrollment)
        if (wasActive) {
            closeSoundPlayer()
            playEndChime()
        }

        // Leave the transport and playback owner alive until end-call completes.
        callToStop?.requestHangup(reason) ?: jobToCancel?.cancel()
        if (wasActive) resumeAfterCall(700L)
    }

    private fun playEndChime() {
        if (_state.value.naming?.step != NamingStep.DECIDED) {
            soundEchoGuard.suppressFor(END_CHIME_MUTE_MS)
            EarconPlayer.playEndChime()
        }
    }

    private fun resetCallState(guardUntil: Long, clearPendingEnrollment: Boolean = false) {
        preRollBuffer.reset()
        wakeCalls.reset()
        h264Decoder.resetSession()
        _state.update {
            it.copy(
                callPhase = CallPhase.IDLE,
                pendingWakeEnrollment = if (clearPendingEnrollment) null else it.pendingWakeEnrollment,
                soundEffectActive = false,
                hangupSeconds = 0,
                micRms = 0,
                liveVideoActive = false,
                videoTransport = "",
                postHangupGuardUntilElapsedMs = guardUntil,
            )
        }
    }

    private fun resumeAfterCall(delayMs: Long) {
        if (_state.value.isPaired && _state.value.linkConnected) {
            links.ensurePrewarmedVoiceLink(delayMs = delayMs)
            triggerAvatarSync(delayMs = 1_500L)
        }
    }

    private fun EchoMuseUiState.showsEndWarning() =
        errorMessage.isNotEmpty() && errorMessage == endWarningText

    private fun EchoMuseUiState.clearEndWarning() =
        if (showsEndWarning()) copy(errorSeverity = ErrorSeverity.NONE, errorMessage = "") else this

    internal fun enqueuePendingEndCall(
        ownerKey: String,
        vmId: String,
        callId: String,
        bodyBytes: ByteArray,
        autoFlush: Boolean = true,
    ) {
        if (!pendingEndCalls.enqueue(ownerKey, vmId, callId, bodyBytes)) return
        Log.w(TAG, "Waiting for end-call acknowledgement")
        val warning = s(R.string.error_end_call_pending, "Could not confirm call end; wake-word listening is paused")
        endWarningText = warning
        _state.update { s ->
            if (s.pairedOwnerKey != ownerKey) s else s.copy(
                wakeListeningActive = false, errorSeverity = ErrorSeverity.NETWORK_WARNING,
                errorMessage = warning,
            )
        }
        if (autoFlush) {
            scope.launch {
                flushPendingEndCalls(ownerKey)
            }
        }
    }

    private suspend fun flushPendingEndCalls(ownerKey: String) = endCallFlushMutex.withLock {
        if (ownerKey.isEmpty()) return@withLock
        val link = activeControlLink.get() ?: return@withLock
        if (link.ownerKey != ownerKey) return@withLock
        val session = link.session
        for (item in pendingEndCalls.snapshot(ownerKey, session.vmId)) {
            if (store?.matchesPairing(ownerKey) == false) break
            if (activeControlLink.get() !== link || !session.isReadyAndOpen) break
            val result = try {
                session.sendEndCall(item.bodyBytes, timeoutMs = 5_000L)
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "End-call retry timed out")
                EndCallResult.UNCONFIRMED
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Log.w(TAG, "End-call retry failed")
                EndCallResult.UNCONFIRMED
            }
            if (pendingEndCalls.complete(item, result)) {
                wakeCalls.reset()
                _state.update {
                    if (it.pairedOwnerKey == ownerKey && !pendingEndCalls.paused) it.clearEndWarning() else it
                }
            }
        }
    }

    private fun ensureBackgroundLoops() {
        ensureLinkLoop()
        ensureTokenRotationLoop()
        ensureAvatarSyncLoop()
        if (_state.value.hasMicPermission) {
            capture.ensureAudioLoop()
        }
    }

    private fun ensureAvatarSyncLoop() {
        if (avatarSyncLoopJob?.isActive == true) return
        avatarSyncLoopJob = scope.launch {
            // Interrupt the standby delay on call entry, not on every mic level or phase change.
            state.map { it.callPhase != CallPhase.IDLE }.distinctUntilChanged().collectLatest { inCall ->
                val interval = if (inCall) CALL_AVATAR_SYNC_INTERVAL_MS else AVATAR_SYNC_INTERVAL_MS
                while (isActive) {
                    delay(interval)
                    val current = state.value
                    if (current.isPaired && current.linkConnected) triggerAvatarSync()
                }
            }
        }
    }

    @Synchronized
    private fun triggerAvatarSync(delayMs: Long = 0L) {
        val st = store ?: return
        val baseDir = storeDir ?: return
        if (appContext == null) return
        if (avatarSyncJob?.isActive == true) return
        avatarSyncJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            val pairing = st.loadPairing() ?: return@launch
            val link = activeControlLink.get() ?: return@launch
            val ownerKey = pairing.pairingId
            val session = link.session
            if (link.ownerKey != ownerKey || !session.isReadyAndOpen) return@launch
            avatarSyncOwnerKey = ownerKey
            // The standby portrait and the call avatar both use a white background.
            val synced = AvatarSync.sync(session, baseDir, ownerKey, preferLight = true) { updated ->
                if (st.matchesPairing(ownerKey)) {
                    _state.update { s ->
                        if (s.pairedOwnerKey == ownerKey || s.pairedOwnerKey.isEmpty()) s.copy(avatarAssets = updated) else s
                    }
                }
            }
            if (st.matchesPairing(ownerKey) && _state.value.avatarAssets != synced) {
                _state.update { s ->
                    if (s.pairedOwnerKey == ownerKey || s.pairedOwnerKey.isEmpty()) s.copy(avatarAssets = synced) else s
                }
            }
        }
    }

    private fun restartLinkLoop(forOwnerKey: String = store?.loadPairing()?.pairingId ?: "", clearVmCache: Boolean = false) {
        links.clearPrewarmedVoiceLink(clearVmCache = clearVmCache)
        val oldStop = linkStopDeferred
        linkStopDeferred = null
        oldStop?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        activeControlLink.set(null)
        _state.update { s ->
            if (s.isPaired && s.linkConnected) {
                s.copy(
                    linkConnected = false,
                    linkStatusText = sf(R.string.status_reconnecting, "%1\$s reconnecting…", s.museName),
                )
            } else {
                s
            }
        }
        activeLinkOwnerKey = forOwnerKey
        ensureLinkLoop()
    }

    internal fun handleControlRegistered(
        ownerKey: String,
        pairingUsername: String,
        vmId: String,
        vmAuthToken: String,
        noiseHost: String,
        session: LinkSession,
        resolvedMuseName: String?,
        sessionSeq: Long = nextControlSessionSeq.incrementAndGet(),
    ) {
        val st = store
        if (ownerKey.isEmpty() || !session.isReadyAndOpen) return
        if (st != null && !st.matchesPairing(ownerKey)) return
        val link = activeControlLink.updateAndGet { cur ->
            when {
                cur == null -> OwnedControlSession(ownerKey, session, sessionSeq)
                cur.ownerKey == ownerKey && cur.session === session -> cur
                cur.ownerKey == ownerKey && cur.session.isReadyAndOpen && cur.seq > sessionSeq -> cur
                else -> OwnedControlSession(ownerKey, session, sessionSeq)
            }
        }
        if (link == null || link.session !== session || !session.isReadyAndOpen) {
            if (link?.session === session && !session.isReadyAndOpen) {
                activeControlLink.compareAndSet(link, null)
            }
            return
        }
        if (st != null && !st.matchesPairing(ownerKey)) {
            activeControlLink.compareAndSet(link, null)
            return
        }
        links.cacheVmTarget(ownerKey, vmId, vmAuthToken, noiseHost)
        val baseDir = storeDir
        val diskAvatar = if (st != null && baseDir != null) {
            val (liveOwner, loaded) = AvatarSync.reconcileAndLoadCache(baseDir) {
                st.loadPairing()?.pairingId ?: ""
            }
            if (liveOwner == ownerKey) loaded else return
        } else {
            AvatarAssets()
        }
        val name = resolvedMuseName?.takeIf { it.isNotBlank() } ?: "Muse"
        _state.update { prev ->
            if (activeControlLink.get() !== link || !session.isReadyAndOpen || (st != null && !st.matchesPairing(ownerKey))) {
                prev
            } else {
                val sameOwner = prev.pairedOwnerKey == ownerKey
                prev.copy(
                    isPaired = true,
                    pairedOwnerKey = ownerKey,
                    chats = if (sameOwner) prev.chats else ChatTargets.load(baseDir, ownerKey, mainChatNames()),
                    pairedUsername = pairingUsername,
                    museName = name,
                    linkConnected = true,
                    linkStatusText = sf(R.string.status_connected, "%1\$s connected", name),
                    suspendedVmId = null,
                    avatarAssets = if (!sameOwner) {
                        diskAvatar
                    } else if (prev.avatarAssets.ownerKey == ownerKey && prev.avatarAssets.hasAnyMedia) {
                        prev.avatarAssets
                    } else {
                        diskAvatar
                    },
                    pinnedNotice = if (sameOwner) prev.pinnedNotice else "",
                    transcriptText = if (sameOwner) prev.transcriptText else "",
                    transcriptUserParts = if (sameOwner) prev.transcriptUserParts else emptyList(),
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
        }
        if (pendingEndCalls.hasPending(ownerKey)) {
            scope.launch {
                flushPendingEndCalls(ownerKey)
            }
        }
        if (!isCallActive) links.ensurePrewarmedVoiceLink()
        triggerAvatarSync()
    }

    internal fun handleRemoteUnpair(ownerKey: String): Boolean {
        val st = store ?: return false
        val before = st.pairingState()
        val matchesOwner = before.pairing?.pairingId == ownerKey &&
            (before.state == SavedPairingState.VALID || before.state == SavedPairingState.REJECTED)
        if (!matchesOwner) return false
        if (before.state == SavedPairingState.VALID) {
            st.unpairIfOwner(ownerKey)
        } else {
            before.pairing?.let { runCatching { st.reject(it, hold = false) } }
        }
        if (st.loadPairing() != null) return false
        handleAuthUnpaired("remote_unpair", s(R.string.error_remote_unpaired, "Unpaired from Muse"))
        return true
    }

    private fun ensureLinkLoop() {
        if (appContext == null) return
        if (linkLoopJob?.isActive == true) return
        linkLoopJob = scope.launch {
            val backoff = ControlReconnectBackoff()
            val authGate = AuthRejectionGate()
            var loopOwnerKey = ""
            var wakeJob: Job? = null
            try {
                while (isActive) {
                    val st = store
                    if (st != null) {
                        val ps = st.pairingState()
                        if (ps.state == SavedPairingState.REJECTED && ps.pairing != null) {
                            runCatching { st.reject(ps.pairing!!, hold = false) }
                        }
                    }
                    val pairing = st?.loadPairing()
                    if (st == null || pairing == null) {
                        activeLinkOwnerKey = ""
                        loopOwnerKey = ""
                        wakeJob?.cancel()
                        wakeJob = null
                        backoff.reset()
                        _state.update { it.copy(linkConnected = false, linkStatusText = s(R.string.status_unpaired, "Unpaired")) }
                        delay(3000L)
                        continue
                    }
                    val ownerKey = pairing.pairingId
                    if (loopOwnerKey != ownerKey) {
                        loopOwnerKey = ownerKey
                        wakeJob?.cancel()
                        wakeJob = null
                        backoff.reset()
                    }
                    activeLinkOwnerKey = ownerKey
                    if (!isNetworkOnline()) {
                        if (st.matchesPairing(ownerKey)) {
                            _state.update {
                                it.copy(
                                    linkConnected = false,
                                    linkStatusText = s(R.string.status_wifi_disconnected, "Wi-Fi disconnected"),
                                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                    errorMessage = s(R.string.error_wifi_disconnected, "Wi-Fi is disconnected"),
                                )
                            }
                        }
                        delay(4000L)
                        continue
                    }

                    val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                    val (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                    if (!isActive || !st.matchesPairing(ownerKey)) continue
                    if (authGate.onFetchStatus(ownerKey, status)) {
                        val rotResult = rotateDeviceTokenWithStatus(pairing)
                        val waitMs = authGate.delayAfterRefreshMs(ownerKey, rotResult.first, rotResult.second)
                        if (isActive && waitMs > 0L && st.matchesPairing(ownerKey)) {
                            _state.update {
                                it.copy(
                                    linkConnected = false,
                                    linkStatusText = s(R.string.status_waiting_auth_refresh, "Waiting to refresh auth"),
                                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                    errorMessage = if (rotResult.first) {
                                        s(R.string.error_token_rejected_retry, "Token rejected by server. Retrying shortly.")
                                    } else {
                                        s(R.string.error_token_refresh_temp, "Temporary token refresh failure. Retrying.")
                                    },
                                )
                            }
                            delay(waitMs)
                        }
                        continue
                    }
                    val chosen = MuseApi.selectVm(vms, pairing.preferredVmId)
                    val vmId = chosen?.let { MuseApi.vmSessionId(it) } ?: ""
                    if (chosen == null || vmId.isEmpty()) {
                        if (st.matchesPairing(ownerKey)) {
                            _state.update { it.copy(linkConnected = false, linkStatusText = s(R.string.status_waiting_vm, "Waiting for VM")) }
                        }
                        delay(backoff.take())
                        continue
                    }

                    _state.update { it.observeVm(ownerKey, vmId, chosen.suspended) }
                    val stopDef = CompletableDeferred<Unit>()
                    linkStopDeferred = stopDef
                    val noiseHost = ServerHosts.noiseHost(pairing.noiseHost)
                    val registeredAtMs = AtomicLong(0L)
                    val sessionSeq = nextControlSessionSeq.incrementAndGet()
                    lateinit var session: LinkSession
                    session = LinkSession(
                        noiseHost = noiseHost,
                        vmId = vmId,
                        vmAuthToken = chosen.vmAuthToken,
                        device = buildDeviceDescription(pairing.nodeId),
                        registerDevice = true,
                        commandSlots = commandSlots,
                        onCommandEvent = CallDiagnostics::record,
                        ownerGuard = { st.matchesPairing(ownerKey) },
                        onRegistered = { resolvedMuseName ->
                            registeredAtMs.compareAndSet(0L, SystemClock.elapsedRealtime())
                            CallDiagnostics.record("control", "registered")
                            handleControlRegistered(
                                ownerKey = ownerKey,
                                pairingUsername = pairing.username,
                                vmId = vmId,
                                vmAuthToken = chosen.vmAuthToken,
                                noiseHost = noiseHost,
                                session = session,
                                resolvedMuseName = resolvedMuseName,
                                sessionSeq = sessionSeq,
                            )
                        },
                        onUnpaired = {
                            handleRemoteUnpair(ownerKey)
                        },
                        commands = { buildDeviceCommands(this, ownerKey, runtimeSoundPlayer) },
                        crashReports = st.crashReports,
                    )

                    val outcome = runControlSession(ownerKey, session, stopDef)
                    if (!isActive) break
                    if (!st.matchesPairing(ownerKey)) continue

                    val regAt = registeredAtMs.get()
                    val registeredLivedMs = if (regAt > 0L) (SystemClock.elapsedRealtime() - regAt).coerceAtLeast(0L) else 0L
                    when (outcome) {
                        LinkOutcome.UNPAIRED -> {
                            handleRemoteUnpair(ownerKey)
                        }
                        LinkOutcome.AUTH_REJECTED, LinkOutcome.FORBIDDEN -> {
                            links.clearPrewarmedVoiceLink(clearVmCache = true)
                            delay(backoff.onSessionEnded(outcome, registeredLivedMs))
                        }
                        LinkOutcome.UNREACHABLE -> {
                            if (wakeJob?.isActive != true) {
                                wakeJob = launch { st.wake(pairing, vmId) }
                            }
                            delay(backoff.onSessionEnded(outcome, registeredLivedMs))
                        }
                        LinkOutcome.STOPPED, LinkOutcome.CLOSED -> {
                            delay(backoff.onSessionEnded(outcome, registeredLivedMs))
                        }
                    }
                }
            } finally {
                wakeJob?.cancel()
            }
        }
    }

    private fun ensureTokenRotationLoop() {
        if (tokenRotateJob?.isActive == true) return
        tokenRotateJob = scope.launch {
            while (isActive) {
                delay(60_000L)
                val pairing = store?.loadPairing() ?: continue
                val ageSec = (System.currentTimeMillis() / 1000L) - pairing.accessTokenSavedAt
                if (ageSec >= 3 * 3600L && isNetworkOnline()) {
                    val (updated, _) = rotateDeviceTokenWithStatus(pairing)
                    if (updated && _state.value.linkConnected && !isCallActive) {
                        links.ensurePrewarmedVoiceLink(forceRefresh = true)
                    }
                }
            }
        }
    }

    internal suspend fun runControlSession(
        ownerKey: String,
        session: LinkSession,
        stopDef: CompletableDeferred<Unit>,
    ): LinkOutcome {
        val st = store
        val outcome = try {
            session.run(stopDef)
        } finally {
            closeSoundPlayer()
            activeControlLink.updateAndGet { cur ->
                if (cur != null && (cur.session === session || !cur.session.isReadyAndOpen)) null else cur
            }
        }
        if (!currentCoroutineContext().isActive) return outcome
        if (st != null && !st.matchesPairing(ownerKey)) return outcome
        _state.update { s ->
            if (hasLiveControlSession(ownerKey)) s
            else s.copy(
                linkConnected = false,
                linkStatusText = if (s.isPaired) {
                    sf(R.string.status_reconnecting, "%1\$s reconnecting…", s.museName)
                } else {
                    s(R.string.status_unpaired, "Unpaired")
                },
            )
        }
        return outcome
    }

    internal fun handleAuthUnpaired(hangupReason: String, message: String) {
        val st = store
        val stillPaired = st?.loadPairing() != null
        if (!stillPaired) {
            stopBlePairing()
            closeSoundPlayer()
            linkStopDeferred?.complete(Unit)
            activeControlLink.set(null)
            val baseDir = storeDir ?: appContext?.let { File(it.filesDir, "musegadget") }
            if (st != null) {
                pendingEndCalls.retainOwner("")
                if (baseDir != null) {
                    AvatarSync.reconcileAndLoadCache(baseDir) { st.loadPairing()?.pairingId ?: "" }
                }
            } else {
                pendingEndCalls.clear()
                if (baseDir != null) AvatarSync.clearCache(baseDir)
            }
            links.clearPrewarmedVoiceLink(clearVmCache = true)
            avatarSyncJob?.cancel()
            avatarSyncJob = null
            avatarSyncOwnerKey = ""
            stopNaming()
            hangupCall(hangupReason)
        }
        refreshStateFromDisk()
        _state.update { s ->
            if (s.isPaired || st?.loadPairing() != null) s else s.copy(
                pairedOwnerKey = "",
                chats = ChatTargets(),
                activeChatName = "",
                pairedUsername = "",
                linkConnected = false,
                linkStatusText = s(R.string.status_unpaired, "Unpaired"),
                avatarAssets = AvatarAssets(),
                museName = "Muse",
                pinnedNotice = "",
                transcriptText = "",
                transcriptUserParts = emptyList(),
                setupOverrideStep = if (s.hasSdkToken) 2 else 1,
                errorSeverity = ErrorSeverity.AUTH_REQUIRED,
                pairingStatusText = message,
                errorMessage = message,
            )
        }
    }

    private suspend fun rotateDeviceTokenWithStatus(
        pairing: SavedPairing,
        clearPrewarm: Boolean = true,
    ): Pair<Boolean, Int?> {
        val st = store ?: return false to null
        val result = st.refresh(pairing)
        if ((clearPrewarm && result.first) || result.second == 401) {
            links.clearPrewarmedVoiceLink(clearVmCache = true)
        }
        if (result.second == 401 && st.loadPairing() == null) {
            handleAuthUnpaired("refresh_rejected", s(R.string.error_device_token_rejected, "Device token rejected. Please pair again."))
        }
        return result
    }

    internal fun levelForPercent(percent: Int, max: Int): Int = (percent * max / 100.0).roundToInt()

    internal fun buildDeviceDescription(nodeId: String): DeviceDescription =
        DeviceDescription(
            nodeId = nodeId,
            displayName = "Echo Show 5",
            version = MuseApi.APP_VERSION,
            modelId = "echo-show-5-cronos",
            modelName = "Amazon Echo Show 5 2nd Gen",
            guide = deviceGuide(s(R.string.chat_first_message, ChatTargets.FIRST_MESSAGE)),
        )

    private val chat = ChatController(
        _state, { store?.matchesPairing(it) == true }, { activeControlLink.get()?.session },
        { storeDir }, ::mainChatNames, ::s,
    )

    internal suspend fun changeChat(
        owner: String,
        name: String,
        action: ChatAction,
        session: LinkSession? = activeControlLink.get()?.session,
    ): ChatTargets = chat.changeChat(owner, name, action, session)

    private fun chatCommands(session: LinkSession, owner: String): List<Command> {
        val firstMsg = s(R.string.chat_first_message, ChatTargets.FIRST_MESSAGE)
        val name = Parameter(JsonType.STRING, "Exact local chat name, up to 32 characters.")
        fun status(chats: ChatTargets): JSONObject {
            val state = _state.value
            return JSONObject().put("next", chats.selected)
                .put("active", if (state.callPhase == CallPhase.IDLE) JSONObject.NULL else state.activeChatName)
        }
        return listOf(
            Command(
                "chat.current",
                "Get the active and next voice and video call destinations on Echo Muse, including side chats.",
            ) {
                status(chat.chatsFor(owner, session))
            },
            Command(
                "chat.list",
                "List main and side chats available for voice and video calls on this Echo Muse. Check before creating or switching.",
            ) {
                val chats = chat.chatsFor(owner, session)
                status(chats).put("names", JSONArray(listOf(ChatTargets.MAIN) + chats.threads.keys))
            },
            Command(
                "chat.switch",
                "Select a listed side chat or Main for future voice and video calls on Echo Muse. The current call stays in place.",
                required = mapOf("name" to name),
            ) {
                status(changeChat(owner, it.getString("name"), ChatAction.SELECT, session))
            },
            Command(
                "chat.create",
                "Create a side chat for voice and video calls on Echo Muse. " +
                    "Set select=true to use it from the next call. " +
                    "Ask permission before sending \"$firstMsg\" to a new chat. Never retry automatically.",
                required = mapOf(
                    "name" to name,
                    "select" to Parameter(JsonType.BOOLEAN, "Use for future calls if true."),
                    "confirmed" to Parameter(JsonType.BOOLEAN, "User confirmed sending the initial message."),
                ),
            ) {
                if (!it.getBoolean("confirmed")) throw CommandFailure("confirmation_required", s(R.string.chat_error_confirmation_required, "Confirmation is required before creating a chat."))
                val action = if (it.getBoolean("select")) ChatAction.CREATE_AND_SELECT else ChatAction.CREATE
                status(changeChat(owner, it.getString("name"), action, session))
            },
        )
    }

    internal fun buildDeviceCommands(
        session: LinkSession,
        ownerKey: String,
        player: SoundPlayer,
    ): List<Command> {
        suspend fun invokeGuarded(cmdName: String, params: JSONObject): JSONObject {
            if (store?.matchesPairing(ownerKey) != true) {
                throw CommandFailure("unpaired", "unpaired")
            }
            return dispatchDeviceCommand(cmdName, params, ownerKey)
        }
        val percentParam = mapOf(
            "percent" to Parameter(JsonType.INTEGER, "Absolute percentage from 0 to 100 inclusive."),
        )
        val wakeCommands = WakeCommandController.buildCommands { cmdName, params ->
            invokeGuarded(cmdName, params)
        }
        return listOf(
            session.soundPlayCommand(player),
            Command(
                name = "echomuse.health",
                description = "Report muse-gadget-android sdk_version, uptime, JVM memory usage, and wake-word status on Echo Show 5.",
            ) { params -> invokeGuarded("echomuse.health", params) },
            Command(
                name = "display.card",
                description = "Show or clear a short text note on the Echo Show 5 ambient standby display.",
                required = mapOf(
                    "text" to Parameter(JsonType.STRING, "Note text to pin on screen, or empty string to clear."),
                ),
            ) { params -> invokeGuarded("display.card", params) },
            Command(
                name = NAME_SET,
                description = "Set the name that Echo Muse is asking for right now. Only works during that question.",
                required = mapOf(
                    "name" to Parameter(JsonType.STRING, "Only the name or nickname from the user's answer, up to ${Naming.MAX_LENGTH} characters."),
                ),
            ) { params -> invokeGuarded(NAME_SET, params) },
            Command(
                name = "audio.set_volume",
                description = "Set media volume to the nearest supported step. Zero mutes playback.",
                required = percentParam,
            ) { params -> invokeGuarded("audio.set_volume", params) },
            Command(
                name = "display.set_brightness",
                description = "Set manual system brightness. Zero means minimum, not screen off. Night dim still overrides brightness outside calls.",
                required = percentParam,
            ) { params -> invokeGuarded("display.set_brightness", params) },
        ) + chatCommands(session, ownerKey) + wakeCommands + MediaControls.descriptions.map { (name, description) ->
            Command(name = name, description = description) { params -> invokeGuarded(name, params) }
        }
    }

    internal suspend fun dispatchDeviceCommand(name: String, params: JSONObject, ownerKey: String): JSONObject {
        if (commandPermissions.isPending(name, ownerKey, SystemClock.elapsedRealtime())) {
            throw CommandPermissions.pendingError()
        }
        return try {
            executeDeviceCommand(name, params, ownerKey)
        } catch (e: CommandFailure) {
            if (e.code != CommandPermissions.REQUIRED) throw e
            val requested = withContext(Dispatchers.Main.immediate) {
                if (store?.matchesPairing(ownerKey) != true) {
                    CommandFailure("unpaired", "unpaired")
                } else {
                    commandPermissions.request(name, params, ownerKey, SystemClock.elapsedRealtime())
                }
            }
            throw requested
        }
    }

    private val deviceCommands = DeviceCommandHandler(_state, { store }, { appContext }, ::closeSoundPlayer, wakeCommandController)

    internal fun executeDeviceCommand(
        name: String,
        params: JSONObject,
        ownerKey: String? = null,
        onBeforeStateUpdateForTest: (() -> Unit)? = null,
    ): JSONObject = if (name == NAME_SET) setNameFromMuse(params, ownerKey)
    else deviceCommands.executeDeviceCommand(name, params, ownerKey, onBeforeStateUpdateForTest)

    private fun isNetworkOnline(): Boolean {
        val ctx = appContext ?: return false
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

class EchoMuseService : Service() {
    override fun dump(fd: java.io.FileDescriptor, writer: java.io.PrintWriter, args: Array<out String>) {
        CallDiagnostics.snapshot().forEach { writer.println(it) }
        EchoMuseRuntime.wakeCaptureSummary()?.let { writer.println(it) }
        EchoMuseRuntime.state.value.trainingPercent?.let { writer.println("wake_training percent=$it") }
    }

    companion object {
        const val CHANNEL_ID = "echomuse_resident"
        const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, EchoMuseService::class.java)
            context.startForegroundService(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        EchoMuseRuntime.initialize(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        EchoMuseRuntime.initialize(this)
        EchoMuseRuntime.refreshPermissions()
        return START_STICKY
    }

    override fun onDestroy() {
        EchoMuseRuntime.closeSoundPlayer()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        createNotificationChannel()
        if (android.os.Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification())
        }
        EchoMuseRuntime.onConfigurationChanged()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notif_content_text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}

class AdminCommandReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_SET_TOKEN = "jp.nuits.echomuse.ACTION_SET_TOKEN"
        const val ACTION_START_PAIRING = "jp.nuits.echomuse.ACTION_START_PAIRING"
        const val ACTION_STOP_PAIRING = "jp.nuits.echomuse.ACTION_STOP_PAIRING"
        const val ACTION_START_CALL = "jp.nuits.echomuse.ACTION_START_CALL"
        const val ACTION_HANGUP = "jp.nuits.echomuse.ACTION_HANGUP"
        const val ACTION_TOGGLE_WAKEWORD = "jp.nuits.echomuse.ACTION_TOGGLE_WAKEWORD"
        const val ACTION_SET_WAKE_CAPTURE = "jp.nuits.echomuse.ACTION_SET_WAKE_CAPTURE"
        const val ACTION_RETRAIN_WAKE = "jp.nuits.echomuse.ACTION_RETRAIN_WAKE"

        internal data class WakeCaptureIntentParams(
            val enabled: Boolean? = null,
            val maxEntries: Int? = null,
            val includeLiveTest: Boolean? = null,
            val includeStandard: Boolean? = null,
            val clear: Boolean = false,
        )

        internal fun parseWakeCaptureIntent(intent: Intent): WakeCaptureIntentParams =
            WakeCaptureIntentParams(
                enabled = if (intent.hasExtra("enabled")) intent.getBooleanExtra("enabled", false) else null,
                maxEntries = if (intent.hasExtra("max_entries")) {
                    intent.getIntExtra("max_entries", WakeCaptureConfig.DEFAULT_MAX_ENTRIES)
                } else {
                    null
                },
                includeLiveTest = if (intent.hasExtra("include_live_test")) {
                    intent.getBooleanExtra("include_live_test", false)
                } else {
                    null
                },
                includeStandard = if (intent.hasExtra("include_standard")) {
                    intent.getBooleanExtra("include_standard", false)
                } else {
                    null
                },
                clear = intent.getBooleanExtra("clear", false),
            )

        internal fun startCall(intent: Intent, start: (String?) -> Boolean): Boolean {
            if (!intent.hasExtra("thread_id")) return start(null)
            val threadId = intent.getStringExtra("thread_id")?.takeIf { it.isNotBlank() } ?: return false
            return start(threadId)
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        EchoMuseRuntime.initialize(context)
        when (act) {
            ACTION_SET_TOKEN -> {
                val tok = intent.getStringExtra("token") ?: ""
                val res = EchoMuseRuntime.setSdkToken(tok)
                resultCode = if (res.isSuccess) 0 else 1
                resultData = if (res.isSuccess) {
                    "OK: ${EchoMuseRuntime.state.value.sdkTokenFingerprint}"
                } else {
                    "ERROR: ${res.exceptionOrNull()?.message}"
                }
            }
            ACTION_START_PAIRING -> {
                EchoMuseRuntime.openSetupStep(2)
                EchoMuseRuntime.startBlePairing(force = intent.getBooleanExtra("force", false))
                val state = EchoMuseRuntime.state.value
                resultCode = if (state.pairingWindowOpen) 0 else 1
                resultData = if (state.pairingWindowOpen) "OK: BLE advertising as ${state.bleName}" else state.pairingStatusText
            }
            ACTION_STOP_PAIRING -> {
                EchoMuseRuntime.stopBlePairing()
                resultCode = 0
                resultData = "OK: stopped"
            }
            ACTION_START_CALL -> {
                val started = startCall(intent) { EchoMuseRuntime.startVoiceCall(threadId = it) }
                resultCode = if (started) 0 else 1
                resultData = if (started) "OK: starting call" else "ERROR: invalid thread_id or call unavailable"
            }
            ACTION_HANGUP -> {
                EchoMuseRuntime.hangupCall()
                resultCode = 0
                resultData = "OK: hangup"
            }
            ACTION_TOGGLE_WAKEWORD -> {
                val next = !EchoMuseRuntime.state.value.wakeWordEnabled
                EchoMuseRuntime.setWakeWordEnabled(next)
                resultCode = 0
                resultData = "OK: wakeWordEnabled=$next"
            }
            ACTION_SET_WAKE_CAPTURE -> {
                val parsed = parseWakeCaptureIntent(intent)
                val stats = EchoMuseRuntime.configureWakeCapture(
                    enabled = parsed.enabled,
                    maxEntries = parsed.maxEntries,
                    includeLiveTest = parsed.includeLiveTest,
                    includeStandard = parsed.includeStandard,
                    clear = parsed.clear,
                )
                resultCode = if (stats != null) 0 else 1
                resultData = if (stats != null) {
                    "OK: ${stats.formatSummary()}"
                } else {
                    "ERROR: wake capture unavailable"
                }
            }
            ACTION_RETRAIN_WAKE -> {
                val (ok, msg) = EchoMuseRuntime.retrainCustomWake()
                resultCode = if (ok) 0 else 1
                resultData = msg
            }
            "jp.nuits.echomuse.ACTION_PREVIEW_UI" -> {
                val mode = intent.getStringExtra("mode") ?: "reset"
                EchoMuseRuntime.applyUiPreview(mode)
                resultCode = 0
                resultData = "OK: preview=$mode"
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            EchoMuseService.start(context)
            try {
                context.startActivity(
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
            }
        }
    }
}
