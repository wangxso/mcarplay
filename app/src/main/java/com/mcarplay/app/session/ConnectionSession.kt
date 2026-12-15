package com.mcarplay.app.session

import com.mcarplay.app.SessionHandoffOwnership
import com.mcarplay.app.airplay.AirPlayClient
import java.util.concurrent.atomic.AtomicLong

/** 控制器现有 `currentClient` 槽的活读/活写端口；不缓存第二份身份。 */
internal interface CurrentClientSlot {
    var current: AirPlayClient?
}

/**
 * 控制器的同寿命连接协调器：持有跨轮 phase/action 的唯一提交点与单调会话 round，
 * 并代理现有 registry、handoff、client 槽与具名 BT 请求。
 *
 * 不复制 active attempt、资源槽、关闭闩锁或身份；同一对象跨同一用户连接的端点重试复用。
 */
internal class ConnectionSession(
    private val registry: AttemptRegistry,
    private val handoff: SessionHandoffOwnership,
    private val clientSlot: CurrentClientSlot,
    private val bluetooth: BluetoothDetachRequests,
) {
    private val stateHolder = SessionStateHolder()
    private val round = AtomicLong(0L)

    fun stateSnapshot(): SessionStateSnapshot = stateHolder.snapshot()

    fun commitTransition(
        event: SessionEvent,
        currentIdentity: SessionIdentity,
    ): SessionStateCommit = stateHolder.commit(event, currentIdentity)

    /** Current monotonic round token; callbacks that can outlive a boundary carry this to their guard. */
    fun roundToken(): Long = round.get()

    /** Advances and returns the new round token at a start/disconnect boundary. */
    fun beginRound(): Long = round.incrementAndGet()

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
