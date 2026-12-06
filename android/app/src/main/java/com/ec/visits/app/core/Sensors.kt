package com.ec.visits.app.core

import com.ec.visits.engine.VisitEngine
import com.ec.visits.engine.WifiObservation
import java.util.Locale

/**
 * Step-detector batching (F7). Steps are collected and handed to the engine as one update at most
 * every [minIntervalNanos]. The batch is stamped from the newest sensor event time with the same
 * rule as late activity transitions ([ActivityStamping]): never older than now - 4 s, never in the
 * future. All times are boot-relative nanoseconds (SensorEvent.timestamp / elapsedRealtimeNanos).
 */
class StepBatcher(private val minIntervalNanos: Long = MIN_INTERVAL_NANOS) {

    companion object {
        const val MIN_INTERVAL_NANOS = 2_000_000_000L
    }

    data class Batch(val stampNanos: Long, val steps: Int)

    private var pendingSteps = 0
    private var newestEventNanos = 0L
    private var lastFlushNanos: Long? = null

    val pending: Int get() = pendingSteps

    fun add(eventNanos: Long, steps: Int = 1) {
        if (steps <= 0) return
        pendingSteps += steps
        if (eventNanos > newestEventNanos) newestEventNanos = eventNanos
    }

    /** Nanoseconds from [nowNanos] until a batch may be sent (0 = now), or null when nothing is pending. */
    fun delayUntilDueNanos(nowNanos: Long): Long? {
        if (pendingSteps <= 0) return null
        val last = lastFlushNanos ?: return 0L
        val due = last + minIntervalNanos
        return if (due > nowNanos) due - nowNanos else 0L
    }

    /** The batch to send now, or null when nothing is pending or the 2 s spacing is not yet over. */
    fun flushIfDue(nowNanos: Long): Batch? {
        val wait = delayUntilDueNanos(nowNanos) ?: return null
        if (wait > 0L) return null
        val b = Batch(ActivityStamping.stampNanos(newestEventNanos, nowNanos), pendingSteps)
        pendingSteps = 0
        newestEventNanos = 0L
        lastFlushNanos = nowNanos
        return b
    }

    fun reset() {
        pendingSteps = 0
        newestEventNanos = 0L
        lastFlushNanos = null
    }
}

/**
 * The rep's own hotspot / tether must never become a store's Wi-Fi fingerprint (F7). The BSSID the
 * tablet is connected to is treated as a hotspot when that network is metered or the BSSID is
 * locally administered; the last [MAX_REMEMBERED] such BSSIDs are remembered and dropped from every
 * scan, connected or not. Only BSSIDs are kept (never SSIDs), only on the tablet, never sent.
 */
object HotspotFilter {
    const val MAX_REMEMBERED = 5

    /** Android reports this placeholder when the real BSSID is withheld. */
    private const val PLACEHOLDER = "02:00:00:00:00:00"

    fun normalize(bssid: String?): String? {
        val b = bssid?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (b.isEmpty() || b == PLACEHOLDER) return null
        return b
    }

    /**
     * F8 (M2) classification of the connected Wi-Fi network.
     * - HOTSPOT: the rep's own hotspot/tether: BSSID locally administered, OR the gateway is in a
     *   phone-tether range, OR Android reports it metered and one of those two held earlier in
     *   this connection ([strongSeenThisSession]). Dropped and remembered.
     * - DROP_ONLY: merely metered (could be a customer's network): dropped while connected, never
     *   remembered, so a store's real AP is not blacklisted forever.
     * - NONE: ordinary Wi-Fi, or not connected.
     */
    enum class Kind { NONE, DROP_ONLY, HOTSPOT }

    fun classify(connectedBssid: String?, metered: Boolean, gatewayIpv4: String?, strongSeenThisSession: Boolean = false): Kind {
        val b = normalize(connectedBssid) ?: return Kind.NONE
        val strong = VisitEngine.isLocallyAdministered(b) || isTetherGateway(gatewayIpv4)
        if (strong) return Kind.HOTSPOT
        if (metered && strongSeenThisSession) return Kind.HOTSPOT
        if (metered) return Kind.DROP_ONLY
        return Kind.NONE
    }

    /** Android / iOS phone-tether gateway ranges: 192.168.43.0/24, 192.168.49.0/24, 172.20.10.0/28. */
    fun isTetherGateway(ipv4: String?): Boolean {
        val parts = ipv4?.trim()?.split(".") ?: return false
        if (parts.size != 4) return false
        val o = IntArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return false
            if (v < 0 || v > 255) return false
            o[i] = v
        }
        if (o[0] == 192 && o[1] == 168 && (o[2] == 43 || o[2] == 49)) return true
        if (o[0] == 172 && o[1] == 20 && o[2] == 10 && o[3] < 16) return true
        return false
    }

    /** F8 migration: keep only entries that are hotspots by BSSID alone (older lists may hold metered-only APs). */
    fun migrateRemembered(known: List<String>): List<String> =
        known.mapNotNull { normalize(it) }.filter { VisitEngine.isLocallyAdministered(it) }.distinct().take(MAX_REMEMBERED)

    /** Most recent first, no duplicates, at most [MAX_REMEMBERED]. */
    fun remember(known: List<String>, bssid: String): List<String> {
        val b = normalize(bssid) ?: return known.take(MAX_REMEMBERED)
        val out = ArrayList<String>()
        out.add(b)
        for (k in known) {
            val n = normalize(k) ?: continue
            if (n != b && !out.contains(n)) out.add(n)
            if (out.size >= MAX_REMEMBERED) break
        }
        return out
    }

    /**
     * Drops the current hotspot ([connectedHotspot], already judged by [classify]; null when not
     * connected or not a hotspot) and every remembered one. Nothing else is touched.
     */
    fun filter(aps: List<WifiObservation>, connectedHotspot: String?, remembered: Collection<String>): List<WifiObservation> {
        val drop = HashSet<String>()
        normalize(connectedHotspot)?.let { drop.add(it) }
        for (r in remembered) normalize(r)?.let { drop.add(it) }
        if (drop.isEmpty()) return aps
        return aps.filter { a -> normalize(a.bssid)?.let { !drop.contains(it) } ?: true }
    }
}
