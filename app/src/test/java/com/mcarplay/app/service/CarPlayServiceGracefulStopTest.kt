package com.mcarplay.app.service

import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import com.mcarplay.app.SessionController
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.iap2.Iap2SenderSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CarPlayServiceGracefulStopTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun gracefulStopWhenIdleReturnsNotStickyCleanly() {
        val service = attachedService()
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(gracefulStopIntent(), 0, 1))
    }

    @Test
    fun gracefulStopDisconnectsActiveAirPlaySessionAndSendsTeardown() {
        val executor = Executors.newSingleThreadExecutor()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val received =
                executor.submit(
                    Callable {
                        readRequests(server, count = 3)
                    },
                )
            val client =
                AirPlayClient(
                    Iap2SenderSession.CarPlayEndpoint("test", "", 0, 0, server.localPort, null, null, null, listOf("127.0.0.1")),
                    log = {},
                )
            try {
                assertTrue(client.reconnect())
                assertTrue(client.record())
                SessionController.setCurrentClientForTest(client)

                val service = attachedService()
                val result = service.onStartCommand(gracefulStopIntent(), 0, 7)

                assertEquals(Service.START_NOT_STICKY, result)
                assertNull(SessionController.currentClientForTest())
                assertFalse(SessionController.isDisconnecting())
                assertEquals(listOf("RECORD", "TEARDOWN", "TEARDOWN"), received.get(5, TimeUnit.SECONDS))
            } finally {
                SessionController.setCurrentClientForTest(null)
                SessionController.setConnectCancelledForTest(false)
                client.close()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun onDestroyTearsDownActiveAirPlaySessionWhenNotAlreadyDisconnecting() {
        val executor = Executors.newSingleThreadExecutor()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val received =
                executor.submit(
                    Callable {
                        readRequests(server, count = 3)
                    },
                )
            val client =
                AirPlayClient(
                    Iap2SenderSession.CarPlayEndpoint("test", "", 0, 0, server.localPort, null, null, null, listOf("127.0.0.1")),
                    log = {},
                )
            try {
                assertTrue(client.reconnect())
                assertTrue(client.record())
                SessionController.setCurrentClientForTest(client)

                attachedService().onDestroy()

                assertFalse(client.sessionActive)
                assertEquals(listOf("RECORD", "TEARDOWN", "TEARDOWN"), received.get(5, TimeUnit.SECONDS))
            } finally {
                SessionController.setCurrentClientForTest(null)
                SessionController.setConnectCancelledForTest(false)
                client.close()
                executor.shutdownNow()
            }
        }
    }

    private fun attachedService(): CarPlayService {
        val service = CarPlayService()
        service.contextForTest = testContext(tempFolder.newFolder())
        return service
    }

    private fun testContext(filesDir: File): Context {
        val prefsByName = ConcurrentHashMap<String, SharedPreferences>()
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this

            override fun getFilesDir(): File = filesDir

            override fun stopService(service: Intent?): Boolean = true

            override fun getSharedPreferences(
                name: String?,
                mode: Int,
            ): SharedPreferences = prefsByName.computeIfAbsent(name ?: "default") { inMemoryPrefs() }
        }
    }

    private fun inMemoryPrefs(): SharedPreferences {
        val values = ConcurrentHashMap<String, Any>()
        val editorType = SharedPreferences.Editor::class.java
        val editor =
            Proxy.newProxyInstance(editorType.classLoader, arrayOf(editorType)) { proxy, method, args ->
                when (method.name) {
                    "putString", "putLong", "putInt", "putBoolean", "putFloat" -> {
                        val key = args[0] as String
                        val value = args[1]
                        if (value == null) values.remove(key) else values[key] = value
                        proxy
                    }
                    "remove" -> {
                        values.remove(args[0] as String)
                        proxy
                    }
                    "clear" -> {
                        values.clear()
                        proxy
                    }
                    "apply" -> null
                    "commit" -> true
                    else -> null
                }
            }
        val prefsType = SharedPreferences::class.java
        return Proxy.newProxyInstance(prefsType.classLoader, arrayOf(prefsType)) { _, method, args ->
            when (method.name) {
                "getString" -> values[args[0]] as? String ?: args[1]
                "getLong" -> values[args[0]] as? Long ?: args[1]
                "getInt" -> values[args[0]] as? Int ?: args[1]
                "getBoolean" -> values[args[0]] as? Boolean ?: args[1]
                "contains" -> values.containsKey(args[0])
                "edit" -> editor
                else -> null
            }
        } as SharedPreferences
    }

    private fun gracefulStopIntent(): Intent =
        object : Intent() {
            override fun getAction(): String = CarPlayService.ACTION_GRACEFUL_STOP
        }

    private fun readRequests(
        server: ServerSocket,
        count: Int,
    ): List<String> =
        server.accept().use { peer ->
            peer.soTimeout = 5_000
            val input = peer.getInputStream()
            (1..count).map {
                val header = ByteArrayOutputStream()
                var tail = ""
                while (!tail.endsWith("\r\n\r\n")) {
                    val next = input.read()
                    check(next >= 0)
                    header.write(next)
                    tail = (tail + next.toChar()).takeLast(4)
                }
                val lines = header.toString("UTF-8").split("\r\n")
                val headers =
                    lines.drop(1).filter { ':' in it }.associate { line ->
                        line.substringBefore(':').lowercase() to line.substringAfter(':').trim()
                    }
                val bodyLen = headers["content-length"]?.toIntOrNull() ?: 0
                val body = ByteArray(bodyLen)
                var offset = 0
                while (offset < body.size) {
                    val read = input.read(body, offset, body.size - offset)
                    check(read > 0)
                    offset += read
                }
                peer.getOutputStream().apply {
                    write("RTSP/1.0 200 OK\r\nCSeq: ${headers["cseq"]}\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    flush()
                }
                lines.first().substringBefore(' ')
            }
        }
}
