package com.mcarplay.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.PortUnreachableException
import java.net.SocketException

class SyncSendPolicyTest {
    private val refused = PortUnreachableException("sendto failed: ECONNREFUSED (Connection refused)")

    @Test
    fun classifiesPortRefusalVariantsAndTransientNetworkErrors() {
        assertEquals(SyncFailureKind.PORT_REFUSED, classifySyncFailure(PortUnreachableException("unreachable")))
        assertEquals(SyncFailureKind.PORT_REFUSED, classifySyncFailure(SocketException("sendto failed: ECONNREFUSED")))
        assertEquals(SyncFailureKind.PORT_REFUSED, classifySyncFailure(IOException("Connection refused")))
        assertEquals(
            SyncFailureKind.PORT_REFUSED,
            classifySyncFailure(IOException("send failed", SocketException("connect: ECONNREFUSED"))),
        )
        assertEquals(SyncFailureKind.TRANSIENT, classifySyncFailure(IOException("Network is unreachable")))
        assertEquals(SyncFailureKind.TRANSIENT, classifySyncFailure(SocketException("ENETUNREACH")))
    }

    @Test
    fun refusedPortEntersDegradedOnceAndRetriesAtLowFrequency() {
        val policy = SyncSendPolicy()
        assertTrue(policy.retryIntervalMillis in 30_000L..60_000L)
        assertEquals(SyncSendPolicy.Outcome.None, policy.onSuccess())

        assertEquals(SyncSendPolicy.Outcome.EnteredDegraded, policy.onFailure(refused, 0L))
        assertEquals(SyncSendPolicy.State.DEGRADED, policy.state)
        assertEquals(0L, policy.degradedRetries)

        val firstRetry = policy.onFailure(refused, 30_000L)
        assertTrue(firstRetry is SyncSendPolicy.Outcome.RetryDegraded)
        assertEquals(1L, (firstRetry as SyncSendPolicy.Outcome.RetryDegraded).retries)
        val secondRetry = policy.onFailure(IOException("ECONNREFUSED"), 60_000L)
        assertTrue(secondRetry is SyncSendPolicy.Outcome.RetryDegraded)
        assertEquals(2L, (secondRetry as SyncSendPolicy.Outcome.RetryDegraded).retries)
        assertEquals(SyncSendPolicy.State.DEGRADED, policy.state)
        assertEquals(2L, policy.degradedRetries)
    }

    @Test
    fun degradedRecoveryNeedsConsecutiveSuccessfulProbes() {
        val policy = SyncSendPolicy()
        policy.onFailure(refused, 0L)
        policy.onFailure(refused, 30_000L)

        val firstSuccess = policy.onSuccess()
        assertTrue(firstSuccess is SyncSendPolicy.Outcome.DegradedConfirm)
        assertEquals(1, (firstSuccess as SyncSendPolicy.Outcome.DegradedConfirm).consecutive)
        assertEquals("单次 UDP send 成功不能退出降级", SyncSendPolicy.State.DEGRADED, policy.state)

        val failure = policy.onFailure(refused, 31_000L)
        assertTrue(failure is SyncSendPolicy.Outcome.RetryDegraded)
        assertEquals(2L, (failure as SyncSendPolicy.Outcome.RetryDegraded).retries)

        assertTrue(policy.onSuccess() is SyncSendPolicy.Outcome.DegradedConfirm)
        val recovered = policy.onSuccess()
        assertTrue(recovered is SyncSendPolicy.Outcome.DegradedRecovered)
        assertEquals(2L, (recovered as SyncSendPolicy.Outcome.DegradedRecovered).retries)
        assertEquals(SyncSendPolicy.State.NORMAL, policy.state)
        assertEquals(0L, policy.degradedRetries)
        assertEquals(SyncSendPolicy.Outcome.None, policy.onSuccess())
    }

    @Test
    fun transientNetworkErrorKeepsGraceRecoverySemantics() {
        val policy = SyncSendPolicy(graceMillis = 3_000L)
        val transient = IOException("Network is unreachable")

        val first = policy.onFailure(transient, 1_000L)
        assertTrue(first is SyncSendPolicy.Outcome.TransientRetry)
        assertTrue((first as SyncSendPolicy.Outcome.TransientRetry).firstFailure)
        assertEquals(SyncSendPolicy.State.TRANSIENT_FAILING, policy.state)

        val second = policy.onFailure(transient, 2_000L)
        assertTrue(second is SyncSendPolicy.Outcome.TransientRetry)
        assertTrue(!(second as SyncSendPolicy.Outcome.TransientRetry).firstFailure)

        val recovered = policy.onSuccess()
        assertTrue(recovered is SyncSendPolicy.Outcome.TransientRecovered)
        assertEquals(2, (recovered as SyncSendPolicy.Outcome.TransientRecovered).dropped)
        assertEquals(SyncSendPolicy.State.NORMAL, policy.state)
    }

    @Test
    fun transientFailureGivesUpAfterGrace() {
        val policy = SyncSendPolicy(graceMillis = 3_000L)
        val transient = IOException("ENETUNREACH")
        assertTrue(policy.onFailure(transient, 1_000L) is SyncSendPolicy.Outcome.TransientRetry)
        assertTrue(policy.onFailure(transient, 3_999L) is SyncSendPolicy.Outcome.TransientRetry)
        assertEquals(SyncSendPolicy.Outcome.GiveUp, policy.onFailure(transient, 4_000L))
        assertEquals(SyncSendPolicy.State.NORMAL, policy.state)
    }

    @Test
    fun refusalDuringTransientFailureStillEntersDegradedOnce() {
        val policy = SyncSendPolicy()
        assertTrue(policy.onFailure(IOException("temporary route error"), 0L) is SyncSendPolicy.Outcome.TransientRetry)
        assertEquals(SyncSendPolicy.Outcome.EnteredDegraded, policy.onFailure(refused, 1_000L))
        assertEquals(SyncSendPolicy.State.DEGRADED, policy.state)
        assertTrue(policy.onFailure(refused, 2_000L) is SyncSendPolicy.Outcome.RetryDegraded)
    }

    @Test
    fun healthyReceiverNeverChangesBehavior() {
        val policy = SyncSendPolicy()
        repeat(120) {
            assertEquals(SyncSendPolicy.Outcome.None, policy.onSuccess())
            assertEquals(SyncSendPolicy.State.NORMAL, policy.state)
        }
        assertEquals(0L, policy.degradedRetries)
    }
}
