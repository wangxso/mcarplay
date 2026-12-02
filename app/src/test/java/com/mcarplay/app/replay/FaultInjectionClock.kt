package com.mcarplay.app.replay

import java.util.PriorityQueue

/**
 * TI-5: Deterministic virtual clock and fault injection primitives.
 *
 * Schedules callbacks at explicit virtual millisecond timestamps without sleeps, and
 * translates declarative [FaultRule]s into [PeerAction] sequences for [BidirectionalIap2Replay].
 */
class VirtualClock(
    initialMs: Long = 0L,
) {
    private data class ScheduledTask(
        val atMs: Long,
        val order: Long,
        val tag: String,
        val action: () -> Unit,
    ) : Comparable<ScheduledTask> {
        override fun compareTo(other: ScheduledTask): Int = compareValuesBy(this, other, { it.atMs }, { it.order })
    }

    var nowMillis: Long = initialMs
        private set

    private val queue = PriorityQueue<ScheduledTask>()
    private var nextOrder = 0L

    fun scheduleAt(
        atMs: Long,
        tag: String = "task",
        action: () -> Unit,
    ) {
        require(atMs >= nowMillis) { "Cannot schedule in the past: atMs=$atMs < nowMillis=$nowMillis" }
        queue += ScheduledTask(atMs, nextOrder++, tag, action)
    }

    fun scheduleAfter(
        delayMs: Long,
        tag: String = "task",
        action: () -> Unit,
    ) {
        require(delayMs >= 0L) { "delayMs must be non-negative: $delayMs" }
        scheduleAt(nowMillis + delayMs, tag, action)
    }

    fun advanceBy(deltaMs: Long): Int {
        require(deltaMs >= 0L) { "deltaMs must be non-negative: $deltaMs" }
        return advanceTo(nowMillis + deltaMs)
    }

    fun advanceTo(targetMs: Long): Int {
        require(targetMs >= nowMillis) { "Cannot rewind virtual clock: targetMs=$targetMs < nowMillis=$nowMillis" }
        var executed = 0
        while (executed < MAX_STEPS) {
            val next = queue.peek() ?: break
            if (next.atMs > targetMs) break
            queue.poll()
            if (next.atMs > nowMillis) nowMillis = next.atMs
            next.action()
            executed++
        }
        check(executed < MAX_STEPS) { "VirtualClock exceeded $MAX_STEPS steps" }
        nowMillis = maxOf(nowMillis, targetMs)
        return executed
    }

    fun drainDue(): Int = advanceTo(nowMillis)

    private companion object {
        const val MAX_STEPS = 100_000
    }
}

sealed class FaultRule {
    data class Delay(
        val delayMs: Long,
    ) : FaultRule()

    data class Drop(
        val reason: String = "fault-drop",
    ) : FaultRule()

    data class Duplicate(
        val copies: Int = 2,
        val spacingMs: Long = 5L,
    ) : FaultRule()

    data class NoAck(
        val csmMessageId: Int? = null,
    ) : FaultRule()

    data class CredentialRotation(
        val newSsid: String,
        val newPassphrase: String,
        val newChannel: Int = 36,
    ) : FaultRule()

    data class Disconnect(
        val reason: String = "simulated-ignition-off",
    ) : FaultRule()
}

data class AppliedFault(
    val tMs: Long,
    val rule: FaultRule,
    val detail: String,
)

class FaultInjector(
    private val clock: VirtualClock = VirtualClock(),
) {
    private val recorded = ArrayList<AppliedFault>()

    val appliedFaults: List<AppliedFault>
        get() = recorded.toList()

    fun applyToPeerReply(
        tMs: Long,
        rule: FaultRule,
        normalAction: PeerAction,
    ): List<PeerAction> {
        if (tMs > clock.nowMillis) clock.advanceTo(tMs)
        return when (rule) {
            is FaultRule.Drop -> {
                recorded += AppliedFault(tMs, rule, rule.reason)
                listOf(PeerAction.Drop(rule.reason))
            }

            is FaultRule.Delay -> {
                recorded += AppliedFault(tMs, rule, "delayMs=${rule.delayMs}")
                listOf(withDelay(normalAction, rule.delayMs))
            }

            is FaultRule.Duplicate -> {
                recorded += AppliedFault(tMs, rule, "copies=${rule.copies}")
                (0 until rule.copies).map { idx -> withDelay(normalAction, idx * rule.spacingMs) }
            }

            is FaultRule.NoAck -> {
                recorded += AppliedFault(tMs, rule, "noAck")
                emptyList()
            }

            is FaultRule.Disconnect -> {
                recorded += AppliedFault(tMs, rule, rule.reason)
                listOf(PeerAction.Eof())
            }

            is FaultRule.CredentialRotation -> {
                recorded += AppliedFault(tMs, rule, "ssid=${rule.newSsid}")
                listOf(normalAction)
            }
        }
    }

    fun rotateReceiverConfig(
        base: VirtualIap2Receiver.Config,
        rotation: FaultRule.CredentialRotation,
        tMs: Long = clock.nowMillis,
    ): VirtualIap2Receiver.Config {
        recorded += AppliedFault(tMs, rotation, "channel=${rotation.newChannel}")
        return base.copy(
            wifiSsid = rotation.newSsid,
            wifiPassphrase = rotation.newPassphrase,
            wifiChannel = rotation.newChannel,
        )
    }

    private fun withDelay(
        action: PeerAction,
        extraDelayMs: Long,
    ): PeerAction =
        when (action) {
            is PeerAction.SendAck -> PeerAction.SendAck(action.ackSequence, action.delayMs + extraDelayMs, action.peerSequence)
            is PeerAction.SendSyn ->
                PeerAction.SendSyn(action.peerSequence, action.sync, action.withMarker, action.delayMs + extraDelayMs)
            is PeerAction.SendSynAck ->
                PeerAction.SendSynAck(action.peerSequence, action.ackSequence, action.sync, action.delayMs + extraDelayMs)
            is PeerAction.SendData ->
                PeerAction.SendData(
                    action.peerSequence,
                    action.ackSequence,
                    action.sessionId,
                    action.payload,
                    action.delayMs + extraDelayMs,
                )
            is PeerAction.SendBytes ->
                PeerAction.SendBytes(action.bytes, action.delayMs + extraDelayMs, action.chunkSize, action.chunkIntervalMs)
            is PeerAction.Reset -> PeerAction.Reset(action.peerSequence, action.ackSequence, action.delayMs + extraDelayMs)
            is PeerAction.Eof -> PeerAction.Eof(action.delayMs + extraDelayMs)
            is PeerAction.Drop -> action
        }
}
