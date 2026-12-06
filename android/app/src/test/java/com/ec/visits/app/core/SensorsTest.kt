package com.ec.visits.app.core

import com.ec.visits.engine.WifiObservation
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SensorsTest {

    private val s = 1_000_000_000L // one second in nanoseconds
    private val now = 10_000L * s

    // ---- StepBatcher (F7 item 1)

    @Test
    fun firstStepIsSentAtOnceStampedWithItsEventTime() {
        val b = StepBatcher()
        b.add(now - 1 * s)
        assertEquals(StepBatcher.Batch(now - 1 * s, 1), b.flushIfDue(now))
        assertEquals(0, b.pending)
    }

    @Test
    fun stepsAreBatchedAtMostEveryTwoSeconds() {
        val b = StepBatcher()
        b.add(now)
        b.flushIfDue(now)
        b.add(now + s / 2)
        b.add(now + s)
        b.add(now + 3 * s / 2)
        assertNull(b.flushIfDue(now + 3 * s / 2), "only 1.5 s since the last update")
        assertEquals(s / 2, b.delayUntilDueNanos(now + 3 * s / 2))
        assertEquals(StepBatcher.Batch(now + 3 * s / 2, 3), b.flushIfDue(now + 2 * s))
        assertNull(b.flushIfDue(now + 10 * s), "nothing pending")
        assertNull(b.delayUntilDueNanos(now + 10 * s))
    }

    @Test
    fun lateBatchedEventsAreNeverOlderThanNowMinus4sOrInTheFuture() {
        val b = StepBatcher()
        // The sensor hub delivered steps 10 s late (batching): stamped now - 4 s, inside the engine's 5 s tolerance.
        b.add(now - 12 * s)
        b.add(now - 10 * s)
        assertEquals(StepBatcher.Batch(now - 4 * s, 2), b.flushIfDue(now))
        // An event time ahead of "now" (clock domain mismatch) is clamped to now.
        b.add(now + 30 * s)
        assertEquals(now + 2 * s, b.flushIfDue(now + 2 * s)?.stampNanos)
    }

    @Test
    fun resetAndInvalidCounts() {
        val b = StepBatcher()
        b.add(now, 0)
        b.add(now, -3)
        assertNull(b.flushIfDue(now))
        b.add(now, 5)
        b.reset()
        assertNull(b.flushIfDue(now))
        // After a reset the next step goes out at once again.
        b.add(now + s)
        assertEquals(1, b.flushIfDue(now + s)?.steps)
    }

    // ---- HotspotFilter (F7 item 3)

    private val shopAp = "a4:5e:60:11:22:33"        // globally unique (bit 1 of first octet clear)
    private val phoneHotspot = "da:a1:19:44:55:66"  // locally administered (0xda has bit 1 set)
    private val meteredRouter = "8c:3b:ad:77:88:99" // globally unique, but a metered (tethered) network

    // Replaces hotspotDetection (F8 M2, deliberate change): a merely metered network is no longer a
    // remembered hotspot; it is dropped only while connected.
    @Test
    fun hotspotClassification() {
        val K = HotspotFilter.Kind.NONE
        assertEquals(K, HotspotFilter.classify(null, metered = true, gatewayIpv4 = "192.168.43.1"), "not connected")
        assertEquals(K, HotspotFilter.classify("02:00:00:00:00:00", metered = true, gatewayIpv4 = "192.168.43.1"), "withheld BSSID")
        // Locally administered BSSID: the rep's phone.
        assertEquals(HotspotFilter.Kind.HOTSPOT, HotspotFilter.classify(phoneHotspot.uppercase(), metered = false, gatewayIpv4 = null))
        // Phone-tether gateways, even with a globally unique BSSID and no metered flag.
        for (gw in listOf("192.168.43.1", "192.168.49.1", "172.20.10.1", "172.20.10.15")) {
            assertEquals(HotspotFilter.Kind.HOTSPOT, HotspotFilter.classify(meteredRouter, metered = false, gatewayIpv4 = gw), gw)
        }
        // Ordinary store Wi-Fi.
        assertEquals(K, HotspotFilter.classify(shopAp, metered = false, gatewayIpv4 = "192.168.1.1"))
    }

    @Test
    fun meteredCustomerNetworkIsDroppedWhileConnectedButNotRemembered() {
        // The tablet joins a customer's network that Android marks metered (no tether signals).
        assertEquals(
            HotspotFilter.Kind.DROP_ONLY,
            HotspotFilter.classify(shopAp, metered = true, gatewayIpv4 = "10.0.0.1"),
        )
        // Metered plus a tether signal seen earlier in the same connection: the rep's hotspot.
        assertEquals(
            HotspotFilter.Kind.HOTSPOT,
            HotspotFilter.classify(meteredRouter, metered = true, gatewayIpv4 = null, strongSeenThisSession = true),
        )
        // Dropped while connected (filter gets it as the connected one), but nothing is remembered,
        // so after disconnecting the store AP reaches the engine again.
        val scan = listOf(WifiObservation(shopAp, -50))
        assertEquals(emptyList<WifiObservation>(), HotspotFilter.filter(scan, shopAp, emptyList()))
        assertEquals(scan, HotspotFilter.filter(scan, null, emptyList()))
    }

    @Test
    fun tetherGatewayRanges() {
        assertTrue(HotspotFilter.isTetherGateway("192.168.43.254"))
        assertTrue(HotspotFilter.isTetherGateway("192.168.49.1"))
        assertTrue(HotspotFilter.isTetherGateway("172.20.10.0"))
        assertTrue(HotspotFilter.isTetherGateway("172.20.10.15"))
        assertTrue(!HotspotFilter.isTetherGateway("172.20.10.16"), "outside the /28")
        assertTrue(!HotspotFilter.isTetherGateway("192.168.44.1"))
        assertTrue(!HotspotFilter.isTetherGateway("10.0.0.1"))
        assertTrue(!HotspotFilter.isTetherGateway("192.168.43"))
        assertTrue(!HotspotFilter.isTetherGateway("192.168.43.300"))
        assertTrue(!HotspotFilter.isTetherGateway(null))
    }

    @Test
    fun migrationKeepsOnlyBssidOnlyHotspots() {
        // F7 may have remembered a metered customer AP; F8 keeps only locally administered entries.
        assertEquals(listOf(phoneHotspot), HotspotFilter.migrateRemembered(listOf(meteredRouter, phoneHotspot.uppercase(), shopAp)))
    }

    @Test
    fun rememberKeepsTheLastFiveMostRecentFirst() {
        var known = emptyList<String>()
        for (i in 1..7) known = HotspotFilter.remember(known, "da:00:00:00:00:0$i")
        assertEquals(listOf("da:00:00:00:00:07", "da:00:00:00:00:06", "da:00:00:00:00:05", "da:00:00:00:00:04", "da:00:00:00:00:03"), known)
        // Re-joining an older one moves it to the front without duplicating it.
        known = HotspotFilter.remember(known, "DA:00:00:00:00:04")
        assertEquals("da:00:00:00:00:04", known[0])
        assertEquals(5, known.size)
        assertEquals(1, known.count { it == "da:00:00:00:00:04" })
    }

    @Test
    fun filterDropsTheConnectedHotspotAndRememberedOnesOnly() {
        val scan = listOf(
            WifiObservation(shopAp, -55),
            WifiObservation(phoneHotspot, -40),
            WifiObservation(meteredRouter, -60),
            WifiObservation("00:11:22:33:44:55", -75),
        )
        // Connected to the phone's hotspot; the metered router was remembered from an earlier day.
        val out = HotspotFilter.filter(scan, phoneHotspot, listOf(meteredRouter))
        assertEquals(listOf(shopAp, "00:11:22:33:44:55"), out.map { it.bssid })
        // Not connected: the remembered hotspot is still dropped (heard but not joined), nothing else.
        assertEquals(listOf(shopAp, phoneHotspot, "00:11:22:33:44:55"), HotspotFilter.filter(scan, null, listOf(meteredRouter)).map { it.bssid })
        // Not connected and nothing remembered: the scan is untouched.
        assertEquals(scan, HotspotFilter.filter(scan, null, emptyList()))
        // Case does not matter.
        assertEquals(3, HotspotFilter.filter(scan, phoneHotspot.uppercase(), emptyList()).size)
    }
}
