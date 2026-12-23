package com.mcarplay.app.carlife

import android.app.ActivityManager
import android.app.Application
import com.mcarplay.app.diagnostics.DiagnosticCode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class CarLifeSessionTest {
    @Test
    fun stopPreservesLastListenerFailureForReportAfterConnectorIsReleased() {
        var now = 0L
        val connector =
            CarLifeChannelConnector(
                connect = { throw ConnectException("connection refused") },
                sleep = { now += 2 },
                nowMs = { now },
            )
        org.junit.Assert.assertThrows(CarLifeListenerTimeoutException::class.java) { connector.connectAll(timeoutMs = 1) }
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {}, entryRetryExperiment = true)
        field("connector").set(session, connector)
        (field("running").get(session) as AtomicBoolean).set(true)
        session.stop()
        val summary = session.diagnosticSummary()
        assertNull(field("connector").get(session))
        assertTrue(summary, summary.contains("lastFailedPort=7240 lastFailure=REFUSED"))
        assertTrue(summary, summary.contains("timedOut=true stopped=true"))
    }

    @Test
    fun stoppingSleepingHeartbeatDoesNotReachUncaughtHandler() {
        repeat(20) {
            val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {}, entryRetryExperiment = true)
            val running = field("running").get(session) as AtomicBoolean
            running.set(true)
            CarLifeSession::class.java
                .getDeclaredMethod("startHeartbeat")
                .apply { isAccessible = true }
                .invoke(session)
            val heartbeat = field("heartbeatThread").get(session) as Thread
            val uncaught = AtomicReference<Throwable?>()
            heartbeat.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> uncaught.set(error) }
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (heartbeat.state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                    Thread.yield()
                }
                assertTrue("Heartbeat must be sleeping before cancellation", heartbeat.state == Thread.State.TIMED_WAITING)
            } finally {
                session.stop()
                heartbeat.join(2_000)
            }
            assertFalse("Stopped heartbeat must terminate", heartbeat.isAlive)
            assertFalse(session.isRunning)
            assertNull("Normal stop must not produce a FATAL exception", uncaught.get())
            assertNull(field("heartbeatThread").get(session))
            session.stop()
        }
    }

    @Test
    fun heartbeatStartedAfterStopExitsWithoutSending() {
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {}, entryRetryExperiment = true)
        CarLifeSession::class.java
            .getDeclaredMethod("startHeartbeat")
            .apply { isAccessible = true }
            .invoke(session)
        val heartbeat = field("heartbeatThread").get(session) as Thread
        heartbeat.join(2_000)
        assertFalse(heartbeat.isAlive)
        assertFalse(session.isRunning)
    }

    @Test
    fun blockedEntryMessageKeepsOriginalCauseAndAction() {
        val timeout = CarLifeListenerTimeoutException("CarLife listener wait deadline: ECONNREFUSED")
        val message = CarLifeSession.clientFailureMessage(timeout, DiagnosticCode.CARWITH_ENTRY_BLOCKED)
        assertTrue(message.startsWith(CarLifeSession.ENTRY_BLOCKED_HINT))
        assertTrue("Original cause must stay in the report", message.contains("ECONNREFUSED"))
    }

    @Test
    fun protocolSilentMessageExplainsPortsAreNotAValidSession() {
        val message =
            CarLifeSession.clientFailureMessage(
                "CarLife 关键通道 VIDEO 已断开",
                DiagnosticCode.CARWITH_PROTOCOL_SILENT,
            )
        assertTrue(message.startsWith(CarLifeSession.PROTOCOL_SILENT_HINT))
    }

    @Test
    fun genericFailureDoesNotAddCarWithEntryAdvice() {
        assertEquals(
            "CarLife 客户端失败：reset",
            CarLifeSession.clientFailureMessage(ConnectException("reset"), DiagnosticCode.CARWITH_FAILED),
        )
        assertFalse(
            CarLifeSession.clientFailureMessage(IOException("cancelled"), DiagnosticCode.CARWITH_FAILED).contains("七路"),
        )
    }

    @Test
    fun listenerTimeoutWithObservedNotificationEndsAsListenersPending() {
        var ended: String? = null
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = { ended = it },
                log = {},
                notificationSnapshot = {
                    CarWithNotificationSnapshot(
                        probeState = NotificationProbeState.CONNECTED,
                        postEvents = 1,
                        foregroundPostEvents = 1,
                        activeNotifications = 1,
                        activeForegroundNotifications = 1,
                    )
                },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        invokeFail(session, CarLifeListenerTimeoutException("CarLife listener wait deadline: ECONNREFUSED"))

        assertEquals(DiagnosticCode.CARWITH_LISTENERS_PENDING, session.endDiagnosticCode)
        assertTrue(ended.orEmpty().startsWith(CarLifeSession.LISTENERS_PENDING_HINT))
        assertFalse(session.entryBlockedSuspected)
    }

    @Test
    fun allPortsWithoutCommandFramesEndsAsProtocolSilent() {
        val connector = CarLifeChannelConnector(connect = { java.net.Socket() })
        connector.connectAll(timeoutMs = 100)
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {}, entryRetryExperiment = true)
        field("connector").set(session, connector)
        (field("running").get(session) as AtomicBoolean).set(true)
        invokeFail(session, "CarLife 关键通道 VIDEO 已断开")

        assertEquals(DiagnosticCode.CARWITH_PROTOCOL_SILENT, session.endDiagnosticCode)
    }

    @Test
    fun newSessionEndsWithGenericCarWithCode() {
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {}, entryRetryExperiment = true)
        assertEquals(DiagnosticCode.CARWITH_FAILED, session.endDiagnosticCode)
    }

    @Test
    fun disabledRouteGuidanceDoesNotConstructOrClearTheHudSource() {
        var cues = 0
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = {},
                onHudGuidance = { cues++ },
            )
        assertNull(field("hudSource").get(session))
        assertFalse(session.handleHudFrame(hudFrame(CarLifeChannel.COMMAND, CarLifeHudSource.CAPABILITIES, ByteArray(0))))
        (field("running").get(session) as AtomicBoolean).set(true)
        session.stop()
        assertEquals(0, cues)
    }

    @Test
    fun enabledRouteGuidanceClearsTheHudStateWhenTheSessionStops() {
        val cues = mutableListOf<CarLifeHudCue?>()
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = {},
                enableCarLifeHud = true,
                onHudGuidance = { cues += it },
            )
        assertTrue(field("hudSource").get(session) is CarLifeHudSource)
        (field("running").get(session) as AtomicBoolean).set(true)
        session.stop()
        assertEquals(listOf<CarLifeHudCue?>(null), cues)
    }

    @Test
    fun hudCapabilityIsSwallowedBeforeVideoAndSubscribesOnlyAfterConfirmation() {
        val sent = ByteArrayOutputStream()
        val session = hudSession()
        val cipher = CarLifePayloadCipher(ByteArray(16))
        attachHudConnector(session, sent)
        val hud = field("hudSource").get(session) as CarLifeHudSource
        assertTrue(hud.beginQuery())
        try {
            assertTrue(
                session.handleHudFrame(
                    hudFrame(CarLifeChannel.COMMAND, CarLifeHudSource.CAPABILITIES, cipher.encrypt(capability())),
                ),
            )
            assertEquals("No capability response may be consumed before VIDEO_RUNNING", 0, sent.size())

            setVideoRunning(session, cipher)
            assertTrue(
                session.handleHudFrame(
                    hudFrame(CarLifeChannel.COMMAND, CarLifeHudSource.CAPABILITIES, cipher.encrypt(capability())),
                ),
            )
            val subscribe = readCarLifeSocket(ByteArrayInputStream(sent.toByteArray()), CarLifeChannel.COMMAND.port)
            assertEquals(CarLifeHudSource.SUBSCRIBE, subscribe.kind)
            assertArrayEquals(CarLifeHudSource.moduleRequest(), cipher.decrypt(subscribe.payload))
        } finally {
            session.stop()
        }
    }

    @Test
    fun hudCapabilityDecryptFailureDoesNotSubscribeOrRetryTheSameQuery() {
        val sent = ByteArrayOutputStream()
        val session = hudSession()
        val cipher = CarLifePayloadCipher(ByteArray(16))
        attachHudConnector(session, sent)
        setVideoRunning(session, cipher)
        val hud = field("hudSource").get(session) as CarLifeHudSource
        assertTrue(hud.beginQuery())
        try {
            assertTrue(
                session.handleHudFrame(
                    hudFrame(CarLifeChannel.COMMAND, CarLifeHudSource.CAPABILITIES, byteArrayOf(1, 2, 3)),
                ),
            )
            assertEquals(0, sent.size())

            assertTrue(
                session.handleHudFrame(
                    hudFrame(CarLifeChannel.COMMAND, CarLifeHudSource.CAPABILITIES, cipher.encrypt(capability())),
                ),
            )
            assertEquals("A failed capability response must fail closed for this session", 0, sent.size())
        } finally {
            session.stop()
        }
    }

    @Test
    fun hudTurnPublishesValidatedCueAndDataCloseClearsIt() {
        val sent = ByteArrayOutputStream()
        val cues = mutableListOf<CarLifeHudCue?>()
        val session = hudSession(cues)
        val cipher = CarLifePayloadCipher(ByteArray(16))
        attachHudConnector(session, sent)
        setVideoRunning(session, cipher)
        val hud = field("hudSource").get(session) as CarLifeHudSource
        assertTrue(hud.beginQuery())
        try {
            assertTrue(
                session.handleHudFrame(
                    hudFrame(CarLifeChannel.COMMAND, CarLifeHudSource.CAPABILITIES, cipher.encrypt(capability())),
                ),
            )
            assertTrue(
                session.handleHudFrame(
                    hudFrame(CarLifeChannel.DATA, CarLifeHudSource.NEXT_TURN, cipher.encrypt(turn())),
                ),
            )
            assertEquals(CarLifeHudCue(turn = 7, meters = 35), cues.last())

            CarLifeSession::class.java
                .getDeclaredMethod("connectionClosed", CarLifeChannel::class.java)
                .apply { isAccessible = true }
                .invoke(session, CarLifeChannel.DATA)
            assertNull(cues.last())
        } finally {
            session.stop()
        }
    }

    @Test
    fun lockedDozeSessionDefersEntryUntilPowerReadyAndRequestsOnlyOnce() {
        var power =
            EntryPowerState(
                interactive = false,
                keyguardLocked = true,
                deviceIdle = true,
            )
        var requests = 0
        val lines = mutableListOf<String>()
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = { lines += it },
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                entryPowerState = { power },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        try {
            invokeCompatibleEntry(session)
            invokeCompatibleEntry(session)
            assertEquals(0, requests)
            assertEquals(true, field("entryDeferred").get(session))
            assertEquals(1, lines.count { CarLifeSession.ENTRY_DEFERRED_MESSAGE in it })

            power = EntryPowerState(interactive = true, keyguardLocked = true, deviceIdle = true)
            session.retryCompatibleEntryOnPowerReady()
            assertEquals(0, requests)

            power = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = true)
            session.retryCompatibleEntryOnPowerReady()
            assertEquals("Unlocking while still in Doze must keep waiting", 0, requests)

            power = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false)
            session.retryCompatibleEntryOnPowerReady()
            assertEquals(1, requests)
            assertEquals(false, field("entryDeferred").get(session))
            assertEquals(CarLifeSession.EntryRoute.CARWITH_ENTRY, field("entryRoute").get(session))

            repeat(5) { session.retryCompatibleEntryOnPowerReady() }
            invokeCompatibleEntry(session)
            assertEquals(1, requests)
        } finally {
            session.stop()
        }
    }

    @Test
    fun foregroundUnlockedSessionRequestsEntryOnceAndIgnoresWakeEvents() {
        var requests = 0
        val lines = mutableListOf<String>()
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = { lines += it },
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                entryPowerState = { EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false) },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        try {
            invokeCompatibleEntry(session)
            invokeCompatibleEntry(session)
            session.retryCompatibleEntryOnPowerReady()
            assertEquals(1, requests)
            assertTrue(lines.none { CarLifeSession.ENTRY_DEFERRED_MESSAGE in it })
        } finally {
            session.stop()
        }
    }

    @Test
    fun stoppedSessionNeverRetriesDeferredEntryOnPowerReady() {
        var power =
            EntryPowerState(
                interactive = false,
                keyguardLocked = true,
                deviceIdle = true,
            )
        var requests = 0
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                entryPowerState = { power },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        invokeCompatibleEntry(session)
        assertEquals(0, requests)

        session.stop()
        power = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false)
        session.retryCompatibleEntryOnPowerReady()
        invokeCompatibleEntry(session)
        assertEquals(0, requests)
        assertEquals("Early STOP keeps the deferred reason in its diagnostic summary", true, field("entryDeferred").get(session))
        assertTrue(session.diagnosticSummary().contains("entryDeferred=true"))
    }

    @Test
    fun earlyManualStopAfterBackgroundEntryKeepsBlockedSuspicion() {
        val session = backgroundEntrySession()
        (field("running").get(session) as AtomicBoolean).set(true)
        invokeCompatibleEntry(session)
        assertFalse(session.entryBlockedSuspected)

        session.markManualUserStop()
        session.stop()
        assertTrue(session.entryBlockedSuspected)
        assertEquals(DiagnosticCode.CARWITH_ENTRY_BLOCKED, session.endDiagnosticCode)
        assertTrue(session.diagnosticSummary().contains("entryBlockedSuspected=true"))
    }

    @Test
    fun nonManualTeardownAfterBackgroundEntryDoesNotMarkBlockedSuspicion() {
        val session = backgroundEntrySession()
        (field("running").get(session) as AtomicBoolean).set(true)
        invokeCompatibleEntry(session)
        session.stop()
        assertFalse(session.entryBlockedSuspected)
        assertEquals(DiagnosticCode.CARWITH_FAILED, session.endDiagnosticCode)
    }

    @Test
    fun timeoutWhileEntryDeferredEndsAsDeferredNotBlocked() {
        var ended: String? = null
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = { ended = it },
                log = {},
                isAppInForeground = { false },
                requestPublicEntry = { error("deferred entry must not request while locked") },
                entryPowerState = {
                    EntryPowerState(interactive = false, keyguardLocked = true, deviceIdle = true)
                },
                notificationSnapshot = { CarWithNotificationSnapshot() },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        invokeCompatibleEntry(session)
        assertTrue(field("entryDeferred").get(session) as Boolean)
        invokeFail(session, CarLifeListenerTimeoutException("CarLife listener wait deadline: ECONNREFUSED"))

        assertEquals(DiagnosticCode.CARWITH_ENTRY_DEFERRED, session.endDiagnosticCode)
        assertFalse(session.entryBlockedSuspected)
        assertTrue(ended.orEmpty().startsWith(CarLifeSession.ENTRY_DEFERRED_HINT))
        val summary = session.diagnosticSummary()
        assertTrue(summary, summary.contains("entry=NOT_REQUESTED"))
        assertTrue(summary, summary.contains("entryDeferred=true"))
        assertTrue(summary, summary.contains("code=CARWITH_ENTRY_DEFERRED"))
    }

    @Test
    fun nullWakeRegistrarFallsBackToLegacyEntryRequestWhileLocked() {
        var requests = 0
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                entryPowerState = {
                    EntryPowerState(interactive = false, keyguardLocked = true, deviceIdle = true)
                },
                entryPowerWakeRegistrar = { null },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        CarLifeSession::class.java
            .getDeclaredMethod("startEntryWakeWatch")
            .apply { isAccessible = true }
            .invoke(session)
        invokeCompatibleEntry(session)
        invokeCompatibleEntry(session)
        assertEquals(1, requests)
        assertFalse(field("entryDeferred").get(session) as Boolean)
    }

    @Test
    fun throwingWakeRegistrarFallsBackToLegacyEntryRequestWhileLocked() {
        var requests = 0
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                entryPowerState = {
                    EntryPowerState(interactive = false, keyguardLocked = true, deviceIdle = true)
                },
                entryPowerWakeRegistrar = { throw IllegalStateException("registration unavailable") },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        CarLifeSession::class.java
            .getDeclaredMethod("startEntryWakeWatch")
            .apply { isAccessible = true }
            .invoke(session)
        invokeCompatibleEntry(session)
        assertEquals(1, requests)
        assertFalse(field("entryDeferred").get(session) as Boolean)
    }

    @Test
    fun connectedSessionDoesNotRelaunchEntryAfterLockAndUnlock() {
        var now = 0L
        var power = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false)
        var requests = 0
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                entryPowerState = { power },
                entryClockMs = { now },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        invokeCompatibleEntry(session)
        assertEquals(1, requests)
        CarLifeSession::class.java
            .getDeclaredMethod("markSevenPortsReady")
            .apply { isAccessible = true }
            .invoke(session)
        now = 1_000L
        power = EntryPowerState(interactive = false, keyguardLocked = true, deviceIdle = true)
        session.retryCompatibleEntryOnPowerReady()
        now = 10_000L
        power = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false)
        session.retryCompatibleEntryOnPowerReady()
        session.retryCompatibleEntryAfterThrottle()
        assertEquals(1, requests)
    }

    @Test
    fun retryClaimAfterPortsReadyDoesNotLaunchEntry() {
        var requests = 0
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                entryPowerState = { EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false) },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        CarLifeSession::class.java
            .getDeclaredMethod("markSevenPortsReady")
            .apply { isAccessible = true }
            .invoke(session)
        CarLifeSession::class.java
            .getDeclaredMethod(
                "performCompatibleEntryRequest",
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            .invoke(session, true, false)
        assertEquals(0, requests)
        assertTrue(session.diagnosticSummary().contains("entry=NOT_REQUESTED"))
    }

    @Test
    fun experimentDisabledKeepsLegacyOneShotEntryWhileLocked() {
        var requests = 0
        var registered = false
        var powerReads = 0
        val lines = mutableListOf<String>()
        val session =
            CarLifeSession(
                Application(),
                onAccessUnit = {},
                onEnded = {},
                log = { lines += it },
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                entryPowerState = {
                    powerReads++
                    EntryPowerState(interactive = false, keyguardLocked = true, deviceIdle = true)
                },
                entryPowerWakeRegistrar = {
                    registered = true
                    AutoCloseable { }
                },
                entryRetryExperiment = false,
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        CarLifeSession::class.java
            .getDeclaredMethod("startEntryWakeWatch")
            .apply { isAccessible = true }
            .invoke(session)
        invokeCompatibleEntry(session)
        invokeCompatibleEntry(session)
        session.retryCompatibleEntryOnPowerReady()
        session.retryCompatibleEntryAfterThrottle()

        assertEquals("The old path requests once even while locked", 1, requests)
        assertFalse("The experiment must not register a power receiver", registered)
        assertFalse(field("entryDeferred").get(session) as Boolean)
        assertTrue(lines.none { CarLifeSession.ENTRY_DEFERRED_MESSAGE in it })
        assertEquals("The disabled experiment must not read the power state at all", 0, powerReads)
        assertFalse("Disabled experiment keeps the old summary fields", session.diagnosticSummary().contains("entryDeferred="))
        session.stop()
    }

    @Test
    fun attachedDeferredEntryReleasesOnceAfterUnlockAndClearsDeferredFlag() {
        var now = 0L
        var power = EntryPowerState(interactive = false, keyguardLocked = true, deviceIdle = true)
        var requests = 0
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                entryPowerState = { power },
                entryClockMs = { now },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        CarLifeSession::class.java
            .getDeclaredMethod("markSevenPortsReady")
            .apply { isAccessible = true }
            .invoke(session)
        invokeCompatibleEntry(session)
        assertEquals(0, requests)
        assertEquals(true, field("entryDeferred").get(session))

        now = 100L
        power = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false)
        session.retryCompatibleEntryOnPowerReady()
        assertEquals(1, requests)
        assertEquals(false, field("entryDeferred").get(session))
        assertEquals(CarLifeSession.EntryRoute.CARWITH_ENTRY, field("entryRoute").get(session))

        session.retryCompatibleEntryOnPowerReady()
        assertEquals(1, requests)
    }

    @Test
    fun videoArrivalCancelsAttachedDeferredEntryBeforeUnlock() {
        var now = 0L
        var power = EntryPowerState(interactive = false, keyguardLocked = true, deviceIdle = true)
        var requests = 0
        val session =
            CarLifeSession(
                Application(),
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                entryPowerState = { power },
                entryClockMs = { now },
                entryRetryExperiment = true,
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        CarLifeSession::class.java
            .getDeclaredMethod("markSevenPortsReady")
            .apply { isAccessible = true }
            .invoke(session)
        invokeCompatibleEntry(session)
        assertEquals(true, field("entryDeferred").get(session))

        // 视频在解锁前到达：附着无视频的补请求前提消失。
        session.handleVideo(
            CarLifeFrame(
                channel = CarLifeChannel.VIDEO.port,
                kind = CarLifeProtocol.VIDEO_FRAME,
                timestamp = 1,
                reserved = 0,
                payload = byteArrayOf(0, 0, 0, 1, 0x65, 0x80.toByte(), 1, 2),
            ),
        )
        session.handleVideo(
            CarLifeFrame(
                channel = CarLifeChannel.VIDEO.port,
                kind = CarLifeProtocol.VIDEO_FRAME,
                timestamp = 2,
                reserved = 0,
                payload = byteArrayOf(0, 0, 0, 1, 0x41, 0x80.toByte(), 3, 4),
            ),
        )
        assertTrue("Video arrival clears the deferred flag", !(field("entryDeferred").get(session) as Boolean))

        now = 100L
        power = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false)
        session.retryCompatibleEntryOnPowerReady()
        assertEquals("Unlock after video must not open the entry", 0, requests)

        // 纵深防御：即便策略层仍给了附着补请求，执行阶段看到已有视频也会放弃。
        CarLifeSession::class.java
            .getDeclaredMethod(
                "performCompatibleEntryRequest",
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            .invoke(session, true, true)
        assertEquals(0, requests)
        assertFalse(field("entryDeferred").get(session) as Boolean)
    }

    @Test
    fun ordinaryRetryRejectedAfterPortsReadyRefundsRequestBudget() {
        var requests = 0
        var power = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false)
        var now = 0L
        val session =
            CarLifeSession(
                Application(),
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                entryPowerState = { power },
                entryClockMs = { now },
                entryRetryExperiment = true,
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        invokeCompatibleEntry(session)
        assertEquals(1, requests)
        val policy = field("entryRetryPolicy").get(session) as CarLifeEntryRetryPolicy
        assertEquals(1, policy.readyRequestCount)

        // 决策已返回 REQUEST 并消耗预算后，七口恰好就绪——执行阶段的 claim 必须拒绝该普通重试。
        now = 1_000L
        power = EntryPowerState(interactive = false, keyguardLocked = true, deviceIdle = true)
        session.retryCompatibleEntryOnPowerReady()
        now = 10_000L
        power = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false)
        assertEquals(CarLifeEntryRetryPolicy.Decision.REQUEST, policy.onPowerStateChanged(10_000L, power))
        assertEquals(2, policy.readyRequestCount)
        CarLifeSession::class.java
            .getDeclaredMethod("markSevenPortsReady")
            .apply { isAccessible = true }
            .invoke(session)
        CarLifeSession::class.java
            .getDeclaredMethod(
                "performCompatibleEntryRequest",
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            .invoke(session, true, false)
        assertEquals(1, requests)
        assertEquals("A rejected ordinary retry refunds the consumed request budget", 1, policy.readyRequestCount)
    }

    @Test
    fun connectedPortsCancelScheduledRetryWork() {
        var now = 0L
        var power = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false)
        var requests = 0
        var scheduledClosed = false
        var scheduledWork: (() -> Unit)? = null
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                entryPowerState = { power },
                dispatchEntryWork = { it() },
                scheduleEntryRetry = { _, work ->
                    scheduledWork = work
                    AutoCloseable { scheduledClosed = true }
                },
                entryClockMs = { now },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        invokeCompatibleEntry(session)
        now = 100L
        power = EntryPowerState(interactive = false, keyguardLocked = true, deviceIdle = true)
        session.retryCompatibleEntryOnPowerReady()
        now = 500L
        power = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false)
        session.retryCompatibleEntryOnPowerReady()
        val work = scheduledWork ?: error("throttled wake must schedule a retry")
        assertFalse(scheduledClosed)

        CarLifeSession::class.java
            .getDeclaredMethod("markSevenPortsReady")
            .apply { isAccessible = true }
            .invoke(session)
        assertTrue(scheduledClosed)
        now = 3_000L
        work.invoke()
        assertEquals(1, requests)
    }

    @Test
    fun throttledWakeSchedulesSingleRetryWithoutAnotherBroadcast() {
        var now = 0L
        var power = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false)
        var requests = 0
        var scheduledDelay: Long? = null
        var scheduledWork: (() -> Unit)? = null
        var scheduledCount = 0
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                entryPowerState = { power },
                dispatchEntryWork = { it() },
                scheduleEntryRetry = { delayMs, work ->
                    scheduledCount++
                    scheduledDelay = delayMs
                    scheduledWork = work
                    AutoCloseable { }
                },
                entryClockMs = { now },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        invokeCompatibleEntry(session)
        assertEquals(1, requests)

        now = 100L
        power = EntryPowerState(interactive = false, keyguardLocked = true, deviceIdle = true)
        session.retryCompatibleEntryOnPowerReady()
        now = 500L
        power = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false)
        session.retryCompatibleEntryOnPowerReady()
        assertEquals(1, requests)
        assertEquals(1, scheduledCount)
        assertEquals(2_500L, scheduledDelay)

        val work = scheduledWork ?: error("throttled wake must schedule a retry")
        now = 3_000L
        work.invoke()
        assertEquals(2, requests)
        session.retryCompatibleEntryAfterThrottle()
        assertEquals(2, requests)
    }

    private fun backgroundEntrySession(): CarLifeSession =
        CarLifeSession(
            Application(),
            entryRetryExperiment = true,
            onAccessUnit = {},
            onEnded = {},
            log = {},
            isAppInForeground = { false },
            requestPublicEntry = { CarLifeLauncher.EntryLaunchResult.REQUESTED },
            requestLegacyEntry = { error("public entry succeeded") },
            requestSettingsEntry = { error("public entry succeeded") },
            entryPowerState = { EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false) },
        )

    @Test
    fun powerWakeDispatchesEntryWorkAndStopsWatchingOnTeardown() {
        var power =
            EntryPowerState(
                interactive = false,
                keyguardLocked = true,
                deviceIdle = true,
            )
        var requests = 0
        var capturedWake: (() -> Unit)? = null
        var registrationClosed = false
        var pendingWork: (() -> Unit)? = null
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                entryPowerState = { power },
                entryPowerWakeRegistrar = { onWake ->
                    capturedWake = onWake
                    AutoCloseable { registrationClosed = true }
                },
                dispatchEntryWork = { work -> pendingWork = work },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        CarLifeSession::class.java
            .getDeclaredMethod("startEntryWakeWatch")
            .apply { isAccessible = true }
            .invoke(session)
        invokeCompatibleEntry(session)
        assertEquals(0, requests)

        power = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false)
        val wake = capturedWake ?: error("wake callback must be registered")
        wake.invoke()
        assertEquals("Broadcast callback must only enqueue background work", 0, requests)
        val work = pendingWork ?: error("wake must dispatch entry work")
        work.invoke()
        assertEquals(1, requests)

        session.stop()
        assertTrue(registrationClosed)
    }

    @Test
    fun cancellationDuringEntryRequestDoesNotLaunchLegacyServiceOrSettings() {
        lateinit var session: CarLifeSession
        session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    session.stop()
                    CarLifeLauncher.EntryLaunchResult.MISSING
                },
                requestLegacyEntry = { error("must not launch after stop") },
                requestSettingsEntry = { error("must not launch after stop") },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        CarLifeSession::class.java
            .getDeclaredMethod("requestCompatibleEntry")
            .apply { isAccessible = true }
            .invoke(session)
        assertFalse(session.isRunning)
    }

    @Test
    fun attachedSessionWithoutVideoRequestsTheEntryOnce() {
        var requests = 0
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                attachedFirstFrameWaitMs = 10,
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        repeat(2) {
            startAttachWatch(session).join(2_000)
        }
        assertEquals(1, requests)
        assertEquals(CarLifeSession.EntryRoute.CARWITH_ENTRY, field("entryRoute").get(session))
    }

    @Test
    fun stoppedAttachedSessionNeverRequestsTheEntry() {
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = { error("must not launch after stop") },
                attachedFirstFrameWaitMs = 60_000,
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        val watch = startAttachWatch(session)
        session.stop()
        watch.join(2_000)
        assertFalse(watch.isAlive)
    }

    private fun startAttachWatch(session: CarLifeSession): Thread {
        CarLifeSession::class.java
            .getDeclaredMethod("startAttachedFirstFrameWatch")
            .apply { isAccessible = true }
            .invoke(session)
        return field("attachWatchThread").get(session) as Thread
    }

    private fun invokeCompatibleEntry(session: CarLifeSession) {
        CarLifeSession::class.java
            .getDeclaredMethod("requestCompatibleEntry")
            .apply { isAccessible = true }
            .invoke(session)
    }

    private fun invokeFail(
        session: CarLifeSession,
        failure: Exception,
    ) {
        CarLifeSession::class.java
            .getDeclaredMethod("fail", Exception::class.java)
            .apply { isAccessible = true }
            .invoke(session, failure)
    }

    private fun invokeFail(
        session: CarLifeSession,
        message: String,
    ) {
        CarLifeSession::class.java
            .getDeclaredMethod("fail", String::class.java, Exception::class.java)
            .apply { isAccessible = true }
            .invoke(session, message, null)
    }

    @Test
    fun defaultLaunchStrategyAttachesBeforeRequestingAnEntry() {
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {}, entryRetryExperiment = true)
        assertEquals(CarLifeLaunchStrategy.COMPATIBLE, field("launchStrategy").get(session))
    }

    @Test
    fun onlyTopImportanceCountsAsForeground() {
        assertTrue(CarLifeLauncher.isForegroundImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND))
        assertTrue("Unfilled importance must not raise a false warning", CarLifeLauncher.isForegroundImportance(0))
        assertFalse(CarLifeLauncher.isForegroundImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE))
        assertFalse(CarLifeLauncher.isForegroundImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE))
        assertFalse(CarLifeLauncher.isForegroundImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED))
    }

    @Test
    fun onlyExplicitMiuiDenialTriggersBackgroundStartGuidance() {
        assertEquals(true, CarLifeLauncher.isBackgroundStartModeAllowed(android.app.AppOpsManager.MODE_ALLOWED))
        assertEquals(false, CarLifeLauncher.isBackgroundStartModeAllowed(android.app.AppOpsManager.MODE_IGNORED))
        assertNull(
            "Unknown op on non-MIUI must not prompt",
            CarLifeLauncher.isBackgroundStartModeAllowed(android.app.AppOpsManager.MODE_ERRORED),
        )
        assertNull(CarLifeLauncher.isBackgroundStartModeAllowed(android.app.AppOpsManager.MODE_DEFAULT))
    }

    @Test
    fun compatibleStrategyUsesRootLegacyServiceWhenCarWithEntryIsMissing() {
        // CarWith 3.1.2 之前没有 CarlifeAdbActivity；有 uid 0 时直接启动原厂内部服务。
        val plan =
            CarLifeSession.planCompatibleEntry(
                carWithEntry = CarLifeLauncher.EntryLaunchResult.MISSING,
                legacyEntry = CarLifeLauncher.EntryLaunchResult.REQUESTED,
                settingsEntry = CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED,
            )
        assertEquals(CarLifeLauncher.EntryLaunchResult.REQUESTED, plan.result)
        assertEquals(CarLifeSession.EntryRoute.LEGACY_ROOT_SERVICE, plan.route)
    }

    @Test
    fun compatibleStrategyKeepsCarWithEntryWhenItWorks() {
        val plan =
            CarLifeSession.planCompatibleEntry(
                carWithEntry = CarLifeLauncher.EntryLaunchResult.REQUESTED,
                legacyEntry = CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED,
                settingsEntry = CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED,
            )
        assertEquals(CarLifeLauncher.EntryLaunchResult.REQUESTED, plan.result)
        assertEquals(CarLifeSession.EntryRoute.CARWITH_ENTRY, plan.route)
    }

    @Test
    fun compatibleStrategyOpensCarWithSettingsWhenPrivilegedLaunchFails() {
        val plan =
            CarLifeSession.planCompatibleEntry(
                carWithEntry = CarLifeLauncher.EntryLaunchResult.MISSING,
                legacyEntry = CarLifeLauncher.EntryLaunchResult.PERMISSION_DENIED,
                settingsEntry = CarLifeLauncher.EntryLaunchResult.REQUESTED,
            )
        assertEquals(CarLifeLauncher.EntryLaunchResult.REQUESTED, plan.result)
        assertEquals(CarLifeSession.EntryRoute.CARWITH_SETTINGS, plan.route)
    }

    @Test
    fun compatibleStrategyReportsLastFailureWhenEveryRouteFails() {
        val plan =
            CarLifeSession.planCompatibleEntry(
                carWithEntry = CarLifeLauncher.EntryLaunchResult.MISSING,
                legacyEntry = CarLifeLauncher.EntryLaunchResult.PERMISSION_DENIED,
                settingsEntry = CarLifeLauncher.EntryLaunchResult.FAILED,
            )
        assertEquals(CarLifeLauncher.EntryLaunchResult.FAILED, plan.result)
        assertEquals(CarLifeSession.EntryRoute.NONE, plan.route)
    }

    @Test
    fun legacyLaunchCommandMatchesCarWithNormalWirelessServicePath() {
        assertEquals(
            "am start-foreground-service -n com.miui.carlink/com.miui.carlink.castfwk.CarlinkService " +
                "--ei startType 4 --es carlife_wireless_type Baidu_ap " +
                "--es carlife_wireless_type_name mcarplay",
            CarLifeLauncher.legacyCarWithServiceCommand(),
        )
    }

    @Test
    fun audioFramesDroppedBeforeInitAreLoggedInsteadOfSilentlyIgnored() {
        val lines = mutableListOf<String>()
        val events = mutableListOf<CarLifeAudioEvent>()
        val session =
            CarLifeSession(
                Application(),
                entryRetryExperiment = true,
                onAccessUnit = {},
                onEnded = {},
                onAudioEvent = { _, event -> events += event },
                log = { lines += it },
            )
        val pcm = ByteArray(8) { 1 }
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_DATA, pcm))
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_DATA, pcm))
        assertTrue(events.isEmpty())
        assertEquals(1, lines.count { "MEDIA 首次收到 kind=0x30006" in it })
        assertEquals(1, lines.count { "MEDIA 音频帧未解析 kind=0x30006" in it && "累计 1" in it })

        // rate=44100, channels=2, format=16（未握手时无 AES，按明文解析）
        val init = byteArrayOf(0x08, 0xC4.toByte(), 0xD8.toByte(), 0x02, 0x10, 0x02, 0x18, 0x10)
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_INIT, init))
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_DATA, pcm))
        assertEquals(CarLifeAudioEvent.Init(44100, 2, 16), events.first())
        assertTrue(events.last() is CarLifeAudioEvent.Pcm)
    }

    @Test
    fun malformedAudioInitLogsDecodedFields() {
        val lines = mutableListOf<String>()
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = { lines += it }, entryRetryExperiment = true)
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_INIT, byteArrayOf(0x08, 0x05)))
        assertTrue(lines.any { "INIT 字段 rate=5 channels=null format=null" in it })
    }

    private fun mediaFrame(
        kind: Int,
        payload: ByteArray,
    ): CarLifeFrame =
        CarLifeFrame(
            channel = CarLifeProtocol.PORT_MEDIA,
            kind = kind,
            timestamp = 1,
            reserved = 0,
            payload = payload,
        )

    private fun hudSession(cues: MutableList<CarLifeHudCue?> = mutableListOf()): CarLifeSession =
        CarLifeSession(
            Application(),
            entryRetryExperiment = true,
            onAccessUnit = {},
            onEnded = {},
            log = {},
            enableCarLifeHud = true,
            onHudGuidance = { cues += it },
        )

    private fun attachHudConnector(
        session: CarLifeSession,
        sent: ByteArrayOutputStream,
    ) {
        val command =
            object : Socket() {
                override fun getOutputStream(): OutputStream = sent
            }
        val connector =
            CarLifeChannelConnector(
                connect = { port -> if (port == CarLifeChannel.COMMAND.port) command else Socket() },
            )
        connector.connectAll(timeoutMs = 1_000)
        field("connector").set(session, connector)
        (field("running").get(session) as AtomicBoolean).set(true)
    }

    private fun setVideoRunning(
        session: CarLifeSession,
        cipher: CarLifePayloadCipher,
    ) {
        val state = field("stateMachine").get(session) as CarLifeStateMachine
        state.javaClass
            .getDeclaredField("state")
            .apply { isAccessible = true }
            .set(state, CarLifeStateMachine.State.VIDEO_RUNNING)
        state.javaClass
            .getDeclaredField("payloadCipher")
            .apply { isAccessible = true }
            .set(state, cipher)
    }

    private fun hudFrame(
        channel: CarLifeChannel,
        kind: Int,
        payload: ByteArray,
    ): CarLifeFrame =
        CarLifeFrame(
            channel = channel.port,
            kind = kind,
            timestamp = 1,
            reserved = 0,
            payload = payload,
        )

    private fun capability() = byteArrayOf(8, 1, 18, 4, 8, 0, 16, 1)

    private fun turn() =
        CarLifeProtocol.pbInt(1, 2) + CarLifeProtocol.pbInt(2, 7) +
            CarLifeProtocol.pbInt(4, 300) + CarLifeProtocol.pbInt(5, 35)

    private fun field(name: String) = CarLifeSession::class.java.getDeclaredField(name).apply { isAccessible = true }
}
