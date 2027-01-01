package jp.nuits.echomuse.service

import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal data class WakeCaptureConfig(
    val enabled: Boolean = false,
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    val includeLiveTest: Boolean = false,
    val includeStandard: Boolean = false,
) {
    fun normalized(): WakeCaptureConfig = copy(
        maxEntries = maxEntries.coerceIn(MIN_MAX_ENTRIES, MAX_MAX_ENTRIES),
    )

    companion object {
        const val DEFAULT_MAX_ENTRIES = 100
        const val MIN_MAX_ENTRIES = 1
        const val MAX_MAX_ENTRIES = 500
    }
}

internal data class WakeCaptureTrigger(
    val triggerSource: String,
    val wakeMode: String,
    val profileNumber: Int? = null,
    val profileName: String? = null,
    val speakerCount: Int? = null,
    val similarPhraseCount: Int? = null,
    val householdSoundCount: Int? = null,
    val threshold: Int,
    val recommendedThreshold: Int? = null,
    val sensitivityLevel: Int? = null,
    val decisionScore: Float,
    val peakScore: Float,
    val nativeSampleRateHz: Int,
    val autoGainScale: Double,
    val appVersion: String,
    val customWakeVersion: String,
)

internal data class WakeCaptureStats(
    val config: WakeCaptureConfig,
    val entryCount: Int,
    val totalBytes: Long,
) {
    fun formatSummary(): String =
        "wake_capture enabled=${config.enabled} entries=$entryCount bytes=$totalBytes " +
            "max_entries=${config.maxEntries} include_live_test=${config.includeLiveTest} " +
            "include_standard=${config.includeStandard}"
}

internal data class PcmSnapshot(
    val pcmBytes: ByteArray,
    val sampleRateHz: Int,
    val durationMs: Long,
)

/**
 * Audio-thread-only fixed-size circular PCM16LE mono buffer.
 * Allocates zero heap while disabled or in steady state.
 */
internal class PcmRingBuffer(
    private val durationMs: Long = DEFAULT_DURATION_MS,
) {
    private var buffer: ByteArray? = null
    private var sampleRateHz: Int = 0
    private var writePos: Int = 0
    private var filled: Int = 0

    val isAllocated: Boolean get() = buffer != null

    fun release() {
        buffer = null
        sampleRateHz = 0
        writePos = 0
        filled = 0
    }

    fun clear() {
        writePos = 0
        filled = 0
    }

    fun append(pcm: ByteArray, rateHz: Int) {
        if (pcm.isEmpty() || rateHz <= 0) return
        val evenLength = pcm.size and 1.inv()
        if (evenLength == 0) return
        val capacity = capacityBytes(rateHz, durationMs)
        var buf = buffer
        if (buf == null || sampleRateHz != rateHz || buf.size != capacity) {
            buf = ByteArray(capacity)
            buffer = buf
            sampleRateHz = rateHz
            writePos = 0
            filled = 0
        }
        if (evenLength >= capacity) {
            System.arraycopy(pcm, evenLength - capacity, buf, 0, capacity)
            writePos = 0
            filled = capacity
            return
        }
        val firstChunk = minOf(evenLength, capacity - writePos)
        System.arraycopy(pcm, 0, buf, writePos, firstChunk)
        val remaining = evenLength - firstChunk
        if (remaining > 0) {
            System.arraycopy(pcm, firstChunk, buf, 0, remaining)
        }
        writePos = (writePos + evenLength) % capacity
        filled = minOf(capacity, filled + evenLength)
    }

    fun snapshot(clearAfter: Boolean = false): PcmSnapshot? {
        val buf = buffer ?: return null
        val size = filled
        val rate = sampleRateHz
        if (size <= 0 || rate <= 0) return null
        val out = ByteArray(size)
        if (size < buf.size) {
            System.arraycopy(buf, 0, out, 0, size)
        } else {
            val tail = buf.size - writePos
            System.arraycopy(buf, writePos, out, 0, tail)
            if (writePos > 0) {
                System.arraycopy(buf, 0, out, tail, writePos)
            }
        }
        if (clearAfter) clear()
        val ms = size.toLong() * 1000L / (rate.toLong() * 2L)
        return PcmSnapshot(pcmBytes = out, sampleRateHz = rate, durationMs = ms)
    }

    companion object {
        const val DEFAULT_DURATION_MS = 3_200L

        internal fun capacityBytes(sampleRateHz: Int, durationMs: Long): Int {
            val raw = (sampleRateHz.toLong() * 2L * durationMs / 1000L).toInt().coerceAtLeast(2)
            return raw and 1.inv()
        }
    }
}

/**
 * Developer-only wake-word trigger audio and metadata recorder.
 *
 * Disabled by default. When enabled, captures the pre-trigger PCM ring buffer (matching the stream
 * consumed by the wake-word engine), paired JSON metadata, optional model-weight snapshot, and
 * post-call outcome without recording conversation text.
 */
internal class WakeCaptureRecorder(
    private val rootDir: File,
    private val wakeStoreFile: File,
    private val scope: CoroutineScope,
    initialConfig: WakeCaptureConfig = WakeCaptureConfig(),
    writerDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val clock: Clock = Clock.systemUTC(),
    durationMs: Long = PcmRingBuffer.DEFAULT_DURATION_MS,
) {
    private val capturesDir = File(rootDir, "captures")
    private val modelsDir = File(rootDir, "models")
    private val configRef = AtomicReference(initialConfig.normalized())
    private val ring = PcmRingBuffer(durationMs = durationMs)
    private val sequence = AtomicInteger(0)
    private val ioDispatcher = writerDispatcher
    private val ioLock = Any()

    val config: WakeCaptureConfig get() = configRef.get()
    val isRingAllocatedForTest: Boolean get() = ring.isAllocated

    fun updateConfig(next: WakeCaptureConfig): WakeCaptureConfig {
        val normalized = next.normalized()
        configRef.set(normalized)
        scope.launch(ioDispatcher) {
            enforceRetentionSync(normalized.maxEntries)
        }
        return normalized
    }

    fun shouldRecord(triggerSource: String, wakeMode: String): Boolean {
        val cfg = configRef.get()
        if (!cfg.enabled) return false
        if (triggerSource == SOURCE_LIVE_TEST && !cfg.includeLiveTest) return false
        if (wakeMode == MODE_STANDARD && !cfg.includeStandard) return false
        return true
    }

    /** Called exclusively from the audio capture loop thread. */
    fun onAudioFrame(
        nativePcm: ByteArray,
        nativeSampleRateHz: Int,
        pcm24k: ByteArray,
        eligibleForCapture: Boolean,
    ) {
        val cfg = configRef.get()
        if (!cfg.enabled) {
            if (ring.isAllocated) ring.release()
            return
        }
        if (!eligibleForCapture) {
            ring.clear()
            return
        }
        val (pcm, rateHz) = selectEngineInputStream(nativePcm, nativeSampleRateHz, pcm24k)
        ring.append(pcm, rateHz)
    }

    /** Called exclusively from the audio capture loop thread when the audio stream resets or pauses. */
    fun resetRing() {
        if (!configRef.get().enabled) {
            if (ring.isAllocated) ring.release()
        } else {
            ring.clear()
        }
    }

    /**
     * Snapshots the pre-trigger PCM on the audio thread and queues non-blocking disk persistence.
     * Returns the capture ID when queued, or null when disabled/filtered/empty.
     */
    fun captureTrigger(trigger: WakeCaptureTrigger): String? {
        val cfg = configRef.get()
        if (!shouldRecord(trigger.triggerSource, trigger.wakeMode)) return null
        val snapshot = ring.snapshot(clearAfter = true) ?: return null
        val now = clock.instant()
        val id = nextCaptureId(now)
        val initialCallStarted = if (trigger.triggerSource == SOURCE_LIVE_TEST) false else null
        scope.launch(ioDispatcher) {
            writeCaptureSync(
                id = id,
                capturedAt = now,
                trigger = trigger,
                snapshot = snapshot,
                initialCallStarted = initialCallStarted,
                maxEntries = cfg.maxEntries,
            )
        }
        return id
    }

    fun recordCallOutcome(
        captureId: String,
        started: Boolean,
        endReason: String? = null,
        durationMs: Long? = null,
    ): Job = scope.launch(ioDispatcher) {
        updateCallOutcomeSync(captureId, started, endReason, durationMs)
    }

    fun clearAll(): Job = scope.launch(ioDispatcher) {
        clearAllSync()
    }

    fun clearAllBlocking() {
        synchronized(ioLock) { clearAllSync() }
    }

    fun stats(): WakeCaptureStats = synchronized(ioLock) {
        val cfg = configRef.get()
        val ids = collectEntryIds(capturesDir)
        val total = directoryBytes(capturesDir) + directoryBytes(modelsDir)
        WakeCaptureStats(config = cfg, entryCount = ids.size, totalBytes = total)
    }

    private fun nextCaptureId(now: Instant): String {
        val stamp = ID_FORMATTER.format(now)
        val seq = (sequence.incrementAndGet() and 0x7FFFFFFF) % 10_000
        return "${stamp}_${seq.toString().padStart(4, '0')}"
    }

    private fun writeCaptureSync(
        id: String,
        capturedAt: Instant,
        trigger: WakeCaptureTrigger,
        snapshot: PcmSnapshot,
        initialCallStarted: Boolean?,
        maxEntries: Int,
    ) = synchronized(ioLock) {
        try {
            capturesDir.mkdirs()
            val modelSha = if (trigger.wakeMode == MODE_CUSTOM && trigger.profileNumber != null) {
                snapshotModelWeightsSync(trigger.profileNumber)
            } else {
                null
            }
            val wavFile = File(capturesDir, "$id.wav")
            val jsonFile = File(capturesDir, "$id.json")
            writeAtomic(wavFile, encodePcm16MonoWav(snapshot.pcmBytes, snapshot.sampleRateHz))
            val meta = JSONObject()
                .put("id", id)
                .put("captured_at_utc", capturedAt.toString())
                .put("trigger_source", trigger.triggerSource)
                .put("wake_mode", trigger.wakeMode)
                .put("profile_number", trigger.profileNumber ?: JSONObject.NULL)
                .put("profile_name", trigger.profileName ?: JSONObject.NULL)
                .put("speaker_count", trigger.speakerCount ?: JSONObject.NULL)
                .put("similar_phrase_count", trigger.similarPhraseCount ?: JSONObject.NULL)
                .put("household_sound_count", trigger.householdSoundCount ?: JSONObject.NULL)
                .put("threshold", trigger.threshold)
                .put("recommended_threshold", trigger.recommendedThreshold ?: JSONObject.NULL)
                .put("sensitivity_level", trigger.sensitivityLevel ?: JSONObject.NULL)
                .put("decision_score", trigger.decisionScore.toDouble())
                .put("peak_score", trigger.peakScore.toDouble())
                .put("sample_rate_hz", snapshot.sampleRateHz)
                .put("native_sample_rate_hz", trigger.nativeSampleRateHz)
                .put("duration_ms", snapshot.durationMs)
                .put("auto_gain_scale", trigger.autoGainScale)
                .put("model_weights_sha256", modelSha ?: JSONObject.NULL)
                .put("app_version", trigger.appVersion)
                .put("custom_wake_version", trigger.customWakeVersion)
                .put("call_started", initialCallStarted ?: JSONObject.NULL)
                .put("call_end_reason", JSONObject.NULL)
                .put("call_duration_ms", JSONObject.NULL)
            writeAtomic(jsonFile, (meta.toString(2) + "\n").encodeToByteArray())
            enforceRetentionSync(maxEntries)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save wake capture $id: ${e.message}")
        }
    }

    private fun updateCallOutcomeSync(
        captureId: String,
        started: Boolean,
        endReason: String?,
        durationMs: Long?,
    ) = synchronized(ioLock) {
        val jsonFile = File(capturesDir, "$captureId.json")
        if (!jsonFile.isFile) return@synchronized
        try {
            val meta = JSONObject(jsonFile.readText(Charsets.UTF_8))
            meta.put("call_started", started)
            meta.put("call_end_reason", endReason ?: JSONObject.NULL)
            meta.put("call_duration_ms", durationMs?.coerceAtLeast(0L) ?: JSONObject.NULL)
            writeAtomic(jsonFile, (meta.toString(2) + "\n").encodeToByteArray())
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update wake capture outcome $captureId: ${e.message}")
        }
    }

    private fun snapshotModelWeightsSync(profileNumber: Int): String? {
        if (!wakeStoreFile.isFile) return null
        return try {
            val root = JSONObject(wakeStoreFile.readText(Charsets.UTF_8))
            val profiles = root.optJSONArray("profiles") ?: return null
            var modelObj: JSONObject? = null
            for (i in 0 until profiles.length()) {
                val p = profiles.optJSONObject(i) ?: continue
                if (p.optInt("modelNumber", -1) == profileNumber) {
                    modelObj = p.optJSONObject("model")
                    break
                }
            }
            if (modelObj == null) return null
            val payload = modelObj.toString().encodeToByteArray()
            val sha = sha256Hex(payload)
            modelsDir.mkdirs()
            val target = File(modelsDir, "$sha.json")
            if (!target.isFile) {
                writeAtomic(target, payload)
            }
            sha
        } catch (e: Exception) {
            Log.w(TAG, "Failed to snapshot model weights: ${e.message}")
            null
        }
    }

    private fun enforceRetentionSync(maxEntries: Int) = synchronized(ioLock) {
        if (!capturesDir.isDirectory) return@synchronized
        cleanupTempFiles(capturesDir)
        cleanupTempFiles(modelsDir)

        val ids = collectEntryIds(capturesDir)
        val excess = ids.size - maxEntries
        if (excess > 0) {
            for (i in 0 until excess) {
                val oldId = ids[i]
                File(capturesDir, "$oldId.wav").delete()
                File(capturesDir, "$oldId.json").delete()
            }
        }
        pruneUnreferencedModelsSync()
    }

    private fun pruneUnreferencedModelsSync() {
        val modelFiles = modelsDir.listFiles() ?: return
        if (modelFiles.isEmpty()) return
        val referenced = HashSet<String>()
        val jsonFiles = capturesDir.listFiles { _, name -> name.endsWith(".json") }.orEmpty()
        for (file in jsonFiles) {
            runCatching {
                val sha = JSONObject(file.readText(Charsets.UTF_8)).optString("model_weights_sha256", "")
                if (sha.isNotEmpty() && sha != "null") referenced.add(sha)
            }
        }
        for (file in modelFiles) {
            if (!file.isFile) continue
            val name = file.name
            if (!name.endsWith(".json")) {
                file.delete()
                continue
            }
            val hash = name.removeSuffix(".json")
            if (hash !in referenced) {
                file.delete()
            }
        }
    }

    private fun clearAllSync() = synchronized(ioLock) {
        deleteChildren(capturesDir)
        deleteChildren(modelsDir)
    }

    companion object {
        private const val TAG = "EchoMuse"
        const val SOURCE_STANDBY = "standby"
        const val SOURCE_LIVE_TEST = "live_test"
        const val MODE_CUSTOM = "custom"
        const val MODE_STANDARD = "standard"

        private val ID_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS'Z'").withZone(ZoneOffset.UTC)

        internal fun selectEngineInputStream(
            nativePcm: ByteArray,
            nativeSampleRateHz: Int,
            pcm24k: ByteArray,
        ): Pair<ByteArray, Int> =
            if (nativeSampleRateHz == 16_000) nativePcm to 16_000 else pcm24k to 24_000

        internal fun encodePcm16MonoWav(pcmBytes: ByteArray, sampleRateHz: Int): ByteArray {
            require(pcmBytes.size % 2 == 0) { "PCM16 byte count must be even" }
            require(sampleRateHz > 0) { "Sample rate must be positive" }
            val byteRate = sampleRateHz * 2
            val out = ByteArray(44 + pcmBytes.size)
            val header = ByteBuffer.wrap(out, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".encodeToByteArray())
            header.putInt(36 + pcmBytes.size)
            header.put("WAVEfmt ".encodeToByteArray())
            header.putInt(16) // PCM fmt chunk size
            header.putShort(1) // AudioFormat = PCM
            header.putShort(1) // NumChannels = Mono
            header.putInt(sampleRateHz)
            header.putInt(byteRate)
            header.putShort(2) // BlockAlign
            header.putShort(16) // BitsPerSample
            header.put("data".encodeToByteArray())
            header.putInt(pcmBytes.size)
            System.arraycopy(pcmBytes, 0, out, 44, pcmBytes.size)
            return out
        }

        private fun writeAtomic(target: File, bytes: ByteArray) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            try {
                FileOutputStream(tmp).use { fos ->
                    fos.write(bytes)
                    fos.fd.sync()
                }
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } finally {
                tmp.delete()
            }
        }

        private fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val chars = CharArray(digest.size * 2)
            val hex = "0123456789abcdef"
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                chars[i * 2] = hex[v ushr 4]
                chars[i * 2 + 1] = hex[v and 0x0F]
            }
            return String(chars)
        }

        private fun collectEntryIds(dir: File): List<String> {
            val files = dir.listFiles() ?: return emptyList()
            val ids = sortedSetOf<String>()
            for (f in files) {
                if (!f.isFile) continue
                val name = f.name
                when {
                    name.endsWith(".json") -> ids.add(name.removeSuffix(".json"))
                    name.endsWith(".wav") -> ids.add(name.removeSuffix(".wav"))
                }
            }
            return ids.toList()
        }

        private fun cleanupTempFiles(dir: File) {
            val files = dir.listFiles() ?: return
            for (f in files) {
                if (f.isFile && f.name.endsWith(".tmp")) f.delete()
            }
        }

        private fun directoryBytes(dir: File): Long {
            val files = dir.listFiles() ?: return 0L
            var sum = 0L
            for (f in files) {
                if (f.isFile) sum += f.length()
            }
            return sum
        }

        private fun deleteChildren(dir: File) {
            val files = dir.listFiles() ?: return
            for (f in files) {
                if (f.isFile) f.delete()
            }
        }
    }
}
