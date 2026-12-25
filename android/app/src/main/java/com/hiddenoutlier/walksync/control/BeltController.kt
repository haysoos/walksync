package com.hiddenoutlier.walksync.control

import com.hiddenoutlier.walksync.core.BeltCommands
import com.hiddenoutlier.walksync.core.SpeedMath
import com.hiddenoutlier.walksync.core.SpeedRange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

enum class Channel { CONTROL_POINT, SUPPLEMENT }

/** Sends one command. Implemented by TreadmillLink, which checks GattPolicy before writing. */
fun interface BeltTransport {
    /** False when not connected or the write failed. Never queues for later. */
    suspend fun write(channel: Channel, bytes: ByteArray): Boolean
}

data class BeltState(
    val connected: Boolean = false,
    /** Control possible: connected, speed range known, control switched on. */
    val available: Boolean = false,
    val limitsMph: ClosedFloatingPointRange<Double>? = null,
    /** The belt's speed from its own data. Null until the first packet of this connection. */
    val actualKmh: Double? = null,
    val requestedMph: Double? = null,
    val requestedAtMs: Long = 0,
    val starting: Boolean = false,
    val stopping: Boolean = false,
    /** The link dropped while the belt was moving. Cleared only by the user. */
    val lostWhileRunning: Boolean = false,
    val message: String? = null,
) {
    val moving get() = (actualKmh ?: 0.0) > 0.0
    val actualMph get() = actualKmh?.let { SpeedMath.kmhToMph(it) }
    val speedButtonsEnabled get() = available && moving && !stopping && !starting
    val canStart get() = available && actualKmh != null && !moving && !starting && !stopping

    /** True when a requested speed hasn't been reached within 3 s (rule 8). */
    fun lagging(nowMs: Long): Boolean {
        val req = requestedMph ?: return false
        val act = actualMph ?: return false
        return moving && nowMs - requestedAtMs > 3_000 && abs(SpeedMath.roundMph(act) - req) > 0.05
    }
}

/**
 * Belt control per SAFETY_PLAN.md. Commands are only sent while connected and are never queued across a drop;
 * after a reconnect nothing is resent. Stop is always accepted and preempts everything else.
 */
class BeltController(
    private val scope: CoroutineScope,
    private val transport: BeltTransport,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow(BeltState())
    val state: StateFlow<BeltState> = _state

    private val cp = Mutex()
    private var pendingIndication: Pair<Byte, CompletableDeferred<ByteArray>>? = null
    private var pendingSupplement: Pair<ByteArray, CompletableDeferred<ByteArray>>? = null
    private var unlocked = false
    private var range: SpeedRange? = null
    private var ownerMaxMph: Double? = null
    private var stopSeq = 0
    private var speedJob: Job? = null
    private var pendingMph: Double? = null
    private var sentMph: Double? = null
    private var startJob: Job? = null
    private var stopJob: Job? = null
    private var lastSpeedSendMs = 0L

    // ---------- events from the link ----------

    fun onConnected(range: SpeedRange?, ownerMaxMph: Double?) {
        this.range = range
        this.ownerMaxMph = ownerMaxMph
        unlocked = false
        _state.update {
            it.copy(connected = true, available = range != null,
                limitsMph = range?.let { r -> SpeedMath.limitsMph(r, ownerMaxMph) },
                actualKmh = null, requestedMph = null, starting = false, stopping = false,
                message = if (range == null) "The treadmill didn't report its speed range, so control is off." else null)
        }
    }

    fun setOwnerMax(mph: Double?) {
        ownerMaxMph = mph
        _state.update { it.copy(limitsMph = range?.let { r -> SpeedMath.limitsMph(r, mph) }) }
    }

    /** [intentional]: the app closed the link itself (tracking stopped, control switched), so no alarm. */
    fun onDisconnected(intentional: Boolean = false) {
        val wasMoving = _state.value.moving
        speedJob?.cancel(); startJob?.cancel(); stopJob?.cancel()
        pendingMph = null; sentMph = null; unlocked = false
        pendingIndication?.second?.cancel(); pendingIndication = null
        pendingSupplement?.second?.cancel(); pendingSupplement = null
        _state.update {
            it.copy(connected = false, available = false, actualKmh = null, requestedMph = null,
                starting = false, stopping = false,
                lostWhileRunning = it.lostWhileRunning || (wasMoving && !intentional))
        }
    }

    fun onSpeed(kmh: Double) {
        _state.update { it.copy(actualKmh = kmh, starting = it.starting && kmh <= 0.0) }
    }

    fun onControlPoint(b: ByteArray) {
        val p = pendingIndication ?: return
        if (b.size >= 3 && b[0] == 0x80.toByte() && b[1] == p.first) p.second.complete(b)
    }

    fun onSupplement(b: ByteArray) {
        val p = pendingSupplement ?: return
        if (b.size >= 2 && b[0] == p.first[0] && b[1] == p.first[1]) p.second.complete(b)
    }

    fun acknowledgeAlarm() = _state.update { it.copy(lostWhileRunning = false) }

    // ---------- user actions ----------

    fun start(bleName: String) {
        val s = _state.value
        if (!s.canStart) return
        val seq = stopSeq
        _state.update { it.copy(starting = true, message = null) }
        startJob = scope.launch {
            val ok = ensureUnlocked(bleName) && seq == stopSeq && command(BeltCommands.START)
            if (!ok) {
                _state.update { it.copy(starting = false, message = "The treadmill didn't accept Start.") }
                return@launch
            }
            // Countdown 3-2-1 on the treadmill, then it reports the belt moving.
            if (withTimeoutOrNull(12_000) { while (!_state.value.moving) delay(100) } == null) {
                _state.update { it.copy(starting = false, message = "The belt didn't start.") }
            }
        }
    }

    /** Always accepted. Pause halts the belt (stop is refused while it moves), then stop ends the session at 0. */
    fun stop(bleName: String) {
        stopSeq++
        speedJob?.cancel(); startJob?.cancel(); pendingMph = null
        if (!_state.value.connected) {
            _state.update { it.copy(message = "Not connected. Use the remote to stop the belt.") }
            return
        }
        if (stopJob?.isActive == true) return
        _state.update { it.copy(stopping = true, starting = false, requestedMph = null, message = null) }
        stopJob = scope.launch {
            var stopped = false
            for (attempt in 1..3) {
                if (!_state.value.connected) break
                ensureUnlocked(bleName)
                command(BeltCommands.PAUSE)
                stopped = withTimeoutOrNull(15_000) { while (_state.value.moving || _state.value.actualKmh == null) delay(100) } != null
                if (stopped) { command(BeltCommands.STOP); break }
            }
            _state.update {
                it.copy(stopping = false, message = if (stopped || !it.moving) null
                    else "The belt is still moving. Use the remote to stop it.")
            }
        }
    }

    /** One + or - step: 0.1 mph per tap, 0.5 mph per hold repeat. */
    fun nudge(deltaMph: Double) {
        val s = _state.value
        val limits = s.limitsMph ?: return
        if (!s.speedButtonsEnabled) return
        val actual = SpeedMath.roundMph(s.actualMph ?: return)
        // Build on the last request unless the belt was changed elsewhere (the remote) and it is stale.
        val base = s.requestedMph?.takeIf { !s.lagging(now()) } ?: actual
        val target = SpeedMath.clampMph(base + deltaMph, limits)
        _state.update { it.copy(requestedMph = target, requestedAtMs = now()) }
        pendingMph = target
        if (speedJob?.isActive != true) speedJob = scope.launch { sendSpeeds(stopSeq) }
    }

    /** At most one speed command in flight; newer requests replace pending ones. */
    private suspend fun sendSpeeds(seq: Int) {
        while (true) {
            val mph = pendingMph ?: return
            if (mph == sentMph) { pendingMph = null; return }
            val wait = MIN_SPEED_GAP_MS - (now() - lastSpeedSendMs)
            if (wait > 0) delay(wait)
            val target = pendingMph ?: return
            if (seq != stopSeq || !_state.value.speedButtonsEnabled) return
            lastSpeedSendMs = now()
            if (command(BeltCommands.setSpeed(SpeedMath.mphToKmh(target)))) sentMph = target
            if (pendingMph == target) pendingMph = null
        }
    }

    // ---------- plumbing ----------

    private suspend fun ensureUnlocked(bleName: String): Boolean {
        if (unlocked) return true
        val frame = BeltCommands.unlock(bleName, (0..254).random()) ?: return false
        val ok = supplement(frame) && supplement(BeltCommands.MANUAL_MODE)
        unlocked = ok
        return ok
    }

    private suspend fun supplement(frame: ByteArray): Boolean {
        val reply = CompletableDeferred<ByteArray>()
        // Replies echo the command byte with flags 0x80 (get) or 0x81 (set).
        pendingSupplement = byteArrayOf(frame[0], if (frame[1] == 0x01.toByte()) 0x81.toByte() else 0x80.toByte()) to reply
        if (!transport.write(Channel.SUPPLEMENT, frame)) return false
        return withTimeoutOrNull(2_000) { reply.await() } != null
    }

    /** Request control, then the command, each waiting for its indication. True if the treadmill reported success. */
    private suspend fun command(bytes: ByteArray): Boolean = cp.withLock {
        if (!_state.value.connected) return false
        send(BeltCommands.REQUEST_CONTROL)
        send(bytes)?.let { BeltCommands.isSuccessFor(it, bytes[0]) } ?: false
    }

    private suspend fun send(bytes: ByteArray): ByteArray? {
        val reply = CompletableDeferred<ByteArray>()
        pendingIndication = bytes[0] to reply
        if (!transport.write(Channel.CONTROL_POINT, bytes)) return null
        return withTimeoutOrNull(2_000) { reply.await() }
    }

    companion object {
        const val MIN_SPEED_GAP_MS = 300L
    }
}
