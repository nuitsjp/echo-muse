package jp.nuits.echomuse.service

import jp.nuits.echomuse.BuildConfig
import jp.nuits.muse.audio.AndroidSoundPlayer
import jp.nuits.muse.audio.SoundPlayer
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.LinkSession
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.Closeable

class DeviceControlsTest {
    private val commands = listOf("audio.set_volume", "display.set_brightness")

    private fun dummyCommands() = EchoMuseRuntime.buildDeviceCommands(
        session = LinkSession(
            noiseHost = "localhost",
            vmId = "vm",
            vmAuthToken = "token",
            device = EchoMuseRuntime.buildDeviceDescription("test"),
        ),
        ownerKey = "owner",
        player = object : SoundPlayer {
            override val state = SoundPlayer.State.IDLE
            override val interruptions = 0L
            override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit): Int {
                beforeStart()
                return 0
            }
        },
    )

    private fun expectFailure(block: () -> Unit): CommandFailure {
        try {
            block()
        } catch (e: CommandFailure) {
            return e
        }
        fail("expected CommandFailure")
        throw AssertionError()
    }

    @Test fun registersExpectedCommandsAndGuide() {
        val description = EchoMuseRuntime.buildDeviceDescription("test")
        val guide = requireNotNull(description.guide)
        assertTrue(guide.toByteArray(Charsets.UTF_8).size in 1..4096)
        assertTrue(guide.contains("echomuse.health"))
        assertTrue(guide.contains("sdk_version"))
        assertTrue(guide.contains("sound.play"))

        val names = dummyCommands().map { it.name }.toSet()
        assertEquals(
            setOf(
                "chat.create", "chat.list", "chat.switch", "chat.current",
                "sound.play",
                "echomuse.health",
                "display.card",
                "audio.set_volume",
                "display.set_brightness",
                "media.play",
                "media.pause",
                "media.next",
                "media.previous",
                "media.now_playing",
            ),
            names,
        )
        assertFalse("device.health" in names)
    }

    @Test fun guideExplainsVoiceDestinationsAndCreationConsent() {
        val guide = requireNotNull(EchoMuseRuntime.buildDeviceDescription("test").guide)
        assertTrue(guide.contains("voice and video calls in side chats"))
        for (command in listOf("chat.list", "chat.current", "chat.create", "chat.switch")) {
            assertTrue(guide.contains(command))
        }
        assertTrue(guide.contains(ChatTargets.FIRST_MESSAGE))
        assertTrue(guide.contains("confirmed=true"))
        assertTrue(guide.contains("select=false"))
        assertTrue(guide.contains("end the call"))
    }

    @Test fun rejectsUnpairedMediaAccess() {
        for (name in listOf("media.play", "media.pause", "media.next", "media.previous", "media.now_playing")) {
            val failure = expectFailure { EchoMuseRuntime.executeDeviceCommand(name, JSONObject()) }
            assertEquals("unpaired", failure.code)
        }
    }

    @Test fun rejectsInvalidInputsAndUnpairedChanges() {
        for (name in commands) {
            for (value in listOf(null, JSONObject.NULL, "50", true, -1, 0.5, 101)) {
                val failure = expectFailure {
                    EchoMuseRuntime.executeDeviceCommand(name, JSONObject().put("percent", value))
                }
                assertEquals("invalid_params", failure.code)
                assertEquals("percent must be an integer from 0 to 100", failure.message)
            }
            for (value in listOf(0, 50, 100)) {
                val failure = expectFailure {
                    EchoMuseRuntime.executeDeviceCommand(name, JSONObject().put("percent", value))
                }
                assertEquals("unpaired", failure.code)
            }
        }
    }

    @Test fun rejectsLegacyDeviceHealthCommandName() {
        val failure = expectFailure { EchoMuseRuntime.executeDeviceCommand("device.health", JSONObject()) }
        assertEquals("unsupported", failure.code)
    }

    @Test fun healthReportsValidSdkVersionTag() {
        val health = EchoMuseRuntime.executeDeviceCommand("echomuse.health", JSONObject())
        val sdkVersion = health.getString("sdk_version")
        assertEquals(BuildConfig.MUSE_GADGET_SDK_VERSION, sdkVersion)
        assertTrue("Expected v-prefixed SemVer tag, got $sdkVersion", Regex("^v\\d+\\.\\d+\\.\\d+$").matches(sdkVersion))
        assertTrue(health.has("uptime_seconds"))
        assertTrue(health.has("jvm_used_mb"))
        assertTrue(health.has("wake_word_enabled"))
        assertTrue(health.has("wake_listening_active"))
        assertTrue(health.has("hardware_mic_muted"))
    }

    @Test fun roundsToNearestDeviceStep() {
        assertEquals(0, EchoMuseRuntime.levelForPercent(0, 15))
        assertEquals(5, EchoMuseRuntime.levelForPercent(30, 15))
        assertEquals(15, EchoMuseRuntime.levelForPercent(100, 15))
        assertEquals(128, EchoMuseRuntime.levelForPercent(50, 255))
        assertEquals(255, EchoMuseRuntime.levelForPercent(100, 255))
    }

    @Test fun runtimeSoundPlayerRecoversAfterClose() {
        class FakeSoundPlayer : SoundPlayer, Closeable {
            override var state: SoundPlayer.State = SoundPlayer.State.IDLE
            var playCalls: Int = 0
            var closeCalls: Int = 0

            override val interruptions get() = closeCalls.toLong()
            override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit): Int {
                check(state != SoundPlayer.State.CLOSED) { "closed player should not be reused" }
                beforeStart()
                playCalls += 1
                return mp3.size
            }

            override fun close() {
                closeCalls += 1
                state = SoundPlayer.State.CLOSED
            }
        }

        val created = mutableListOf<FakeSoundPlayer>()
        EchoMuseRuntime.closeSoundPlayer()
        EchoMuseRuntime.soundPlayerFactory = { FakeSoundPlayer().also { created += it } }
        try {
            assertEquals(SoundPlayer.State.IDLE, EchoMuseRuntime.runtimeSoundPlayer.state)

            val generation = EchoMuseRuntime.runtimeSoundPlayer.interruptions
            var started = false
            assertEquals(3, runBlocking {
                EchoMuseRuntime.runtimeSoundPlayer.play(byteArrayOf(1, 2, 3), 5_000) { started = true }
            })
            assertTrue(started)
            assertEquals(1, created.size)
            assertEquals(1, created[0].playCalls)

            created[0].state = SoundPlayer.State.BUSY
            assertEquals(SoundPlayer.State.BUSY, EchoMuseRuntime.runtimeSoundPlayer.state)

            EchoMuseRuntime.closeSoundPlayer()
            assertEquals(generation + 1, EchoMuseRuntime.runtimeSoundPlayer.interruptions)
            assertEquals(1, created[0].closeCalls)
            assertEquals(SoundPlayer.State.CLOSED, created[0].state)
            assertEquals(SoundPlayer.State.IDLE, EchoMuseRuntime.runtimeSoundPlayer.state)

            val failure = expectFailure {
                runBlocking {
                    EchoMuseRuntime.runtimeSoundPlayer.play(byteArrayOf(1), 3_000) {
                        if (generation != EchoMuseRuntime.runtimeSoundPlayer.interruptions)
                            throw CommandFailure("interrupted", "The call interrupted the download")
                    }
                }
            }
            assertEquals("interrupted", failure.code)
            assertEquals(0, created[1].playCalls)
            assertEquals(2, runBlocking { EchoMuseRuntime.runtimeSoundPlayer.play(byteArrayOf(4, 5), 3_000) {} })
            assertEquals(2, created.size)
            assertEquals(1, created[1].playCalls)

            created[1].state = SoundPlayer.State.CLOSED
            assertEquals(SoundPlayer.State.IDLE, EchoMuseRuntime.runtimeSoundPlayer.state)

            assertEquals(1, runBlocking { EchoMuseRuntime.runtimeSoundPlayer.play(byteArrayOf(6), 1_000) {} })
            assertEquals(3, created.size)
            assertEquals(1, created[2].playCalls)
        } finally {
            EchoMuseRuntime.closeSoundPlayer()
            EchoMuseRuntime.soundPlayerFactory = ::AndroidSoundPlayer
        }
    }

    @Test fun callInputDrainsAndSilencesMicDuringSoundPlaybackAndEchoTail() {
        val buffer = jp.nuits.muse.wakeword.PreRollFrameBuffer()
        buffer.startCapture(includePreRoll = false)
        var muted = true
        val input = CallInput(buffer, muteInput = { muted }, active = { true })

        buffer.pushFrame(byteArrayOf(12, 34, 56, 78), nowElapsedMs = 100L)
        val silenced = runBlocking { requireNotNull(input.nextFrame()) }
        assertEquals(4, silenced.size)
        assertTrue(silenced.all { it == 0.toByte() })

        val fakePlayer = object : jp.nuits.muse.audio.SoundPlayer {
            var current = jp.nuits.muse.audio.SoundPlayer.State.BUSY
            override val state get() = current
            override val interruptions = 0L
            override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit) = 0
        }
        assertTrue(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 1_000L, player = fakePlayer))
        fakePlayer.current = jp.nuits.muse.audio.SoundPlayer.State.IDLE
        assertTrue(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 1_219L, player = fakePlayer))
        assertFalse(EchoMuseRuntime.shouldMuteCallMicForSound(nowElapsedMs = 1_220L, player = fakePlayer))

        muted = false
        buffer.pushFrame(byteArrayOf(12, 34, 56, 78), nowElapsedMs = 200L)
        val live = runBlocking { requireNotNull(input.nextFrame()) }
        assertTrue(live.contentEquals(byteArrayOf(12, 34, 56, 78)))
        EchoMuseRuntime.closeSoundPlayer(clearEchoTail = true)
    }

    @Test fun callInputForwardsDeviceAndBacklogInputLatencyAndPerFrameAutoGainScale() {
        val buffer = jp.nuits.muse.wakeword.PreRollFrameBuffer()
        buffer.startCapture(includePreRoll = false)
        var hwLatency = 120L
        val input = CallInput(
            buffer = buffer,
            deviceLatencyMs = { hwLatency },
            active = { true },
        )
        assertEquals(120L, input.inputLatencyMs)
        assertEquals(1.0, input.autoGainScale, 0.0)
        // Two 40ms ambient frames queued at ~4.06x gain, followed by a sudden loud frame at 1.0x gain:
        // polling must replay each frame's own capture-time autoGainScale rather than the latest live gain.
        buffer.pushFrame(ByteArray(1920), nowElapsedMs = 10L, autoGainScale = 4.066)
        buffer.pushFrame(ByteArray(1920), nowElapsedMs = 50L, autoGainScale = 4.064)
        buffer.pushFrame(ByteArray(1920), nowElapsedMs = 90L, autoGainScale = 1.0)
        assertEquals(240L, input.inputLatencyMs)
        runBlocking { input.nextFrame() }
        assertEquals(4.066, input.autoGainScale, 0.0)
        assertEquals(200L, input.inputLatencyMs)
        runBlocking { input.nextFrame() }
        assertEquals(4.064, input.autoGainScale, 0.0)
        assertEquals(160L, input.inputLatencyMs)
        runBlocking { input.nextFrame() }
        assertEquals(1.0, input.autoGainScale, 0.0)
        hwLatency = 9_999L
        assertEquals(2_000L, input.inputLatencyMs)
    }

    @Test fun wakeDetectorResetsWhenResumingAfterDetectionPause() {
        // Initial start -> cold reset
        assertEquals(
            WakeResetAction.COLD,
            wakeDetectorResetAction(wasFeeding = false, willFeed = true, detectorGeneration = -1L, currentGeneration = 0L, previousRequest = null, currentRequest = null),
        )
        // Continuous detection without generation change -> do not reset
        assertEquals(
            WakeResetAction.NONE,
            wakeDetectorResetAction(wasFeeding = true, willFeed = true, detectorGeneration = 0L, currentGeneration = 0L, previousRequest = null, currentRequest = null),
        )
        // Entering pause or idle sensitivity tuning screen -> inference stops, no reset while idle
        assertEquals(
            WakeResetAction.NONE,
            wakeDetectorResetAction(wasFeeding = true, willFeed = false, detectorGeneration = 0L, currentGeneration = 1L, previousRequest = null, currentRequest = null, wasTuning = false, isTuning = true),
        )
        // Resuming from pause with the same generation -> must cold-reset stale stream
        assertEquals(
            WakeResetAction.COLD,
            wakeDetectorResetAction(wasFeeding = false, willFeed = true, detectorGeneration = 0L, currentGeneration = 0L, previousRequest = null, currentRequest = null),
        )
        // Starting or retrying a sensitivity test performs a single COLD reset
        val req1 = WakeTest(22)
        val req2 = WakeTest(35)
        assertEquals(
            WakeResetAction.COLD,
            wakeDetectorResetAction(wasFeeding = false, willFeed = true, detectorGeneration = 0L, currentGeneration = 0L, previousRequest = null, currentRequest = req1, wasTuning = true, isTuning = true),
        )
        assertEquals(
            WakeResetAction.COLD,
            wakeDetectorResetAction(wasFeeding = true, willFeed = true, detectorGeneration = 0L, currentGeneration = 0L, previousRequest = req1, currentRequest = req2, wasTuning = true, isTuning = true),
        )
        // Exiting tuning mid-test or after idle tuning -> COLD reset clears model state before standby monitoring resumes
        assertEquals(
            WakeResetAction.COLD,
            wakeDetectorResetAction(wasFeeding = true, willFeed = true, detectorGeneration = 0L, currentGeneration = 1L, previousRequest = req1, currentRequest = null, wasTuning = true, isTuning = false),
        )
        assertEquals(
            WakeResetAction.COLD,
            wakeDetectorResetAction(wasFeeding = false, willFeed = true, detectorGeneration = 0L, currentGeneration = 1L, previousRequest = null, currentRequest = null, wasTuning = true, isTuning = false),
        )
        // Generation bump during continuous standby -> warm window reset keeps ambient estimate
        assertEquals(
            WakeResetAction.WARM_WINDOW,
            wakeDetectorResetAction(wasFeeding = true, willFeed = true, detectorGeneration = 0L, currentGeneration = 1L, previousRequest = null, currentRequest = null),
        )
    }

    @Test fun wakeTriggeredCallsUseShorterInitialSilenceTimeoutThanManualCalls() {
        assertEquals(5_000L, EchoMuseRuntime.callSilenceConfigFor(wakeGeneration = 1L).initialTimeoutMs)
        assertEquals(7_000L, EchoMuseRuntime.callSilenceConfigFor(wakeGeneration = null).initialTimeoutMs)
    }
}
