package com.mcarplay.app.session

/**
 * Opaque identity references are compared only by reference; transition code never reads mutable objects through them.
 * The observation is immutable and distinguishes RFCOMM rounds before an AttemptScope exists.
 */
internal data class SessionIdentity(
    val scope: Any? = null,
    val observation: Any? = null,
    val client: Any? = null,
    val generation: Long? = null,
) {
    fun sameScope(other: SessionIdentity): Boolean = scope != null && scope === other.scope

    fun matchesKnownParts(other: SessionIdentity): Boolean =
        (scope == null || other.scope == null || scope === other.scope) &&
            (observation == null || other.observation == null || observation == other.observation) &&
            (client == null || other.client == null || client === other.client) &&
            (generation == null || other.generation == null || generation == other.generation)

    fun matchesMediaRound(other: SessionIdentity): Boolean =
        scope != null &&
            other.scope != null &&
            scope === other.scope &&
            client != null &&
            other.client != null &&
            client === other.client &&
            generation != null &&
            other.generation != null &&
            generation == other.generation
}

/** Frozen facts from one existing decision site. A shadow event is never an imperative command. */
internal sealed interface SessionEvent {
    val identity: SessionIdentity

    data class StartRequested(
        override val identity: SessionIdentity,
        val alreadyRunning: Boolean,
        val sessionStarting: Boolean,
        val teardownPending: Boolean,
    ) : SessionEvent

    /**
     * [contextAvailable], [reconnectBlocked], [admissionRejected] and [ownershipLost] mirror the real early exits
     * of `onCarPlayEndpoint`; they keep the observed result attached to the branch that actually ran instead of
     * collapsing every `false` return into one advertised action.
     */
    data class EndpointObserved(
        override val identity: SessionIdentity,
        val observationCurrent: Boolean,
        val cancelled: Boolean,
        val late: Boolean,
        val refreshCredentials: Boolean,
        val endpointHasWifi: Boolean,
        val streaming: Boolean,
        val samePairingSlot: Boolean,
        val handoffBusyForPeer: Boolean,
        val bluetoothActive: Boolean,
        val contextAvailable: Boolean = true,
        val reconnectBlocked: Boolean = false,
        val admissionRejected: Boolean = false,
        val ownershipLost: Boolean = false,
    ) : SessionEvent

    data class SenderLinkClosed(
        override val identity: SessionIdentity,
        val keepNetworkByPolicy: Boolean,
        val wifiHandoffDetached: Boolean,
        val ownedHandoff: Boolean,
        val teardownPending: Boolean,
    ) : SessionEvent

    /**
     * [identity] is frozen from the round that is ending (its own scope/client/generation), not from whatever client
     * the controller happens to hold now. [identityComplete] is false when the round never produced an AirPlay client;
     * such an event can only be attributed by scope, and the transition keeps the scope check as the hard gate.
     */
    data class AttemptEnded(
        override val identity: SessionIdentity,
        val outcome: AttemptOutcome,
        val scopeActive: Boolean,
        val cancelled: Boolean,
        val recovered: Boolean,
        val pendingEndpoint: Boolean,
        val identityComplete: Boolean = true,
        val bluetoothActive: Boolean = false,
    ) : SessionEvent

    data class CtrlInvite(
        override val identity: SessionIdentity,
        val cancelled: Boolean,
        val disconnecting: Boolean,
        val sessionStarting: Boolean,
        val hasPendingEndpoint: Boolean,
        val hasClient: Boolean,
        val clientEnded: Boolean,
        val streaming: Boolean,
        val reconnectPolicyEnabled: Boolean,
    ) : SessionEvent

    data class MediaReady(
        override val identity: SessionIdentity,
    ) : SessionEvent

    data class DisconnectRequested(
        override val identity: SessionIdentity,
        val alreadyStopping: Boolean,
    ) : SessionEvent

    /** The per-attempt resource slots are about to be retired; Bluetooth ownership remains outside this cleanup. */
    data class RoundReset(
        override val identity: SessionIdentity,
    ) : SessionEvent

    /** The receiver ended the current media round; Bluetooth may remain available for another handoff. */
    data class ReceiverEnded(
        override val identity: SessionIdentity,
        val bluetoothActive: Boolean,
    ) : SessionEvent

    /** The terminal DisconnectTail completed and the next logical connection may begin. */
    data class TeardownCompleted(
        override val identity: SessionIdentity,
    ) : SessionEvent

    data class ActivityRecreated(
        override val identity: SessionIdentity,
    ) : SessionEvent
}

internal enum class AttemptOutcome {
    PAIRING_FAILED,
    OTHER_FAILURE,
}
