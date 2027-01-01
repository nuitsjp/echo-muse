package jp.nuits.echomuse.service

import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class WakeCaptureRecorderTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class MutableClock(var current: Instant) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant(): Instant = current
    }

    private fun pcm16Bytes(vararg samples: Short): ByteArray {
        val out = ByteArray(samples.size * 2)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) buf.putShort(s)
        return out
    }

    private fun writeFamilyWakeFile(file: File, modelTag: String, profileNumber: Int = 1) {
        val model = JSONObject()
            .put("version", 3)
            .put("extractor", "oww-0.5.1-24k-v1")
            .put("threshold", 78)
            .put("tag", modelTag)
        val profile = JSONObject()
            .put("modelNumber", profileNumber)
            .put("name", "ねえ、タマ")
            .put("nextMember", 2)
            .put("speakers", JSONArray().put(JSONObject().put("number", 1).put("alias", "SecretName").put("clips", JSONArray().put("clipA"))))
            .put("similarPhrases", JSONArray())
            .put("model", model)
            .put("threshold", 78)
        val root = JSONObject()
            .put("nextModel", 2)
            .put("activeNumber", profileNumber)
            .put("extractor", "oww-0.5.1-24k-v1")
            .put("householdSounds", JSONArray().put("hh1"))
            .put("profiles", JSONArray().put(profile))
        file.writeText(root.toString(), Charsets.UTF_8)
    }

    private fun sampleTrigger(
        source: String = WakeCaptureRecorder.SOURCE_STANDBY,
        mode: String = WakeCaptureRecorder.MODE_CUSTOM,
        profileNumber: Int? = 1,
    ) = WakeCaptureTrigger(
        triggerSource = source,
        wakeMode = mode,
        profileNumber = profileNumber,
        profileName = if (mode == WakeCaptureRecorder.MODE_CUSTOM) "ねえ、タマ" else null,
        speakerCount = if (mode == WakeCaptureRecorder.MODE_CUSTOM) 2 else null,
        similarPhraseCount = if (mode == WakeCaptureRecorder.MODE_CUSTOM) 1 else null,
        householdSoundCount = if (mode == WakeCaptureRecorder.MODE_CUSTOM) 3 else null,
        threshold = 78,
        recommendedThreshold = if (mode == WakeCaptureRecorder.MODE_CUSTOM) 78 else null,
        sensitivityLevel = if (mode == WakeCaptureRecorder.MODE_CUSTOM) 3 else null,
        decisionScore = 0.842f,
        peakScore = 0.913f,
        nativeSampleRateHz = 48_000,
        autoGainScale = 1.75,
        appVersion = "v0.2.0",
        customWakeVersion = "v0.2.4",
    )

    @Test
    fun disabledByDefaultAllocatesNoBufferAndWritesNothing() {
        val root = File(temp.root, "wake-captures")
        val storeFile = File(temp.root, "family-wake.json")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val recorder = WakeCaptureRecorder(
                rootDir = root,
                wakeStoreFile = storeFile,
                scope = scope,
                writerDispatcher = Dispatchers.Unconfined,
            )
            assertFalse(recorder.config.enabled)
            assertFalse(recorder.isRingAllocatedForTest)

            val pcm = pcm16Bytes(100, 200, 300, 400)
            recorder.onAudioFrame(pcm, 48_000, pcm, eligibleForCapture = true)
            assertFalse(recorder.isRingAllocatedForTest)
            assertNull(recorder.captureTrigger(sampleTrigger()))
            assertEquals(0, recorder.stats().entryCount)
            assertFalse(File(root, "captures").exists())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun ringBufferWrapsAroundAndProducesExactPcmOrder() {
        // 1000 Hz * 2 bytes * 5 ms = 10 bytes (5 samples) capacity
        val ring = PcmRingBuffer(durationMs = 5L)
        ring.append(pcm16Bytes(1, 2, 3), 1_000)
        ring.append(pcm16Bytes(4, 5, 6, 7), 1_000)
        val snap = ring.snapshot(clearAfter = true)
        assertNotNull(snap)
        assertEquals(1_000, snap!!.sampleRateHz)
        assertEquals(5L, snap.durationMs)
        assertArrayEquals(pcm16Bytes(3, 4, 5, 6, 7), snap.pcmBytes)
        assertNull(ring.snapshot())
    }

    @Test
    fun selectEngineInputStreamMatchesCustomWakeExtractor() {
        val native16 = pcm16Bytes(1, 2)
        val pcm24 = pcm16Bytes(9, 10, 11)
        val (bytes16, rate16) = WakeCaptureRecorder.selectEngineInputStream(native16, 16_000, pcm24)
        assertSame(native16, bytes16)
        assertEquals(16_000, rate16)

        val (bytes24, rate24) = WakeCaptureRecorder.selectEngineInputStream(native16, 48_000, pcm24)
        assertSame(pcm24, bytes24)
        assertEquals(24_000, rate24)
    }

    @Test
    fun writesValidWavMetadataModelSnapshotAndPostCallOutcome() = runBlocking {
        val root = File(temp.root, "wake-captures")
        val storeFile = File(temp.root, "family-wake.json")
        writeFamilyWakeFile(storeFile, modelTag = "v1")
        val clock = MutableClock(Instant.parse("2027-01-01T08:50:12.345Z"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val recorder = WakeCaptureRecorder(
                rootDir = root,
                wakeStoreFile = storeFile,
                scope = scope,
                initialConfig = WakeCaptureConfig(enabled = true),
                writerDispatcher = Dispatchers.Unconfined,
                clock = clock,
                durationMs = 20L, // 24 kHz -> 960 bytes
            )
            val pcm = pcm16Bytes(10, -20, 300, -400)
            recorder.onAudioFrame(pcm, 48_000, pcm, eligibleForCapture = true)
            val id = recorder.captureTrigger(sampleTrigger())
            assertNotNull(id)

            val wavFile = File(root, "captures/$id.wav")
            val jsonFile = File(root, "captures/$id.json")
            assertTrue(wavFile.isFile)
            assertTrue(jsonFile.isFile)

            // Validate RIFF/WAVE header and payload bytes
            val wav = wavFile.readBytes()
            assertEquals(44 + pcm.size, wav.size)
            assertEquals("RIFF", wav.copyOfRange(0, 4).decodeToString())
            assertEquals("WAVEfmt ", wav.copyOfRange(8, 16).decodeToString())
            val hdr = ByteBuffer.wrap(wav, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(36 + pcm.size, hdr.getInt(4))
            assertEquals(1.toShort(), hdr.getShort(20)) // PCM
            assertEquals(1.toShort(), hdr.getShort(22)) // Mono
            assertEquals(24_000, hdr.getInt(24))
            assertEquals(48_000, hdr.getInt(28))
            assertEquals(16.toShort(), hdr.getShort(34))
            assertEquals("data", wav.copyOfRange(36, 40).decodeToString())
            assertEquals(pcm.size, hdr.getInt(40))
            assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))

            // Validate metadata and model weights snapshot (no speaker alias or raw clips leaked)
            val meta = JSONObject(jsonFile.readText(Charsets.UTF_8))
            assertEquals(id, meta.getString("id"))
            assertEquals("standby", meta.getString("trigger_source"))
            assertEquals("custom", meta.getString("wake_mode"))
            assertEquals(78, meta.getInt("threshold"))
            assertEquals(24_000, meta.getInt("sample_rate_hz"))
            assertEquals(48_000, meta.getInt("native_sample_rate_hz"))
            assertTrue(meta.isNull("call_started"))
            val modelSha = meta.getString("model_weights_sha256")
            assertEquals(64, modelSha.length)
            val modelFile = File(root, "models/$modelSha.json")
            assertTrue(modelFile.isFile)
            val modelText = modelFile.readText(Charsets.UTF_8)
            assertFalse(modelText.contains("SecretName"))
            assertFalse(modelText.contains("clipA"))
            assertEquals("v1", JSONObject(modelText).getString("tag"))

            // Post-call outcome update
            recorder.recordCallOutcome(id!!, started = true, endReason = "no_speech", durationMs = 5120L).join()
            val updated = JSONObject(jsonFile.readText(Charsets.UTF_8))
            assertTrue(updated.getBoolean("call_started"))
            assertEquals("no_speech", updated.getString("call_end_reason"))
            assertEquals(5120L, updated.getLong("call_duration_ms"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun enforcesRetentionRotatesOldestPairsAndPrunesUnreferencedModels() {
        val root = File(temp.root, "wake-captures")
        val storeFile = File(temp.root, "family-wake.json")
        val clock = MutableClock(Instant.parse("2027-01-01T08:00:00.000Z"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val recorder = WakeCaptureRecorder(
                rootDir = root,
                wakeStoreFile = storeFile,
                scope = scope,
                initialConfig = WakeCaptureConfig(enabled = true, maxEntries = 2),
                writerDispatcher = Dispatchers.Unconfined,
                clock = clock,
            )
            val pcm = pcm16Bytes(1, 2, 3, 4)

            writeFamilyWakeFile(storeFile, modelTag = "old-model")
            recorder.onAudioFrame(pcm, 16_000, pcm, eligibleForCapture = true)
            val id1 = recorder.captureTrigger(sampleTrigger())!!
            val oldModelSha = JSONObject(File(root, "captures/$id1.json").readText()).getString("model_weights_sha256")

            writeFamilyWakeFile(storeFile, modelTag = "new-model")
            clock.current = clock.current.plusSeconds(10)
            recorder.onAudioFrame(pcm, 16_000, pcm, eligibleForCapture = true)
            val id2 = recorder.captureTrigger(sampleTrigger())!!

            clock.current = clock.current.plusSeconds(10)
            recorder.onAudioFrame(pcm, 16_000, pcm, eligibleForCapture = true)
            val id3 = recorder.captureTrigger(sampleTrigger())!!
            val newModelSha = JSONObject(File(root, "captures/$id3.json").readText()).getString("model_weights_sha256")

            assertNotEquals(oldModelSha, newModelSha)
            assertFalse(File(root, "captures/$id1.wav").exists())
            assertFalse(File(root, "captures/$id1.json").exists())
            assertTrue(File(root, "captures/$id2.wav").exists())
            assertTrue(File(root, "captures/$id3.wav").exists())
            assertFalse(File(root, "models/$oldModelSha.json").exists())
            assertTrue(File(root, "models/$newModelSha.json").exists())
            assertEquals(2, recorder.stats().entryCount)

            // Disabling releases the ring buffer on next frame/reset; clear removes all disk entries.
            recorder.updateConfig(recorder.config.copy(enabled = false))
            recorder.resetRing()
            assertFalse(recorder.isRingAllocatedForTest)
            recorder.clearAllBlocking()
            assertEquals(0, recorder.stats().entryCount)
            assertEquals(0L, recorder.stats().totalBytes)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun filtersLiveTestAndStandardTriggersByConfig() {
        val root = File(temp.root, "wake-captures")
        val storeFile = File(temp.root, "family-wake.json")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val recorder = WakeCaptureRecorder(
                rootDir = root,
                wakeStoreFile = storeFile,
                scope = scope,
                initialConfig = WakeCaptureConfig(enabled = true, includeLiveTest = false, includeStandard = false),
                writerDispatcher = Dispatchers.Unconfined,
            )
            val pcm = pcm16Bytes(5, 6, 7, 8)

            recorder.onAudioFrame(pcm, 16_000, pcm, eligibleForCapture = true)
            assertNull(recorder.captureTrigger(sampleTrigger(source = WakeCaptureRecorder.SOURCE_LIVE_TEST)))
            assertNull(recorder.captureTrigger(sampleTrigger(mode = WakeCaptureRecorder.MODE_STANDARD, profileNumber = null)))

            recorder.updateConfig(recorder.config.copy(includeLiveTest = true, includeStandard = true))
            val liveId = recorder.captureTrigger(sampleTrigger(source = WakeCaptureRecorder.SOURCE_LIVE_TEST))
            assertNotNull(liveId)
            val liveMeta = JSONObject(File(root, "captures/$liveId.json").readText())
            assertFalse(liveMeta.getBoolean("call_started"))

            recorder.onAudioFrame(pcm, 16_000, pcm, eligibleForCapture = true)
            val stdId = recorder.captureTrigger(sampleTrigger(mode = WakeCaptureRecorder.MODE_STANDARD, profileNumber = null))
            assertNotNull(stdId)
            val stdMeta = JSONObject(File(root, "captures/$stdId.json").readText())
            assertEquals("standard", stdMeta.getString("wake_mode"))
            assertTrue(stdMeta.isNull("profile_number"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun parsesAdminBroadcastWakeCaptureExtras() {
        val extras = mapOf<String, Any>(
            "enabled" to true,
            "max_entries" to 42,
            "include_live_test" to true,
            "clear" to true,
        )
        val intent = object : Intent() {
            override fun hasExtra(name: String?) = name in extras
            override fun getBooleanExtra(name: String?, defaultValue: Boolean) = (extras[name] as? Boolean) ?: defaultValue
            override fun getIntExtra(name: String?, defaultValue: Int) = (extras[name] as? Int) ?: defaultValue
        }
        val parsed = AdminCommandReceiver.parseWakeCaptureIntent(intent)
        assertEquals(true, parsed.enabled)
        assertEquals(42, parsed.maxEntries)
        assertEquals(true, parsed.includeLiveTest)
        assertNull(parsed.includeStandard)
        assertTrue(parsed.clear)
    }
}
