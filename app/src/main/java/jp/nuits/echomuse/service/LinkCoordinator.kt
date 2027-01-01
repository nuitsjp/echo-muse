package jp.nuits.echomuse.service

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import jp.nuits.muse.protocol.DeviceDescription
import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.LinkOutcome
import jp.nuits.muse.protocol.LinkSession

private const val TARGET_MAX_AGE_MS = 25 * 60_000L
private const val PREWARM_REFRESH_MS = 20 * 60_000L
private const val PREWARM_RETRY_MS = 60_000L

internal class ControlReconnectBackoff {
    private var nextMs = 2_000L
    private var floorMs = 0L

    fun reset() {
        nextMs = 2_000L
        floorMs = 0L
    }

    fun take(): Long = maxOf(floorMs, nextMs).also {
        nextMs = (nextMs * 2L).coerceAtMost(60_000L)
    }

    fun onSessionEnded(outcome: LinkOutcome, registeredLivedMs: Long): Long {
        if (registeredLivedMs >= 30_000L) {
            reset()
        }
        return when (outcome) {
            LinkOutcome.STOPPED -> 500L
            LinkOutcome.UNREACHABLE -> take()
            LinkOutcome.AUTH_REJECTED, LinkOutcome.FORBIDDEN -> {
                floorMs = 15_000L
                take()
            }
            LinkOutcome.CLOSED -> if (registeredLivedMs >= 30_000L) 1_000L else take()
            LinkOutcome.UNPAIRED -> 0L
        }
    }
}

internal class LinkCoordinator(
    private val scope: CoroutineScope,
    private val store: () -> GadgetStateStore?,
    private val connected: () -> Boolean,
    private val isCallActive: () -> Boolean,
    private val isNetworkOnline: () -> Boolean,
    private val buildDeviceDescription: (String) -> DeviceDescription,
    private val refreshVmTarget: suspend (ownerKey: String) -> CachedVmTarget? = { null },
) {
    class CachedVmTarget(
        val ownerKey: String,
        val vmId: String,
        val vmAuthToken: String,
        val noiseHost: String,
        val cachedAtElapsedMs: Long,
    ) {
        fun usableBy(owner: String, connectedVm: String?, now: Long): Boolean =
            ownerKey == owner && (connectedVm == null || vmId == connectedVm) &&
                now - cachedAtElapsedMs < TARGET_MAX_AGE_MS
    }

    class PrewarmedVoiceLink(
        val target: CachedVmTarget,
        val session: LinkSession,
        val stopSignal: CompletableDeferred<Unit>,
        val job: Job,
        val createdAtElapsedMs: Long,
    )

    val owner get() = synchronized(prewarmLock) { prewarmedVoiceLink?.target?.ownerKey }
    private val prewarmLock = Any()
    @Volatile
    var cachedVmTarget: CachedVmTarget? = null
    private var prewarmedVoiceLink: PrewarmedVoiceLink? = null
    private var prewarmLauncherJob: Job? = null
    private var prewarmRefreshJob: Job? = null

    fun cachedTarget(owner: String, connectedVm: String? = null): CachedVmTarget? =
        cachedVmTarget?.takeIf { it.usableBy(owner, connectedVm, SystemClock.elapsedRealtime()) }

    fun cacheVmTarget(
        ownerKey: String,
        vmId: String,
        vmAuthToken: String,
        noiseHost: String,
    ): CachedVmTarget = CachedVmTarget(
        ownerKey, vmId, vmAuthToken, noiseHost, SystemClock.elapsedRealtime(),
    ).also { cachedVmTarget = it }

    fun callSession(target: CachedVmTarget, nodeId: String, st: GadgetStateStore) = LinkSession(
        noiseHost = target.noiseHost,
        vmId = target.vmId,
        vmAuthToken = target.vmAuthToken,
        device = buildDeviceDescription(nodeId),
        registerDevice = false,
        appId = "hatch-web",
        ownerGuard = { st.loadPairing()?.pairingId == target.ownerKey },
    )

    fun clearPrewarmedVoiceLink(clearVmCache: Boolean) {
        synchronized(prewarmLock) {
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = null
            prewarmRefreshJob?.cancel()
            prewarmRefreshJob = null
            prewarmedVoiceLink?.let { link ->
                link.stopSignal.complete(Unit)
                link.job.cancel()
            }
            prewarmedVoiceLink = null
            if (clearVmCache) {
                cachedVmTarget = null
            }
        }
    }

    fun takePrewarmedVoiceLink(ownerKey: String, connectedVm: String?): PrewarmedVoiceLink? {
        synchronized(prewarmLock) {
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = null
            prewarmRefreshJob?.cancel()
            prewarmRefreshJob = null
            val existing = prewarmedVoiceLink ?: return null
            prewarmedVoiceLink = null
            val now = SystemClock.elapsedRealtime()
            if (existing.target.usableBy(ownerKey, connectedVm, now) &&
                now - existing.createdAtElapsedMs < TARGET_MAX_AGE_MS &&
                existing.session.isReadyAndOpen
            ) {
                return existing
            }
            existing.stopSignal.complete(Unit)
            existing.job.cancel()
            return null
        }
    }

    private fun scheduleRefreshLocked(delayMs: Long) {
        prewarmRefreshJob?.cancel()
        prewarmRefreshJob = scope.launch {
            delay(delayMs)
            if (connected() && !isCallActive()) {
                ensurePrewarmedVoiceLink(forceRefresh = true)
            }
        }
    }

    private fun evictExpiredPrewarmLocked(now: Long) {
        val cur = prewarmedVoiceLink ?: return
        if (now - cur.createdAtElapsedMs >= TARGET_MAX_AGE_MS ||
            now - cur.target.cachedAtElapsedMs >= TARGET_MAX_AGE_MS
        ) {
            prewarmedVoiceLink = null
            cur.stopSignal.complete(Unit)
            cur.job.cancel()
        }
    }

    fun ensurePrewarmedVoiceLink(delayMs: Long = 0L, forceRefresh: Boolean = false) {
        val st = store() ?: return
        val pairing = st.loadPairing() ?: return
        val existingTarget = cachedTarget(pairing.pairingId)
        if (!forceRefresh && existingTarget == null) return
        if (isCallActive()) return
        if (!isNetworkOnline()) {
            if (forceRefresh && connected()) {
                synchronized(prewarmLock) {
                    evictExpiredPrewarmLocked(SystemClock.elapsedRealtime())
                    scheduleRefreshLocked(PREWARM_RETRY_MS)
                }
            }
            return
        }

        synchronized(prewarmLock) {
            val existing = prewarmedVoiceLink
            if (!forceRefresh && existing != null &&
                existingTarget != null &&
                existing.target.usableBy(existingTarget.ownerKey, existingTarget.vmId, SystemClock.elapsedRealtime()) &&
                existing.job.isActive &&
                (SystemClock.elapsedRealtime() - existing.createdAtElapsedMs) < PREWARM_REFRESH_MS
            ) {
                return
            }
            prewarmLauncherJob?.cancel()
            prewarmRefreshJob?.cancel()
            prewarmRefreshJob = null
            prewarmLauncherJob = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                if (isCallActive()) return@launch
                if (!isNetworkOnline()) {
                    if (connected()) {
                        synchronized(prewarmLock) {
                            evictExpiredPrewarmLocked(SystemClock.elapsedRealtime())
                            scheduleRefreshLocked(PREWARM_RETRY_MS)
                        }
                    }
                    return@launch
                }
                val curPairing = st.loadPairing() ?: return@launch
                val ownerKey = curPairing.pairingId
                val curTarget = if (forceRefresh) {
                    val refreshed = try {
                        refreshVmTarget(ownerKey)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    refreshed ?: cachedTarget(ownerKey)
                } else {
                    cachedTarget(ownerKey)
                }
                if (curTarget == null) {
                    if (connected() && !isCallActive()) {
                        synchronized(prewarmLock) {
                            evictExpiredPrewarmLocked(SystemClock.elapsedRealtime())
                            scheduleRefreshLocked(PREWARM_RETRY_MS)
                        }
                    }
                    return@launch
                }
                if (isCallActive() || !isNetworkOnline()) return@launch

                val stopDef = CompletableDeferred<Unit>()
                val candidate = callSession(curTarget, curPairing.nodeId, st)
                val startedAt = SystemClock.elapsedRealtime()
                lateinit var holder: PrewarmedVoiceLink
                val runJob = scope.launch(start = CoroutineStart.LAZY) {
                    val outcome = candidate.run(stopDef)
                    var shouldRewarm = false
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                            shouldRewarm = outcome == LinkOutcome.CLOSED &&
                                connected() &&
                                !isCallActive() &&
                                (SystemClock.elapsedRealtime() - startedAt) >= 15_000L
                        }
                    }
                    if (shouldRewarm) {
                        ensurePrewarmedVoiceLink(delayMs = 5_000L)
                    }
                }
                holder = PrewarmedVoiceLink(
                    target = curTarget,
                    session = candidate,
                    stopSignal = stopDef,
                    job = runJob,
                    createdAtElapsedMs = startedAt,
                )
                runJob.start()
                try {
                    candidate.waitTransportReady(20_000L)
                    var installed = false
                    synchronized(prewarmLock) {
                        if (!isCallActive() && connected()) {
                            prewarmedVoiceLink?.let { prev ->
                                prev.stopSignal.complete(Unit)
                                prev.job.cancel()
                            }
                            prewarmedVoiceLink = holder
                            installed = true
                            val targetAge = (SystemClock.elapsedRealtime() - curTarget.cachedAtElapsedMs).coerceAtLeast(0L)
                            val nextDelay = (TARGET_MAX_AGE_MS - targetAge - 60_000L)
                                .coerceIn(30_000L, PREWARM_REFRESH_MS)
                            scheduleRefreshLocked(nextDelay)
                        }
                    }
                    if (!installed) {
                        stopDef.complete(Unit)
                        runJob.cancel()
                    } else {
                        Log.i("EchoMuse", "Voice Noise session prewarmed in ${SystemClock.elapsedRealtime() - startedAt}ms (vm=${curTarget.vmId})")
                    }
                } catch (e: Exception) {
                    stopDef.complete(Unit)
                    runJob.cancel()
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                        }
                        if (e !is CancellationException && connected() && !isCallActive()) {
                            evictExpiredPrewarmLocked(SystemClock.elapsedRealtime())
                            scheduleRefreshLocked(PREWARM_RETRY_MS)
                        }
                    }
                    if (e is CancellationException) throw e
                }
            }
        }
    }
}
