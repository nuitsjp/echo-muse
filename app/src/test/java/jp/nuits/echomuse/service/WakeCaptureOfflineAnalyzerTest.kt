package jp.nuits.echomuse.service

import jp.nuits.echomuse.customwake.CustomWakeModel
import jp.nuits.echomuse.customwake.WakeAssetLoader
import jp.nuits.echomuse.customwake.WakeEngine
import jp.nuits.echomuse.customwake.WakeStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.time.Instant
import java.util.Base64
import java.util.Locale

internal data class DecodedWav(
    val sampleRateHz: Int,
    val pcmBytes: ByteArray,
) {
    val durationMs: Long get() = pcmBytes.size.toLong() * 1000L / (sampleRateHz.toLong() * 2L)
}

internal data class AnalyzedCaptureEntry(
    val id: String,
    val capturedAtUtc: String,
    val triggerSource: String,
    val wakeMode: String,
    val profileName: String?,
    val recordedThreshold: Int,
    val recordedDecisionScore: Double,
    val recordedPeakScore: Double,
    val sampleRateHz: Int,
    val durationMs: Long,
    val autoGainScale: Double,
    val callStarted: Boolean?,
    val callEndReason: String?,
    val callDurationMs: Long?,
    val inferredCategory: String,
    val modelWeightsSha256: String?,
    val replayAvailable: Boolean,
    val replayMaxDecision: Float?,
    val replayPeak: Float?,
    val replayDetectedAtRecorded: Boolean?,
    val vadBlockedAtRecorded: Boolean?,
    val headMaxDecisions: List<Float>,
    val thresholdHits: Map<Int, Boolean>,
)

internal data class CaptureAnalysisReport(
    val capturesDir: File,
    val thresholds: List<Int>,
    val entries: List<AnalyzedCaptureEntry>,
    val reportJsonFile: File,
    val summaryCsvFile: File,
)

internal object WakeCaptureOfflineAnalyzer {
    const val CATEGORY_FALSE_ACCEPT_SILENCE = "likely_false_accept"
    const val CATEGORY_FALSE_ACCEPT_QUICK_HANGUP = "likely_false_accept_quick_hangup"
    const val CATEGORY_COMPLETED_CALL = "completed_call"
    const val CATEGORY_LIVE_TEST = "live_test"
    const val CATEGORY_UNCLASSIFIED = "unclassified"

    fun defaultAssetLoader(): WakeAssetLoader {
        val dirs = listOfNotNull(
            System.getProperty("echomuse.mergedWakeAssetsDir")?.let(::File),
            System.getProperty("echomuse.generatedWakeAssetsDir")?.let(::File),
            File("build/intermediates/assets/debug/mergeDebugAssets/wake"),
            File("app/build/intermediates/assets/debug/mergeDebugAssets/wake"),
            File("build/generated/wakeAssets/wake"),
            File("app/build/generated/wakeAssets/wake"),
        )
        return WakeAssetLoader { name ->
            val found = dirs.asSequence().map { File(it, name) }.firstOrNull { it.isFile }
                ?: WakeCaptureOfflineAnalyzer::class.java.classLoader
                    ?.getResourceAsStream("assets/wake/$name")
                    ?.use { return@WakeAssetLoader it.readBytes() }
                ?: error("Missing wake asset '$name' in ${dirs.map { it.absolutePath }}")
            found.readBytes()
        }
    }

    fun inferCategory(
        triggerSource: String,
        callStarted: Boolean?,
        callEndReason: String?,
        callDurationMs: Long?,
    ): String = when {
        triggerSource == WakeCaptureRecorder.SOURCE_LIVE_TEST -> CATEGORY_LIVE_TEST
        callEndReason == "no_speech" || callEndReason == "idle_timeout" -> CATEGORY_FALSE_ACCEPT_SILENCE
        callEndReason == "user_hangup" && (callDurationMs ?: Long.MAX_VALUE) < 4_000L ->
            CATEGORY_FALSE_ACCEPT_QUICK_HANGUP
        callStarted == true && !callEndReason.isNullOrBlank() -> CATEGORY_COMPLETED_CALL
        else -> CATEGORY_UNCLASSIFIED
    }

    fun decodePcm16MonoWav(wavBytes: ByteArray): DecodedWav {
        require(wavBytes.size >= 44) { "WAV too short (${wavBytes.size} bytes)" }
        val buf = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
        val riff = ByteArray(4).also { buf.get(it) }.decodeToString()
        buf.int // riff chunk size
        val wave = ByteArray(4).also { buf.get(it) }.decodeToString()
        require(riff == "RIFF" && wave == "WAVE") { "Not a RIFF/WAVE file" }

        var sampleRate = 0
        var channels = 0
        var bitsPerSample = 0
        var audioFormat = 0
        while (buf.remaining() >= 8) {
            val chunkId = ByteArray(4).also { buf.get(it) }.decodeToString()
            val chunkSize = buf.int
            require(chunkSize >= 0 && chunkSize <= buf.remaining()) { "Invalid WAV chunk '$chunkId' size=$chunkSize" }
            val chunkStart = buf.position()
            if (chunkId == "fmt ") {
                require(chunkSize >= 16) { "WAV fmt chunk too small" }
                audioFormat = buf.short.toInt() and 0xFFFF
                channels = buf.short.toInt() and 0xFFFF
                sampleRate = buf.int
                buf.int // byteRate
                buf.short // blockAlign
                bitsPerSample = buf.short.toInt() and 0xFFFF
            } else if (chunkId == "data") {
                require(audioFormat == 1 && channels == 1 && bitsPerSample == 16 && sampleRate > 0) {
                    "Expected PCM16LE mono WAV, got fmt=$audioFormat ch=$channels bits=$bitsPerSample sr=$sampleRate"
                }
                val evenSize = chunkSize and 1.inv()
                val pcm = ByteArray(evenSize)
                buf.get(pcm)
                return DecodedWav(sampleRateHz = sampleRate, pcmBytes = pcm)
            }
            val padded = chunkSize + (chunkSize and 1)
            buf.position((chunkStart + padded).coerceAtMost(buf.limit()))
        }
        error("Missing data chunk in WAV")
    }

    private fun loadModelFromJson(modelJson: JSONObject, threshold: Int, tempDir: File): CustomWakeModel {
        val copy = JSONObject(modelJson.toString()).put("threshold", threshold.coerceIn(5, 99))
        val profile = JSONObject()
            .put("modelNumber", 1)
            .put("name", "Replay")
            .put("nextMember", 2)
            .put("speakers", JSONArray())
            .put("similarPhrases", JSONArray())
            .put("model", copy)
            .put("threshold", threshold.coerceIn(5, 99))
        val lib = JSONObject()
            .put("nextModel", 2)
            .put("activeNumber", 1)
            .put("extractor", copy.optString("extractor", "oww-0.5.1-24k-v1"))
            .put("householdSounds", JSONArray())
            .put("profiles", JSONArray().put(profile))
        val storeFile = File(tempDir, "replay-store-${System.nanoTime()}.json")
        try {
            storeFile.writeText(lib.toString(), Charsets.UTF_8)
            val store = WakeStore(storeFile)
            check(!store.loadFailed) { "Failed to parse CustomWakeModel via WakeStore" }
            return checkNotNull(store.library.active?.model)
        } finally {
            storeFile.delete()
        }
    }

    private fun splitSingleHeadModels(modelJson: JSONObject, tempDir: File): List<CustomWakeModel> {
        val heads = modelJson.optJSONArray("heads") ?: return listOf(loadModelFromJson(modelJson, 50, tempDir))
        return List(heads.length()) { idx ->
            val single = JSONObject()
                .put("version", 3)
                .put("extractor", modelJson.optString("extractor", "oww-0.5.1-24k-v1"))
                .put("threshold", 50)
                .put("center", modelJson.getString("center"))
                .put("scale", modelJson.getString("scale"))
                .put("heads", JSONArray().put(heads.getJSONObject(idx)))
            loadModelFromJson(single, 50, tempDir)
        }
    }

    private data class ReplayPassResult(
        val detected: Boolean,
        val maxDecision: Float,
        val maxPeak: Float,
    )

    private fun replayWavAgainstModel(
        engine: WakeEngine,
        model: CustomWakeModel,
        thresholdPercent: Int,
        wav: DecodedWav,
    ): ReplayPassResult {
        // 40 ms frames matching AndroidMic24kCapture (1,280 bytes at 16 kHz; 1,920 bytes at 24 kHz)
        val frameBytes = ((wav.sampleRateHz * 2 * 40) / 1000).coerceAtLeast(2) and 1.inv()
        engine.createAudioSession().use { session ->
            session.selectModel(model, thresholdPercent)
            session.reset()
            var detected = false
            var maxDecision = 0f
            var maxPeak = 0f
            var offset = 0
            while (offset < wav.pcmBytes.size) {
                val end = minOf(wav.pcmBytes.size, offset + frameBytes)
                val chunk = wav.pcmBytes.copyOfRange(offset, end)
                val res = if (wav.sampleRateHz == 16_000) {
                    session.feedPcm(nativePcm = chunk, nativeSampleRate = 16_000, pcm24k = ByteArray(0))
                } else {
                    session.feedPcm(nativePcm = chunk, nativeSampleRate = wav.sampleRateHz, pcm24k = chunk)
                }
                if (res.decisionScore > maxDecision) maxDecision = res.decisionScore
                if (res.peakScore > maxPeak) maxPeak = res.peakScore
                if (res.detected) detected = true
                offset = end
            }
            return ReplayPassResult(detected = detected, maxDecision = maxDecision, maxPeak = maxPeak)
        }
    }

    fun analyzeDirectory(
        capturesRoot: File,
        outDir: File = capturesRoot,
        assetLoader: WakeAssetLoader = defaultAssetLoader(),
        thresholds: List<Int> = listOf(60, 70, 75, 80, 85, 90),
    ): CaptureAnalysisReport {
        val sortedThresholds = thresholds.map { it.coerceIn(5, 99) }.distinct().sorted()
        val capturesDir = File(capturesRoot, "captures")
        val modelsDir = File(capturesRoot, "models")
        val jsonFiles = capturesDir.listFiles { _, name -> name.endsWith(".json") }
            ?.sortedBy { it.name }
            .orEmpty()

        val workDir = Files.createTempDirectory("wake-offline-analyzer").toFile()
        val entries = ArrayList<AnalyzedCaptureEntry>(jsonFiles.size)
        try {
            val dummyStore = WakeStore(File(workDir, "engine-store.json"))
            WakeEngine(store = dummyStore, assetLoader = assetLoader).use { engine ->
                engine.verifyRequiredAssets()
                val modelJsonCache = HashMap<String, JSONObject>()

                for (jf in jsonFiles) {
                    val meta = JSONObject(jf.readText(Charsets.UTF_8))
                    val id = meta.optString("id", jf.name.removeSuffix(".json"))
                    val wavFile = File(capturesDir, "$id.wav")
                    if (!wavFile.isFile) continue
                    val wav = decodePcm16MonoWav(wavFile.readBytes())

                    val triggerSource = meta.optString("trigger_source", "standby")
                    val wakeMode = meta.optString("wake_mode", "custom")
                    val profileName = if (meta.isNull("profile_name")) null else meta.optString("profile_name")
                    val recThresh = meta.optInt("threshold", 85)
                    val recDecision = meta.optDouble("decision_score", 0.0)
                    val recPeak = meta.optDouble("peak_score", 0.0)
                    val autoGain = meta.optDouble("auto_gain_scale", 1.0)
                    val callStarted = if (meta.isNull("call_started")) null else meta.optBoolean("call_started")
                    val callReason = if (meta.isNull("call_end_reason")) null else meta.optString("call_end_reason")
                    val callDur = if (meta.isNull("call_duration_ms")) null else meta.optLong("call_duration_ms")
                    val sha = if (meta.isNull("model_weights_sha256")) null else meta.optString("model_weights_sha256")
                    val category = inferCategory(triggerSource, callStarted, callReason, callDur)

                    val modelJson = if (wakeMode == WakeCaptureRecorder.MODE_CUSTOM && !sha.isNullOrBlank()) {
                        modelJsonCache.getOrPut(sha) {
                            val mf = File(modelsDir, "$sha.json")
                            if (mf.isFile) JSONObject(mf.readText(Charsets.UTF_8)) else JSONObject()
                        }.takeIf { it.length() > 0 }
                    } else {
                        null
                    }

                    if (modelJson != null) {
                        val ensembleModel = loadModelFromJson(modelJson, recThresh, workDir)
                        val recordedPass = replayWavAgainstModel(engine, ensembleModel, recThresh, wav)
                        val headModels = splitSingleHeadModels(modelJson, workDir)
                        val headScores = headModels.map { hm ->
                            replayWavAgainstModel(engine, hm, 99, wav).maxDecision
                        }
                        val sweep = LinkedHashMap<Int, Boolean>()
                        for (th in sortedThresholds) {
                            sweep[th] = replayWavAgainstModel(engine, ensembleModel, th, wav).detected
                        }
                        val vadBlocked = recordedPass.maxDecision > (recThresh / 100f) && !recordedPass.detected
                        entries.add(
                            AnalyzedCaptureEntry(
                                id = id,
                                capturedAtUtc = meta.optString("captured_at_utc", ""),
                                triggerSource = triggerSource,
                                wakeMode = wakeMode,
                                profileName = profileName,
                                recordedThreshold = recThresh,
                                recordedDecisionScore = recDecision,
                                recordedPeakScore = recPeak,
                                sampleRateHz = wav.sampleRateHz,
                                durationMs = wav.durationMs,
                                autoGainScale = autoGain,
                                callStarted = callStarted,
                                callEndReason = callReason,
                                callDurationMs = callDur,
                                inferredCategory = category,
                                modelWeightsSha256 = sha,
                                replayAvailable = true,
                                replayMaxDecision = recordedPass.maxDecision,
                                replayPeak = recordedPass.maxPeak,
                                replayDetectedAtRecorded = recordedPass.detected,
                                vadBlockedAtRecorded = vadBlocked,
                                headMaxDecisions = headScores,
                                thresholdHits = sweep,
                            ),
                        )
                    } else {
                        entries.add(
                            AnalyzedCaptureEntry(
                                id = id,
                                capturedAtUtc = meta.optString("captured_at_utc", ""),
                                triggerSource = triggerSource,
                                wakeMode = wakeMode,
                                profileName = profileName,
                                recordedThreshold = recThresh,
                                recordedDecisionScore = recDecision,
                                recordedPeakScore = recPeak,
                                sampleRateHz = wav.sampleRateHz,
                                durationMs = wav.durationMs,
                                autoGainScale = autoGain,
                                callStarted = callStarted,
                                callEndReason = callReason,
                                callDurationMs = callDur,
                                inferredCategory = category,
                                modelWeightsSha256 = sha,
                                replayAvailable = false,
                                replayMaxDecision = null,
                                replayPeak = null,
                                replayDetectedAtRecorded = null,
                                vadBlockedAtRecorded = null,
                                headMaxDecisions = emptyList(),
                                thresholdHits = emptyMap(),
                            ),
                        )
                    }
                }
            }
        } finally {
            workDir.deleteRecursively()
        }

        outDir.mkdirs()
        val reportJsonFile = File(outDir, "analysis-report.json")
        val summaryCsvFile = File(outDir, "analysis-summary.csv")
        writeOutputs(entries, sortedThresholds, reportJsonFile, summaryCsvFile)
        return CaptureAnalysisReport(
            capturesDir = capturesRoot,
            thresholds = sortedThresholds,
            entries = entries,
            reportJsonFile = reportJsonFile,
            summaryCsvFile = summaryCsvFile,
        )
    }

    private fun writeOutputs(
        entries: List<AnalyzedCaptureEntry>,
        thresholds: List<Int>,
        jsonOut: File,
        csvOut: File,
    ) {
        val byCategory = entries.groupBy { it.inferredCategory }
        val categoryJson = JSONObject()
        for ((cat, list) in byCategory.entries.sortedBy { it.key }) {
            val scores = list.mapNotNull { it.replayMaxDecision ?: it.recordedDecisionScore.toFloat() }.sorted()
            val median = if (scores.isEmpty()) 0f else scores[scores.size / 2]
            categoryJson.put(
                cat,
                JSONObject()
                    .put("count", list.size)
                    .put("min_score", scores.firstOrNull()?.toDouble() ?: JSONObject.NULL)
                    .put("median_score", if (scores.isEmpty()) JSONObject.NULL else median.toDouble())
                    .put("max_score", scores.lastOrNull()?.toDouble() ?: JSONObject.NULL),
            )
        }

        val sweepArray = JSONArray()
        for (th in thresholds) {
            val replayEntries = entries.filter { it.replayAvailable }
            val completed = replayEntries.filter { it.inferredCategory == CATEGORY_COMPLETED_CALL }
            val falseAccepts = replayEntries.filter {
                it.inferredCategory == CATEGORY_FALSE_ACCEPT_SILENCE ||
                    it.inferredCategory == CATEGORY_FALSE_ACCEPT_QUICK_HANGUP
            }
            val liveTests = replayEntries.filter { it.inferredCategory == CATEGORY_LIVE_TEST }
            sweepArray.put(
                JSONObject()
                    .put("threshold", th)
                    .put("total_replayed", replayEntries.size)
                    .put("total_triggered", replayEntries.count { it.thresholdHits[th] == true })
                    .put("completed_call_total", completed.size)
                    .put("completed_call_kept", completed.count { it.thresholdHits[th] == true })
                    .put("likely_false_accept_total", falseAccepts.size)
                    .put("likely_false_accept_remaining", falseAccepts.count { it.thresholdHits[th] == true })
                    .put("live_test_total", liveTests.size)
                    .put("live_test_kept", liveTests.count { it.thresholdHits[th] == true }),
            )
        }

        val entryArray = JSONArray()
        for (e in entries) {
            val thObj = JSONObject()
            for ((k, v) in e.thresholdHits) thObj.put(k.toString(), v)
            entryArray.put(
                JSONObject()
                    .put("id", e.id)
                    .put("captured_at_utc", e.capturedAtUtc)
                    .put("inferred_category", e.inferredCategory)
                    .put("trigger_source", e.triggerSource)
                    .put("wake_mode", e.wakeMode)
                    .put("profile_name", e.profileName ?: JSONObject.NULL)
                    .put("recorded_threshold", e.recordedThreshold)
                    .put("recorded_decision_score", e.recordedDecisionScore)
                    .put("recorded_peak_score", e.recordedPeakScore)
                    .put("call_started", e.callStarted ?: JSONObject.NULL)
                    .put("call_end_reason", e.callEndReason ?: JSONObject.NULL)
                    .put("call_duration_ms", e.callDurationMs ?: JSONObject.NULL)
                    .put("sample_rate_hz", e.sampleRateHz)
                    .put("duration_ms", e.durationMs)
                    .put("auto_gain_scale", e.autoGainScale)
                    .put("replay_available", e.replayAvailable)
                    .put("replay_max_decision", e.replayMaxDecision?.toDouble() ?: JSONObject.NULL)
                    .put("replay_peak", e.replayPeak?.toDouble() ?: JSONObject.NULL)
                    .put("replay_detected_at_recorded", e.replayDetectedAtRecorded ?: JSONObject.NULL)
                    .put("vad_blocked_at_recorded", e.vadBlockedAtRecorded ?: JSONObject.NULL)
                    .put("head_max_decisions", JSONArray(e.headMaxDecisions.map { it.toDouble() }))
                    .put("threshold_hits", thObj),
            )
        }

        val root = JSONObject()
            .put("total_entries", entries.size)
            .put("categories", categoryJson)
            .put("threshold_sweep", sweepArray)
            .put("entries", entryArray)
        jsonOut.writeText(root.toString(2) + "\n", Charsets.UTF_8)

        val csv = StringBuilder()
        val thHeaders = thresholds.joinToString(",") { "hit_$it" }
        csv.append("id,captured_at_utc,category,source,mode,rec_thresh,rec_score,replay_score,replay_peak,vad_blocked,call_end_reason,call_duration_ms,head_scores")
        if (thHeaders.isNotEmpty()) csv.append(',').append(thHeaders)
        csv.append('\n')
        for (e in entries) {
            val headsStr = e.headMaxDecisions.joinToString("|") { String.format(Locale.ROOT, "%.3f", it) }
            csv.append(e.id).append(',')
                .append(e.capturedAtUtc).append(',')
                .append(e.inferredCategory).append(',')
                .append(e.triggerSource).append(',')
                .append(e.wakeMode).append(',')
                .append(e.recordedThreshold).append(',')
                .append(String.format(Locale.ROOT, "%.3f", e.recordedDecisionScore)).append(',')
                .append(e.replayMaxDecision?.let { String.format(Locale.ROOT, "%.3f", it) }.orEmpty()).append(',')
                .append(e.replayPeak?.let { String.format(Locale.ROOT, "%.3f", it) }.orEmpty()).append(',')
                .append(e.vadBlockedAtRecorded?.toString().orEmpty()).append(',')
                .append(e.callEndReason.orEmpty()).append(',')
                .append(e.callDurationMs?.toString().orEmpty()).append(',')
                .append(headsStr)
            for (th in thresholds) {
                csv.append(',').append(e.thresholdHits[th]?.toString().orEmpty())
            }
            csv.append('\n')
        }
        csvOut.writeText(csv.toString(), Charsets.UTF_8)
    }

    fun formatConsoleSummary(report: CaptureAnalysisReport): String {
        val sb = StringBuilder()
        sb.appendLine("=== Wake Capture Offline Analysis (${report.entries.size} entries) ===")
        if (report.entries.isEmpty()) {
            sb.appendLine("No capture entries found in ${File(report.capturesDir, "captures").absolutePath}")
            return sb.toString()
        }
        val byCat = report.entries.groupBy { it.inferredCategory }
        sb.appendLine("Category breakdown:")
        for ((cat, list) in byCat.entries.sortedBy { it.key }) {
            val scores = list.map { it.replayMaxDecision ?: it.recordedDecisionScore.toFloat() }.sorted()
            sb.appendLine(
                String.format(
                    Locale.ROOT,
                    "  %-32s count=%3d  min=%.3f  med=%.3f  max=%.3f",
                    cat,
                    list.size,
                    scores.first(),
                    scores[scores.size / 2],
                    scores.last(),
                ),
            )
        }
        sb.appendLine()
        sb.appendLine("Threshold sweep (replayed entries with model weights):")
        sb.appendLine("  Thresh | Completed kept | Likely false-accept remaining | Live-test kept")
        for (th in report.thresholds) {
            val replayed = report.entries.filter { it.replayAvailable }
            val comp = replayed.filter { it.inferredCategory == CATEGORY_COMPLETED_CALL }
            val fa = replayed.filter {
                it.inferredCategory == CATEGORY_FALSE_ACCEPT_SILENCE ||
                    it.inferredCategory == CATEGORY_FALSE_ACCEPT_QUICK_HANGUP
            }
            val lt = replayed.filter { it.inferredCategory == CATEGORY_LIVE_TEST }
            sb.appendLine(
                String.format(
                    Locale.ROOT,
                    "   0.%02d  |   %3d / %-3d    |          %3d / %-3d            |   %3d / %-3d",
                    th,
                    comp.count { it.thresholdHits[th] == true },
                    comp.size,
                    fa.count { it.thresholdHits[th] == true },
                    fa.size,
                    lt.count { it.thresholdHits[th] == true },
                    lt.size,
                ),
            )
        }
        sb.appendLine()
        sb.appendLine("Report JSON: ${report.reportJsonFile.absolutePath}")
        sb.appendLine("Summary CSV: ${report.summaryCsvFile.absolutePath}")
        return sb.toString()
    }
}

class WakeCaptureOfflineAnalyzerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun packFloatsBase64(values: FloatArray): String {
        val bytes = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asFloatBuffer().put(values)
        return Base64.getEncoder().encodeToString(bytes.array())
    }

    private fun makeConstantHeadJson(b2: Float): JSONObject = JSONObject()
        .put("pw", packFloatsBase64(FloatArray(96 * 16)))
        .put("pb", packFloatsBase64(FloatArray(16)))
        .put("w1", packFloatsBase64(FloatArray(256 * 32)))
        .put("b1", packFloatsBase64(FloatArray(32)))
        .put("w2", packFloatsBase64(FloatArray(32)))
        .put("b2", packFloatsBase64(floatArrayOf(b2)))

    @Test
    fun replaysCapturedWavAndComputesPerHeadAndThresholdSweepReport() {
        val root = File(temp.root, "wake-captures")
        val storeFile = File(temp.root, "family-wake.json")
        // 4 heads with distinct constant logits -> sigmoid(2.2)=0.900, sigmoid(1.8)=0.858, sigmoid(1.4)=0.802, sigmoid(3.0)=0.953
        // Upper-trimmed mean drops 0.953 -> (0.900 + 0.858 + 0.802) / 3 = 0.853
        val heads = JSONArray()
            .put(makeConstantHeadJson(2.2f))
            .put(makeConstantHeadJson(1.8f))
            .put(makeConstantHeadJson(1.4f))
            .put(makeConstantHeadJson(3.0f))
        val modelObj = JSONObject()
            .put("version", 3)
            .put("extractor", "oww-0.5.1-24k-v1")
            .put("threshold", 80)
            .put("center", packFloatsBase64(FloatArray(96)))
            .put("scale", packFloatsBase64(FloatArray(96) { 1f }))
            .put("heads", heads)
        val familyJson = JSONObject()
            .put("nextModel", 2)
            .put("activeNumber", 1)
            .put("extractor", "oww-0.5.1-24k-v1")
            .put("householdSounds", JSONArray())
            .put(
                "profiles",
                JSONArray().put(
                    JSONObject()
                        .put("modelNumber", 1)
                        .put("name", "テスト")
                        .put("nextMember", 2)
                        .put("speakers", JSONArray())
                        .put("similarPhrases", JSONArray())
                        .put("model", modelObj)
                        .put("threshold", 80),
                ),
            )
        storeFile.writeText(familyJson.toString(), Charsets.UTF_8)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val recorder = WakeCaptureRecorder(
                rootDir = root,
                wakeStoreFile = storeFile,
                scope = scope,
                initialConfig = WakeCaptureConfig(enabled = true),
                writerDispatcher = Dispatchers.Unconfined,
                durationMs = 1_600L,
            )
            // 1.6s of digital silence at 16 kHz -> Silero VAD classifies as non-speech (vadBlocked = true)
            val samples = ShortArray(16_000 * 16 / 10)
            val pcmBytes = ByteArray(samples.size * 2)
            ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)

            val baseTrigger = WakeCaptureTrigger(
                triggerSource = WakeCaptureRecorder.SOURCE_STANDBY,
                wakeMode = WakeCaptureRecorder.MODE_CUSTOM,
                profileNumber = 1,
                profileName = "テスト",
                speakerCount = 2,
                similarPhraseCount = 0,
                householdSoundCount = 3,
                threshold = 80,
                recommendedThreshold = 80,
                sensitivityLevel = 3,
                decisionScore = 0.853f,
                peakScore = 0.853f,
                nativeSampleRateHz = 16_000,
                autoGainScale = 1.0,
                appVersion = "v0.2.0",
                customWakeVersion = "v0.2.4",
            )

            recorder.onAudioFrame(pcmBytes, 16_000, ByteArray(0), eligibleForCapture = true)
            val id1 = recorder.captureTrigger(baseTrigger)!!
            recorder.recordCallOutcome(id1, started = true, endReason = "remote_end", durationMs = 15_000L)

            recorder.onAudioFrame(pcmBytes, 16_000, ByteArray(0), eligibleForCapture = true)
            val id2 = recorder.captureTrigger(baseTrigger)!!
            recorder.recordCallOutcome(id2, started = true, endReason = "no_speech", durationMs = 5_010L)

            val report = WakeCaptureOfflineAnalyzer.analyzeDirectory(
                capturesRoot = root,
                thresholds = listOf(75, 80, 90),
            )
            assertEquals(2, report.entries.size)
            assertTrue(report.reportJsonFile.isFile)
            assertTrue(report.summaryCsvFile.isFile)

            val first = report.entries[0]
            val second = report.entries[1]
            assertEquals(WakeCaptureOfflineAnalyzer.CATEGORY_COMPLETED_CALL, first.inferredCategory)
            assertEquals(WakeCaptureOfflineAnalyzer.CATEGORY_FALSE_ACCEPT_SILENCE, second.inferredCategory)
            assertTrue(first.replayAvailable)
            assertEquals(4, first.headMaxDecisions.size)
            assertEquals(0.853f, first.replayMaxDecision ?: 0f, 0.01f)
            assertEquals(0.900f, first.headMaxDecisions[0], 0.01f)
            assertEquals(0.953f, first.headMaxDecisions[3], 0.01f)
            assertEquals(true, first.vadBlockedAtRecorded)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun runCliAnalysisWhenSystemPropertyProvided() {
        val rawDir = System.getProperty("wake.captures.dir")?.trim().orEmpty()
        if (rawDir.isEmpty()) return
        val capturesDir = File(rawDir)
        require(capturesDir.exists()) { "Specified wake.captures.dir does not exist: ${capturesDir.absolutePath}" }
        val outDir = System.getProperty("wake.analysis.out")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
            ?: capturesDir
        val thresholds = System.getProperty("wake.analysis.thresholds")
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.takeIf { it.isNotEmpty() }
            ?: listOf(60, 70, 75, 80, 85, 90)
        val report = WakeCaptureOfflineAnalyzer.analyzeDirectory(
            capturesRoot = capturesDir,
            outDir = outDir,
            thresholds = thresholds,
        )
        println(WakeCaptureOfflineAnalyzer.formatConsoleSummary(report))
    }
}
