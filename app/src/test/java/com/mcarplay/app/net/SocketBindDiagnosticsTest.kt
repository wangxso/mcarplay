package com.mcarplay.app.net

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.SocketException

class SocketBindDiagnosticsTest {
    @Test
    fun permissionFailuresMapToEperm() {
        assertEquals(SocketBindReason.EPERM, SocketBindDiagnostics.reason(SocketException("Operation not permitted")))
        assertEquals(SocketBindReason.EPERM, SocketBindDiagnostics.reason(SocketException("EPERM")))
        assertEquals(SocketBindReason.EPERM, SocketBindDiagnostics.reason(SocketException("Permission denied")))
    }

    @Test
    fun securityExceptionMapsToSecurity() {
        assertEquals(SocketBindReason.SECURITY, SocketBindDiagnostics.reason(SecurityException("denied")))
    }

    @Test
    fun unreachableNetworkMessagesMapToNetworkUnreachable() {
        assertEquals(
            SocketBindReason.NETWORK_UNREACHABLE,
            SocketBindDiagnostics.reason(SocketException("Network is unreachable")),
        )
        assertEquals(
            SocketBindReason.NETWORK_UNREACHABLE,
            SocketBindDiagnostics.reason(SocketException("ENETUNREACH (Network is unreachable)")),
        )
        assertEquals(
            SocketBindReason.NETWORK_UNREACHABLE,
            SocketBindDiagnostics.reason(SocketException("ENONET: Machine is not on the network")),
        )
    }

    @Test
    fun genericIoAndOtherFailuresStayDistinct() {
        assertEquals(SocketBindReason.SOCKET, SocketBindDiagnostics.reason(SocketException("connect failed")))
        assertEquals(SocketBindReason.SOCKET, SocketBindDiagnostics.reason(IOException("boom")))
        assertEquals(SocketBindReason.OTHER, SocketBindDiagnostics.reason(IllegalStateException("boom")))
    }
}
