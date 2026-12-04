package com.mcarplay.app.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteGuidancePublisherTest {
    private val supported = setOf(0x5201, 0x5202)
    private val left = RouteGuidanceCue(1, 35)

    @Test
    fun noSubscriptionWithoutCapabilityAndAnUnambiguousComponent() {
        val publisher = RouteGuidancePublisher()
        assertNull(publisher.onControl(start()))
        publisher.identify(setOf(0x5201))
        assertNull(publisher.onControl(start()))
        publisher.identify(supported)
        assertNull(publisher.onControl(Iap2Csm.Frame(0x5200, byteArrayOf())))
        assertNull(publisher.onControl(start().copy(body = start().body + Iap2Csm.u16(0, 7))))
        assertNull(publisher.onControl(start().copy(body = start().body + byteArrayOf(1))))
        assertTrue(publisher.poll(left, 100).isEmpty())
    }

    @Test
    fun sendsManeuverBeforeMatchingDistanceAndClearsOnCancel() {
        val publisher = RouteGuidancePublisher()
        publisher.identify(supported)
        assertEquals(42, publisher.onControl(start()))
        val component = Iap2Csm.u16(0, 42)
        assertEquals(
            listOf(
                Iap2Csm.Frame(0x5202, component + Iap2Csm.u16(1, 1) + Iap2Csm.u8(3, 1)),
                Iap2Csm.Frame(0x5201, component + Iap2Csm.u8(1, 1) + Iap2Csm.u32(10, 35) + Iap2Csm.u16(13, 1)),
            ),
            publisher.poll(left, 100),
        )
        assertTrue(publisher.poll(left.copy(meters = 31), 200).isEmpty())
        assertEquals(listOf(0x5201), publisher.poll(left.copy(meters = 31), 1_100).map { it.messageId })
        assertEquals(listOf(Iap2Csm.Frame(0x5201, component + Iap2Csm.u8(1, 0))), publisher.poll(null, 1_200))
        assertTrue(publisher.poll(null, 1_300).isEmpty())
    }

    @Test
    fun unchangedLiveCarWithTurnKeepsRefreshingUntilTheSourceClearsIt() {
        val publisher = RouteGuidancePublisher()
        publisher.identify(supported)
        publisher.onControl(start())
        val first = publisher.poll(left, 100)
        for (heartbeat in 1..30) {
            // Replay two minutes with no new CarWith event, including the old 15 s cutoff.
            val tick = 100 + heartbeat * 4_000L
            assertTrue(publisher.poll(left, tick - 1).isEmpty())
            assertEquals(first, publisher.poll(left, tick))
        }
        assertEquals(
            listOf(Iap2Csm.Frame(0x5201, Iap2Csm.u16(0, 42) + Iap2Csm.u8(1, 0))),
            publisher.poll(null, 120_200),
        )
        assertTrue(publisher.poll(null, 124_200).isEmpty())
    }

    @Test
    fun subscriptionFollowsComponentAndDoesNotSurviveReset() {
        val publisher = RouteGuidancePublisher()
        publisher.identify(supported)
        assertEquals(1, publisher.onControl(start(1)))
        assertEquals(42, publisher.onControl(start()))
        assertEquals(1, publisher.onControl(Iap2Csm.Frame(0x5203, Iap2Csm.u16(0, 1))))
        assertEquals(2, publisher.poll(left, 100).size)
        publisher.reset()
        assertNull(publisher.onControl(start()))
        publisher.identify(supported)
        assertTrue(publisher.poll(left, 100).isEmpty())
    }

    private fun start(component: Int = 42) = Iap2Csm.Frame(0x5200, Iap2Csm.u16(0, component) + Iap2Csm.param(2, byteArrayOf()))
}
