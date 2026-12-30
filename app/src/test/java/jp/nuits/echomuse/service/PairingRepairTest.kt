package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.LinkOutcome
import jp.nuits.muse.protocol.SavedPairing
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class PairingRepairTest {
    @Test fun setupDistinguishesAnOldUnreadableRegistrationFromANewDevice() {
        val dir = Files.createTempDirectory("pairing-ui").toFile()
        val runtime = EchoMuseRuntime
        val store = GadgetStateStore(dir)
        try {
            runtime.attachStoreForTest(store, initialState = EchoMuseUiState())
            runtime.refreshStateFromDisk()
            assertFalse(runtime.state.value.needsPairingRepair)
            val record = SavedPairing("test", "refresh", "device", "", "", "", "", 0, "none", "gadget-123abc")
            dir.resolve("pairing.json").writeText(record.toJson().apply { remove("pairing_id") }.toString())
            runtime.refreshStateFromDisk()
            assertFalse(runtime.state.value.isPaired)
            assertTrue(runtime.state.value.needsPairingRepair)
            store.saveNewPairing(record)
            runtime.refreshStateFromDisk()
            assertTrue(runtime.state.value.isPaired)
            assertFalse(runtime.state.value.needsPairingRepair)
        } finally {
            runtime.attachStoreForTest(null, initialState = EchoMuseUiState())
            dir.deleteRecursively()
        }
    }

    @Test fun remoteUnpairImmediatelyRevokesMatchingOwnerAndUpdatesUi() {
        val dir = Files.createTempDirectory("remote-unpair").toFile()
        val runtime = EchoMuseRuntime
        val store = GadgetStateStore(dir)
        try {
            val record = SavedPairing(
                "access", "refresh", "device", "", "", "", "", 0, "none", "gadget-123abc",
                pairingId = "pair-1",
            )
            store.saveNewPairing(record)
            runtime.attachStoreForTest(store, testStoreDir = dir, initialState = EchoMuseUiState(hasSdkToken = true))
            runtime.refreshStateFromDisk()
            assertTrue(runtime.state.value.isPaired)

            assertFalse(runtime.handleRemoteUnpair("other-owner"))
            assertTrue(runtime.state.value.isPaired)

            assertTrue(runtime.handleRemoteUnpair("pair-1"))
            assertNull(store.loadPairing())
            assertFalse(runtime.state.value.isPaired)
            assertEquals(ErrorSeverity.AUTH_REQUIRED, runtime.state.value.errorSeverity)
            assertEquals(1, runtime.state.value.setupOverrideStep)
        } finally {
            runtime.attachStoreForTest(null, initialState = EchoMuseUiState())
            dir.deleteRecursively()
        }
    }

    @Test fun remoteUnpairStillUpdatesUiWhenStoreMarksPairingRejectedWithoutDeletingFile() {
        val dir = Files.createTempDirectory("remote-unpair-rejected").toFile()
        val runtime = EchoMuseRuntime
        val store = GadgetStateStore(dir)
        try {
            val record = SavedPairing(
                "access", "refresh", "device", "", "", "", "", 0, "none", "gadget-123abc",
                pairingId = "pair-ro",
            )
            store.saveNewPairing(record)
            runtime.attachStoreForTest(store, testStoreDir = dir, initialState = EchoMuseUiState(hasSdkToken = true))
            runtime.refreshStateFromDisk()
            assertTrue(runtime.state.value.isPaired)

            // Mark the pairing rejected (as happens when deletion fails on a read-only store directory):
            // pairing.json still exists on disk, loadPairing() is null, pairingState() is REJECTED.
            store.markRejected(record)
            assertEquals(jp.nuits.muse.protocol.SavedPairingState.REJECTED, store.pairingState().state)
            assertFalse(runtime.handleRemoteUnpair("other-owner"))

            // Even if unpairIfOwner would return false, matching owner must still execute UI/call teardown.
            assertTrue(runtime.handleRemoteUnpair("pair-ro"))
            assertFalse(runtime.state.value.isPaired)
            assertEquals(ErrorSeverity.AUTH_REQUIRED, runtime.state.value.errorSeverity)
            assertEquals(1, runtime.state.value.setupOverrideStep)

            // Also verify the live VALID -> read-only dir deletion failure path directly on POSIX filesystems.
            val roDir = Files.createTempDirectory("remote-unpair-posix-ro").toFile()
            try {
                val roStore = GadgetStateStore(roDir)
                val roRecord = record.copy(pairingId = "pair-posix-ro")
                roStore.saveNewPairing(roRecord)
                runtime.attachStoreForTest(roStore, testStoreDir = roDir, initialState = EchoMuseUiState(hasSdkToken = true))
                runtime.refreshStateFromDisk()
                assertTrue(runtime.state.value.isPaired)
                roDir.setWritable(false)
                assertTrue(runtime.handleRemoteUnpair("pair-posix-ro"))
                assertNull(roStore.loadPairing())
                assertFalse(runtime.state.value.isPaired)
                assertEquals(ErrorSeverity.AUTH_REQUIRED, runtime.state.value.errorSeverity)
            } finally {
                roDir.setWritable(true)
                roDir.deleteRecursively()
            }
        } finally {
            runtime.attachStoreForTest(null, initialState = EchoMuseUiState())
            dir.deleteRecursively()
        }
    }

    @Test fun controlReconnectBackoffEnforcesFifteenSecondFloorAcrossFailureTypesAndRequiresRegisteredDuration() {
        val backoff = ControlReconnectBackoff()
        // 403 sets 15s floor; subsequent 502 (UNREACHABLE) must obey the 15s floor instead of dropping to 5s.
        assertEquals(15_000L, backoff.onSessionEnded(LinkOutcome.AUTH_REJECTED, registeredLivedMs = 0L))
        assertEquals(15_000L, backoff.onSessionEnded(LinkOutcome.UNREACHABLE, registeredLivedMs = 0L))
        assertEquals(15_000L, backoff.onSessionEnded(LinkOutcome.FORBIDDEN, registeredLivedMs = 0L))
        assertEquals(16_000L, backoff.onSessionEnded(LinkOutcome.UNREACHABLE, registeredLivedMs = 0L))
        // Pre-registration slow failure (registeredLivedMs = 0) never resets the backoff or 15s floor.
        assertEquals(32_000L, backoff.onSessionEnded(LinkOutcome.CLOSED, registeredLivedMs = 0L))
        // Even after >= 30s registered, receiving FORBIDDEN re-applies the 15s floor.
        assertEquals(15_000L, backoff.onSessionEnded(LinkOutcome.FORBIDDEN, registeredLivedMs = 35_000L))
        // A healthy registered session (>= 30s) closing normally resets the floor and reconnects after 1s.
        assertEquals(1_000L, backoff.onSessionEnded(LinkOutcome.CLOSED, registeredLivedMs = 35_000L))
        assertEquals(2_000L, backoff.onSessionEnded(LinkOutcome.CLOSED, registeredLivedMs = 500L))
        assertEquals(4_000L, backoff.onSessionEnded(LinkOutcome.UNREACHABLE, registeredLivedMs = 0L))
    }
}
