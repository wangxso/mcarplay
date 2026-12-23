package com.mcarplay.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class WifiSuggestionRequestOrderTest {
    @Test
    fun localOnlyRegistersUntrustedRequestBeforeAddNetworkSuggestions() {
        val events = mutableListOf<String>()
        val slot = AtomicReference<String?>(null)

        val ok =
            WifiCarPlayConnector.submitSuggestionWithRequest(
                localOnly = true,
                createCallback = { "req-1" },
                slot = slot,
                releaseExisting = { events += "releaseExisting" },
                registerRequest = { cb -> events += "register:$cb" },
                unregisterRequest = { cb -> events += "unregister:$cb" },
                addSuggestion = {
                    events += "addSuggestion"
                    true
                },
                onRequestFailed = { events += "requestFailed" },
            )

        assertTrue(ok)
        assertEquals(listOf("releaseExisting", "register:req-1", "addSuggestion"), events)
        assertSame("req-1", slot.get())
    }

    @Test
    fun localOnlyRollsBackUntrustedRequestWhenAddNetworkSuggestionsReturnsFailure() {
        val events = mutableListOf<String>()
        val slot = AtomicReference<String?>(null)

        val ok =
            WifiCarPlayConnector.submitSuggestionWithRequest(
                localOnly = true,
                createCallback = { "req-1" },
                slot = slot,
                releaseExisting = { events += "releaseExisting" },
                registerRequest = { cb -> events += "register:$cb" },
                unregisterRequest = { cb -> events += "unregister:$cb" },
                addSuggestion = {
                    events += "addSuggestion"
                    false
                },
                onRequestFailed = { events += "requestFailed" },
            )

        assertFalse(ok)
        assertEquals(listOf("releaseExisting", "register:req-1", "addSuggestion", "unregister:req-1"), events)
        assertNull(slot.get())
    }

    @Test
    fun localOnlyRollsBackUntrustedRequestWhenAddNetworkSuggestionsThrows() {
        val events = mutableListOf<String>()
        val slot = AtomicReference<String?>(null)

        val ok =
            WifiCarPlayConnector.submitSuggestionWithRequest(
                localOnly = true,
                createCallback = { "req-1" },
                slot = slot,
                releaseExisting = { events += "releaseExisting" },
                registerRequest = { cb -> events += "register:$cb" },
                unregisterRequest = { cb -> events += "unregister:$cb" },
                addSuggestion = {
                    events += "addSuggestion"
                    throw SecurityException("denied")
                },
                onRequestFailed = { events += "requestFailed" },
            )

        assertFalse(ok)
        assertEquals(listOf("releaseExisting", "register:req-1", "addSuggestion", "unregister:req-1"), events)
        assertNull(slot.get())
    }

    @Test
    fun nonLocalOnlySkipsUntrustedRequestAndAddsSuggestionDirectly() {
        val events = mutableListOf<String>()
        val slot = AtomicReference<String?>(null)

        val ok =
            WifiCarPlayConnector.submitSuggestionWithRequest(
                localOnly = false,
                createCallback = { "req-1" },
                slot = slot,
                releaseExisting = { events += "releaseExisting" },
                registerRequest = { cb -> events += "register:$cb" },
                unregisterRequest = { cb -> events += "unregister:$cb" },
                addSuggestion = {
                    events += "addSuggestion"
                    true
                },
                onRequestFailed = { events += "requestFailed" },
            )

        assertTrue(ok)
        assertEquals(listOf("releaseExisting", "addSuggestion"), events)
        assertNull(slot.get())
    }

    @Test
    fun registerRequestFailureAbortsBeforeAddSuggestionAndClearsSlot() {
        val events = mutableListOf<String>()
        val slot = AtomicReference<String?>(null)

        val ok =
            WifiCarPlayConnector.submitSuggestionWithRequest(
                localOnly = true,
                createCallback = { "req-1" },
                slot = slot,
                releaseExisting = { events += "releaseExisting" },
                registerRequest = { cb ->
                    events += "register:$cb"
                    throw IllegalStateException("limit exceeded")
                },
                unregisterRequest = { cb -> events += "unregister:$cb" },
                addSuggestion = {
                    events += "addSuggestion"
                    true
                },
                onRequestFailed = { e -> events += "requestFailed:${e.message}" },
            )

        assertFalse(ok)
        assertEquals(
            listOf("releaseExisting", "register:req-1", "unregister:req-1", "requestFailed:limit exceeded"),
            events,
        )
        assertNull(slot.get())
    }

    @Test
    fun identicalExistingSuggestionAndActiveRequestForSameSsidAreReusedWithoutTeardown() {
        val events = mutableListOf<String>()
        val activeRequest = "req:DIRECT-BMW"
        val slot = AtomicReference<String?>(activeRequest)
        val desired = FakeSuggestion(ssid = "DIRECT-BMW", passphrase = "secret", bssid = "aa:bb:cc:dd:ee:ff", untrusted = true)

        val ok =
            WifiCarPlayConnector.submitSuggestionWithRequest(
                localOnly = true,
                createCallback = {
                    events += "createCallback"
                    "req:DIRECT-BMW-new"
                },
                slot = slot,
                canReuseExisting = { current -> current == "req:DIRECT-BMW" },
                releaseExisting = { events += "releaseExisting" },
                registerRequest = { cb -> events += "register:$cb" },
                unregisterRequest = { cb -> events += "unregister:$cb" },
                addSuggestion = {
                    val outcome =
                        WifiCarPlayConnector.syncNetworkSuggestion(
                            desired = desired,
                            existingForSsid = { listOf(desired.copy()) },
                            removeExisting = { events += "remove:$it" },
                            addDesired = {
                                events += "add:$it"
                                true
                            },
                        )
                    events += "outcome:$outcome"
                    outcome != WifiCarPlayConnector.SuggestionSyncOutcome.FAILED
                },
                onRequestFailed = { events += "requestFailed" },
            )

        assertTrue(ok)
        assertEquals(listOf("outcome:REUSED"), events)
        assertSame(activeRequest, slot.get())
    }

    @Test
    fun changedSuggestionRemovesExistingAndReAddsWhileKeepingSameSsidRequest() {
        val events = mutableListOf<String>()
        val activeRequest = "req:DIRECT-BMW"
        val slot = AtomicReference<String?>(activeRequest)
        val existing = FakeSuggestion(ssid = "DIRECT-BMW", passphrase = "old-secret", bssid = "aa:bb:cc:dd:ee:01", untrusted = true)
        val desired = FakeSuggestion(ssid = "DIRECT-BMW", passphrase = "new-secret", bssid = "aa:bb:cc:dd:ee:02", untrusted = true)

        val ok =
            WifiCarPlayConnector.submitSuggestionWithRequest(
                localOnly = true,
                createCallback = { "req:DIRECT-BMW-new" },
                slot = slot,
                canReuseExisting = { current -> current == "req:DIRECT-BMW" },
                releaseExisting = { events += "releaseExisting" },
                registerRequest = { cb -> events += "register:$cb" },
                unregisterRequest = { cb -> events += "unregister:$cb" },
                addSuggestion = {
                    val outcome =
                        WifiCarPlayConnector.syncNetworkSuggestion(
                            desired = desired,
                            existingForSsid = { listOf(existing) },
                            removeExisting = { removed -> events += "remove:${removed.size}" },
                            addDesired = {
                                events += "add"
                                true
                            },
                        )
                    events += "outcome:$outcome"
                    outcome != WifiCarPlayConnector.SuggestionSyncOutcome.FAILED
                },
                onRequestFailed = { events += "requestFailed" },
            )

        assertTrue(ok)
        assertEquals(listOf("remove:1", "add", "outcome:ADDED"), events)
        assertSame(activeRequest, slot.get())
    }

    @Test
    fun sameSsidAndBssidSuggestionIsReplacedWhenInternetPreferenceChangesTrustMode() {
        val events = mutableListOf<String>()
        val existing = FakeSuggestion("DIRECT-BMW", "secret", "aa:bb:cc:dd:ee:ff", untrusted = true)
        val desired = existing.copy(untrusted = false)
        val existingLocalOnly = true
        val desiredLocalOnly = false

        val outcome =
            WifiCarPlayConnector.syncNetworkSuggestion(
                desired = desired,
                existingForSsid = { listOf(existing) },
                removeExisting = { events += "remove:${it.size}" },
                addDesired = {
                    events += "add:${it.ssid}:${it.bssid}:${it.untrusted}"
                    true
                },
                matchesDesired = { current, target ->
                    // Android's equals ignores setUntrusted; the connector's remembered mode is also required.
                    current.ssid == target.ssid &&
                        current.passphrase == target.passphrase &&
                        current.bssid == target.bssid &&
                        existingLocalOnly == desiredLocalOnly
                },
            )

        assertEquals(WifiCarPlayConnector.SuggestionSyncOutcome.ADDED, outcome)
        assertEquals(listOf("remove:1", "add:DIRECT-BMW:aa:bb:cc:dd:ee:ff:false"), events)
    }

    @Test
    fun differentSsidRequestIsReleasedAndReplaced() {
        val events = mutableListOf<String>()
        val slot = AtomicReference<String?>("req:OTHER-CAR")

        val ok =
            WifiCarPlayConnector.submitSuggestionWithRequest(
                localOnly = true,
                createCallback = { "req:DIRECT-BMW" },
                slot = slot,
                canReuseExisting = { current -> current == "req:DIRECT-BMW" },
                releaseExisting = {
                    events += "releaseExisting:${slot.getAndSet(null)}"
                },
                registerRequest = { cb -> events += "register:$cb" },
                unregisterRequest = { cb -> events += "unregister:$cb" },
                addSuggestion = {
                    events += "addSuggestion"
                    true
                },
                onRequestFailed = { events += "requestFailed" },
            )

        assertTrue(ok)
        assertEquals(
            listOf("releaseExisting:req:OTHER-CAR", "register:req:DIRECT-BMW", "addSuggestion"),
            events,
        )
        assertEquals("req:DIRECT-BMW", slot.get())
    }

    private data class FakeSuggestion(
        val ssid: String,
        val passphrase: String,
        val bssid: String,
        val untrusted: Boolean,
    )
}
