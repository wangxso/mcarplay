package com.mcarplay.app.session

import com.mcarplay.app.SessionHandoffOwnership
import com.mcarplay.app.airplay.AirPlayClient

/** 控制器现有 `currentClient` 槽的活读/活写端口；不缓存第二份身份。 */
internal interface CurrentClientSlot {
    var current: AirPlayClient?
}

/**
 * 控制器的同寿命连接协调器：持有跨轮 phase/action 的唯一提交点，并代理现有 registry、handoff、client 槽与具名 BT 请求。
 *
 * 不复制 active attempt、资源槽、关闭闩锁或身份；同一对象跨同一用户连接的端点重试复用。
 */
internal class ConnectionSession(
    private val registry: AttemptRegistry,
    private val handoff: SessionHandoffOwnership,
    private val clientSlot: CurrentClientSlot,
    private val bluetooth: BluetoothDetachRequests,
) {
    private val shadow = SessionShadow()
    private val stateHolder = SessionStateHolder()

    fun stateSnapshot(): SessionStateSnapshot = stateHolder.snapshot()

    fun commitTransition(
        event: SessionEvent,
        currentIdentity: SessionIdentity,
    ): SessionStateCommit = stateHolder.commit(event, currentIdentity)

    fun commitAndDispatch(
        event: SessionEvent,
        currentIdentity: SessionIdentity,
        dispatch: (SessionStateCommit) -> Unit,
    ): SessionStateCommit = stateHolder.commitAndDispatch(event, currentIdentity, dispatch)

    val latestShadowObservation: SessionShadowObservation?
        get() = shadow.latestObservation

    /** UNOBSERVED until the first decision site records a comparison in the current round. */
    fun shadowCoverage(): SessionShadowCoverage = shadow.coverage()

    /** Current round token; callbacks that can outlive a boundary carry this into [observeShadow]. */
    fun shadowRound(): Long = shadow.roundToken

    /** New round / explicit scenario boundary: coverage restarts at UNOBSERVED, telemetry bounds stay process-wide. */
    fun beginShadowRound(): Long = shadow.beginRound()

    /** Shadow compares the committed decision with the existing side-effect path; it never performs that path. */
    fun observeShadow(
        commit: SessionStateCommit,
        observedPhase: SessionPhase,
        observedActions: Set<SessionAction>,
        round: Long,
    ): SessionShadowObservation = shadow.observe(commit, observedPhase, observedActions, round)

    /** Compatibility observer retained for rollback and focused reducer tests. */
    fun observeShadow(
        input: SessionTransitionInput,
        observedPhase: SessionPhase,
        observedActions: Set<SessionAction>,
        round: Long,
    ): SessionShadowObservation = shadow.observe(input, observedPhase, observedActions, round)

    /** Bounded, identifier-free telemetry; null when the same comparison already produced a line. */
    fun shadowTelemetry(observation: SessionShadowObservation): String? = shadow.telemetry(observation)

    /** Release the seen-key reservation when the bounded FIFO rejects/drops the line. */
    fun releaseShadowTelemetry(observation: SessionShadowObservation) = shadow.releaseTelemetry(observation)

    fun activateAttempt(
        input: AttemptInput,
        scope: RealAttemptScope,
    ): Attempt {
        registry.activate(scope)
        return Attempt(input, scope)
    }

    fun detachEmptyEndpointAttempt(attempt: Attempt) {
        registry.detachIfActive(attempt.realScope)
    }

    fun handoffCancelled(attempt: Attempt): Boolean =
        attemptHandoffCancelled(attempt.scope) {
            handoff.owns(attempt.input.endpoint.observation)
        }

    fun publishClient(
        attempt: Attempt,
        client: AirPlayClient,
    ) {
        clientSlot.current = client
        registry.bindClient(client, attempt.realScope)
    }

    fun isCurrentClient(client: AirPlayClient): Boolean = clientSlot.current === client

    fun retireBluetoothForPairingRetry() = bluetooth.retireBluetoothForPairingRetry()

    fun dropBluetoothAfterEndpointTimeout() = bluetooth.dropBluetoothAfterEndpointTimeout()
}
