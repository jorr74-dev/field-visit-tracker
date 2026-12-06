package com.ec.visits.app.core

import com.ec.visits.app.core.SitesResponse.Decision
import com.ec.visits.engine.TrackerState
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MiscTest {

    @Test
    fun urlRules() {
        assertEquals(UrlRules.Result.Ok("https://visits.example.com"), UrlRules.normalize(" https://Visits.Example.com/ ", false))
        assertEquals(UrlRules.Result.Ok("https://visits.example.com"), UrlRules.normalize("visits.example.com", false))
        assertEquals(UrlRules.Result.Ok("https://h.example:8443/base"), UrlRules.normalize("https://h.example:8443/base/", false))
        assertIs<UrlRules.Result.Bad>(UrlRules.normalize("http://10.0.0.5:8000", false))
        assertEquals(UrlRules.Result.Ok("http://10.0.0.5:8000"), UrlRules.normalize("http://10.0.0.5:8000", true))
        assertIs<UrlRules.Result.Bad>(UrlRules.normalize("ftp://x.example", true))
        assertIs<UrlRules.Result.Bad>(UrlRules.normalize("https://", false))
        assertIs<UrlRules.Result.Bad>(UrlRules.normalize("https://x.example/?a=1", false))
    }

    @Test
    fun enrollResponse() {
        val p = assertNotNull(EnrollResponse.parse("""{"device_id": "d1", "token": "t", "rep_id": "jimmy", "rep_name": "Jimmy"}"""))
        assertEquals("d1", p.deviceId)
        assertEquals("t", p.token)
        assertEquals("Jimmy", p.repName)
        assertNull(EnrollResponse.parse("""{"device_id": "d1"}"""))
        assertNull(EnrollResponse.parse("""{"detail": "invalid"}"""))
    }

    @Test
    fun sitesResponse() {
        val text = """{"version": 17, "sites": [
            {"site_id": "a", "name": "A", "lat": 33.5, "lon": -111.8, "lot_radius_m": 100, "wifi": ["AA:BB:CC:DD:EE:FF"]},
            {"name": "broken"}]}"""
        val p = assertNotNull(SitesResponse.parse(text))
        assertEquals(17L, p.version)
        assertEquals(2, p.rawCount)
        assertEquals(1, p.sites.size)
        assertEquals(listOf("aa:bb:cc:dd:ee:ff"), p.sites[0].wifi)
        val same = assertNotNull(SitesResponse.parse("""{"version": 17, "sites": []}"""))
        assertTrue(SitesResponse.isUnchanged(same, 17L))
        assertTrue(!SitesResponse.isUnchanged(same, 16L))
        assertNull(SitesResponse.parse("""{"version": 3}"""))
    }

    @Test
    fun gnssTop4Mean() {
        val s = assertNotNull(
            GnssMath.summarize(
                booleanArrayOf(true, true, false, true, false, false),
                floatArrayOf(40f, 30f, 45f, 0f, 20f, 35f),
            ),
        )
        assertEquals(3, s.usedSatellites)
        assertEquals((45f + 40f + 35f + 30f) / 4f, s.avgCn0DbHzTop4)
        val few = assertNotNull(GnssMath.summarize(booleanArrayOf(false, true), floatArrayOf(30f, 20f)))
        assertEquals(25f, few.avgCn0DbHzTop4)
        assertNull(GnssMath.summarize(booleanArrayOf(true), floatArrayOf(0f)))
        assertNull(GnssMath.summarize(BooleanArray(0), FloatArray(0)))
    }

    @Test
    fun headlines() {
        assertEquals("NOT TRACKING", StatusText.headline(false, true, null, null))
        assertEquals("OUTSIDE WORK HOURS", StatusText.headline(false, false, TrackerState.INSIDE, "X"))
        assertEquals("TRACKING", StatusText.headline(true, true, TrackerState.IDLE, null))
        assertEquals("NEAR Shop", StatusText.headline(true, true, TrackerState.NEAR, "Shop"))
        assertEquals("ON LOT Shop", StatusText.headline(true, true, TrackerState.ON_LOT, "Shop"))
        assertEquals("INSIDE Shop", StatusText.headline(true, false, TrackerState.INSIDE, "Shop"))
    }

    @Test
    fun switchedOffHeadline() {
        assertEquals("TRACKING SWITCHED OFF", StatusText.headline(true, true, TrackerState.INSIDE, "Shop", trackingEnabled = false))
        assertEquals("TRACKING SWITCHED OFF", StatusText.headline(false, false, null, null, trackingEnabled = false))
        assertEquals("Tracking is switched off for this account by your manager", StatusText.SWITCHED_OFF_TEXT)
    }

    @Test
    fun shrunkSiteListReplacesTheOldOne() {
        // Territory change: a new version with fewer sites is not "unchanged" and carries only the kept sites.
        val smaller = assertNotNull(
            SitesResponse.parse("""{"version": 18, "sites": [{"site_id": "b", "name": "B", "lat": 33.5, "lon": -111.8}]}"""),
        )
        assertTrue(!SitesResponse.isUnchanged(smaller, 17L))
        assertEquals(listOf("b"), smaller.sites.map { it.siteId })
        // Every site removed: still a change, and the local list becomes empty.
        val none = assertNotNull(SitesResponse.parse("""{"version": 19, "sites": []}"""))
        assertTrue(!SitesResponse.isUnchanged(none, 18L))
        assertTrue(none.sites.isEmpty())
    }

    // ---- F6 item 3: enrolment 409 shows the server's own reason

    @Test
    fun enrolment409ShowsTheServersDetail() {
        val msg = EnrolMessages.forFailure(409, null, """{"detail": "rep not tracked: ask your manager"}""")
        assertTrue(msg.contains("rep not tracked: ask your manager"), msg)
        assertTrue(!msg.contains("Try again"))
        // Without a server detail (or a non-string detail) the old "try again" text stays.
        assertTrue(EnrolMessages.forFailure(409, null, null).contains("Try again"))
        assertTrue(EnrolMessages.forFailure(409, null, "<html>conflict</html>").contains("Try again"))
        assertTrue(EnrolMessages.forFailure(409, null, """{"detail": [{"msg": "x"}]}""").contains("Try again"))
        assertTrue(EnrolMessages.forFailure(409, null, """{"detail": "   "}""").contains("Try again"))
    }

    @Test
    fun reEnrolmentToANewDeviceOrRepNeedsAFullSiteFetch() {
        assertTrue(EnrolRules.needsFullSiteFetch(null, null, "d1", "jimmy"))
        assertTrue(EnrolRules.needsFullSiteFetch("d1", "jimmy", "d2", "jimmy"))
        assertTrue(EnrolRules.needsFullSiteFetch("d1", "jimmy", "d1", "craig"))
        assertTrue(!EnrolRules.needsFullSiteFetch("d1", "jimmy", "d1", "jimmy"))
    }

    // ---- F6 item 4: an empty site list never erases the stored list by accident

    private fun parsed(text: String) = SitesResponse.parse(text)

    @Test
    fun sitesDecisions() {
        val empty18 = parsed("""{"version": 18, "sites": []}""")
        val empty17 = parsed("""{"version": 17, "sites": []}""")
        val oneSite = parsed("""{"version": 18, "sites": [{"site_id": "a", "name": "A", "lat": 1.0, "lon": 2.0}]}""")
        val noVersion = parsed("""{"sites": []}""")
        // Same version, empty: unchanged.
        assertEquals(Decision.UNCHANGED, SitesResponse.decide(empty17, 17L, true, 5, wasFullFetch = false))
        // New version, empty, sites stored, via ?since: confirm with a full fetch first.
        assertEquals(Decision.CONFIRM_EMPTY, SitesResponse.decide(empty18, 17L, true, 5, wasFullFetch = false))
        // The full fetch also says empty: accepted as "no sites".
        assertEquals(Decision.REPLACE, SitesResponse.decide(empty18, 17L, true, 5, wasFullFetch = true))
        // Nothing stored yet: an empty list is simply the list.
        assertEquals(Decision.REPLACE, SitesResponse.decide(empty18, -1L, false, 0, wasFullFetch = true))
        // Stored file already empty: no confirmation needed.
        assertEquals(Decision.REPLACE, SitesResponse.decide(empty18, 17L, true, 0, wasFullFetch = false))
        // Not the server's JSON (no version, or no sites key at all): rejected.
        assertEquals(Decision.REJECT, SitesResponse.decide(noVersion, 17L, true, 5, wasFullFetch = true))
        assertEquals(Decision.REJECT, SitesResponse.decide(parsed("""{"version": 18}"""), 17L, true, 5, wasFullFetch = true))
        assertEquals(Decision.REJECT, SitesResponse.decide(parsed("<html>"), 17L, true, 5, wasFullFetch = true))
        // A non-empty list always replaces (shrinks drop removed sites).
        assertEquals(Decision.REPLACE, SitesResponse.decide(oneSite, 17L, true, 5, wasFullFetch = false))
    }

    // ---- F6 item 6 (N9): only unrecoverable key errors wipe the key

    private class MyUnrecoverable : java.security.UnrecoverableKeyException("sub")

    /** Stands in for android.security.keystore.KeyPermanentlyInvalidatedException (matched by simple name). */
    private class KeyPermanentlyInvalidatedException : java.security.InvalidKeyException("invalidated")

    private fun unrecoverableCausedBy(cause: Throwable): java.security.UnrecoverableKeyException {
        val e = java.security.UnrecoverableKeyException("wrapped")
        e.initCause(cause)
        return e
    }

    // Changed deliberately in F8 (M4): an UnrecoverableKeyException alone is no longer permanent
    // (Keystore2 may wrap transient errors in it). It is permanent only with a
    // KeyPermanentlyInvalidatedException in its cause chain, or when it repeats > 10 minutes apart.
    @Test
    fun keystoreErrorClassification() {
        assertTrue(KeyErrors.isPermanent(javax.crypto.AEADBadTagException("tag mismatch")))
        assertTrue(!KeyErrors.isPermanent(java.security.UnrecoverableKeyException("gone")))
        assertTrue(!KeyErrors.isPermanent(MyUnrecoverable()))
        assertTrue(KeyErrors.isUnrecoverable(MyUnrecoverable()))
        assertTrue(KeyErrors.isPermanent(unrecoverableCausedBy(KeyPermanentlyInvalidatedException())))
        assertTrue(KeyErrors.isPermanent(KeyErrors.KeyMissingException()))
        assertTrue(KeyErrors.isPermanent(RuntimeException("wrapped", javax.crypto.AEADBadTagException("x"))))
        // Transient: keystore busy, provider hiccup, state errors.
        assertTrue(!KeyErrors.isPermanent(java.security.KeyStoreException("keystore busy")))
        assertTrue(!KeyErrors.isPermanent(java.security.ProviderException("binder died")))
        assertTrue(!KeyErrors.isPermanent(IllegalStateException("not ready")))
        assertTrue(!KeyErrors.isPermanent(javax.crypto.BadPaddingException("generic")))
    }

    @Test
    // Same assertions as before F11, now within one process lifetime ("p1"); the F11 signature
    // carries the process id and the persisted cross-restart state.
    fun unrecoverableKeyIsWipedOnlyWhenItRepeatsMoreThanTenMinutesApart() {
        val t0 = 1_000_000_000L
        val u = java.security.UnrecoverableKeyException("keystore2 says no")
        val s0 = KeyErrors.RepeatState()
        // First occurrence: transient, remembered.
        val d1 = KeyErrors.decide(u, t0, "p1", null, s0)
        assertTrue(!d1.wipe)
        assertEquals(t0, d1.firstInProcessMs)
        // Again 5 minutes later: still transient, first time kept.
        val d2 = KeyErrors.decide(u, t0 + 5 * 60_000L, "p1", d1.firstInProcessMs, d1.state)
        assertTrue(!d2.wipe)
        assertEquals(t0, d2.firstInProcessMs)
        // Exactly 10 minutes: not yet.
        assertTrue(!KeyErrors.decide(u, t0 + 10 * 60_000L, "p1", t0, d2.state).wipe)
        // More than 10 minutes after the first: permanent.
        val d3 = KeyErrors.decide(u, t0 + 10 * 60_000L + 1, "p1", t0, d2.state)
        assertTrue(d3.wipe)
        // A different transient error does not reset or advance the first time.
        val d4 = KeyErrors.decide(java.security.KeyStoreException("busy"), t0 + 60_000L, "p1", t0, d2.state)
        assertTrue(!d4.wipe)
        assertEquals(t0, d4.firstInProcessMs)
        assertEquals(d2.state, d4.state)
        // KeyPermanentlyInvalidated in the chain: wiped at once.
        assertTrue(KeyErrors.decide(unrecoverableCausedBy(KeyPermanentlyInvalidatedException()), t0, "p1", null, s0).wipe)
        assertTrue(KeyErrors.decide(javax.crypto.AEADBadTagException("x"), t0, "p1", null, s0).wipe)
    }

    @Test
    fun twoBootRacesDoNotWipeButThreeRestartsDo() {
        val u = java.security.UnrecoverableKeyException("boot race")
        val t0 = 1_000_000_000L
        val hour = 3_600_000L
        // Process 1 fails once; process 2 (after a restart, an hour later) fails once: no wipe.
        val a = KeyErrors.decide(u, t0, "p1", null, KeyErrors.RepeatState())
        assertTrue(!a.wipe)
        assertEquals(KeyErrors.RepeatState(1, "p1"), a.state)
        val b = KeyErrors.decide(u, t0 + hour, "p2", null, a.state) // memory reset by the restart
        assertTrue(!b.wipe, "two failures more than 10 minutes apart, but in different processes")
        assertEquals(KeyErrors.RepeatState(2, "p2"), b.state)
        // More failures in the same process 2 within 10 minutes do not count as another restart.
        val b2 = KeyErrors.decide(u, t0 + hour + 60_000L, "p2", b.firstInProcessMs, b.state)
        assertTrue(!b2.wipe)
        assertEquals(2, b2.state.processFailures)
        // A third process lifetime with the failure: wipe.
        assertTrue(KeyErrors.decide(u, t0 + 2 * hour, "p3", null, b2.state).wipe)
    }

    @Test
    fun successClearsTheRepeatState() {
        val s = KeyErrors.afterSuccess()
        assertTrue(!s.wipe)
        assertNull(s.firstInProcessMs)
        assertEquals(KeyErrors.RepeatState(), s.state)
        // After a success, two more restarts with failures are needed again before a wipe.
        val u = java.security.UnrecoverableKeyException("x")
        val a = KeyErrors.decide(u, 1L, "p4", s.firstInProcessMs, s.state)
        val b = KeyErrors.decide(u, 2L, "p5", null, a.state)
        assertTrue(!a.wipe && !b.wipe)
    }

    @Test
    fun getKeyReturningNullIsTransientUnlessItRepeats() {
        val n = KeyErrors.KeyNullException()
        assertTrue(!KeyErrors.isPermanent(n))
        assertTrue(KeyErrors.isRepeatClass(n))
        val t0 = 5_000_000L
        val a = KeyErrors.decide(n, t0, "p1", null, KeyErrors.RepeatState())
        assertTrue(!a.wipe)
        // Same process, more than 10 minutes later: wipe.
        assertTrue(KeyErrors.decide(n, t0 + 10 * 60_000L + 1, "p1", a.firstInProcessMs, a.state).wipe)
        // The alias itself missing stays permanent.
        assertTrue(KeyErrors.isPermanent(KeyErrors.KeyMissingException()))
    }

    @Test
    fun reEnrolmentAsADifferentRepDiscardsThePreviousData() {
        assertTrue(!EnrolRules.isDifferentRep(oldDeviceId = null, oldRepId = null, newRepId = "craig"), "first enrolment")
        assertTrue(!EnrolRules.isDifferentRep("d1", "jimmy", "jimmy"), "same rep keeps its data")
        assertTrue(EnrolRules.isDifferentRep("d1", "jimmy", "craig"))
        // Cannot prove it is the same rep: discard (never upload under another rep's token).
        assertTrue(EnrolRules.isDifferentRep("d1", null, "craig"))
        assertTrue(EnrolRules.isDifferentRep("d1", "jimmy", null))
    }

    @Test
    fun discardWarningStatesTheCount() {
        val w = EnrolRules.discardWarning(37, openVisit = true, previousRepName = "Jimmy")
        assertTrue(w.contains("37 unsent events"), w)
        assertTrue(w.contains("a visit that is still open"), w)
        assertTrue(w.contains("(Jimmy)"), w)
        assertTrue(w.contains("discarded and never sent"), w)
        assertTrue(EnrolRules.discardWarning(1, openVisit = false, previousRepName = null).contains("1 unsent event "))
    }

    @Test
    fun clockAndMinutes() {
        assertEquals("0:00", StatusText.clock(-5L))
        assertEquals("12:34", StatusText.clock(754_000L))
        assertEquals("1:02:34", StatusText.clock(3_754_000L))
        assertEquals("23 min", StatusText.minutes(1380L))
        assertEquals("1 min", StatusText.minutes(30L))
    }

    @Test
    fun visitStatusText() {
        assertEquals("Parking lot only", StatusText.visitStatus("LOT_ONLY", false, false))
        assertEquals("Needs your answer", StatusText.visitStatus("UNVERIFIED", true, false))
        assertEquals("Store chosen by you", StatusText.visitStatus("UNVERIFIED", true, true))
    }

    // ---- engine review H2: no satellites with signal deep indoors

    @Test
    fun noSatelliteSignalBecomesIndoorEvidenceOnlyWhenTrustworthy() {
        val noneUsed = booleanArrayOf(false, false)
        val noSignal = floatArrayOf(0f, 0f)
        assertEquals(
            GnssMath.Summary(0, 0f),
            GnssMath.snapshotFor(noneUsed, noSignal, registeredForMs = 30_000L, nearOrInside = true, locationEnabled = true),
        )
        // No satellites listed at all counts the same.
        assertEquals(
            GnssMath.Summary(0, 0f),
            GnssMath.snapshotFor(BooleanArray(0), FloatArray(0), 45_000L, nearOrInside = true, locationEnabled = true),
        )
        assertNull(GnssMath.snapshotFor(noneUsed, noSignal, 29_999L, nearOrInside = true, locationEnabled = true), "registered < 30 s")
        assertNull(GnssMath.snapshotFor(noneUsed, noSignal, 60_000L, nearOrInside = false, locationEnabled = true), "FAR mode")
        assertNull(GnssMath.snapshotFor(noneUsed, noSignal, 60_000L, nearOrInside = true, locationEnabled = false), "location off")
        // With signal present, the normal top-4 summary is used regardless of timing.
        assertEquals(
            GnssMath.Summary(1, 30f),
            GnssMath.snapshotFor(booleanArrayOf(true), floatArrayOf(30f), 0L, nearOrInside = true, locationEnabled = true),
        )
    }

    // ---- L4 enrolment messages

    @Test
    fun enrolmentFailuresPointAtTheRightProblem() {
        assertTrue(EnrolMessages.forFailure(404, null).startsWith("The server address looks wrong"))
        assertTrue(EnrolMessages.forFailure(405, null).startsWith("The server address looks wrong"))
        assertTrue(EnrolMessages.forFailure(400, null).contains("did not accept this code"))
        assertTrue(EnrolMessages.forFailure(409, null).contains("Try again"))
        assertTrue(EnrolMessages.forFailure(302, null).contains("sign-in page"))
        assertTrue(EnrolMessages.forFailure(-1, null).startsWith("Could not reach the server"))
        assertEquals("only https", EnrolMessages.forFailure(-2, "only https"))
        assertTrue(EnrolMessages.forFailure(500, null).contains("problem"))
    }

    // ---- M7 permission walk-through

    @Test
    fun deniedWithoutRationaleSendsTheRepToSettings() {
        assertTrue(PermissionFlow.isBlocked(granted = false, rationaleAvailable = false))
        assertTrue(!PermissionFlow.isBlocked(granted = false, rationaleAvailable = true))
        assertTrue(!PermissionFlow.isBlocked(granted = true, rationaleAvailable = false))
        assertEquals("android.permission.ACCESS_BACKGROUND_LOCATION", PermissionFlow.permissionFor("background"))
        assertEquals("android.permission.ACCESS_FINE_LOCATION", PermissionFlow.permissionFor("fine"))
        assertNull(PermissionFlow.permissionFor("battery"))
        val path = PermissionFlow.settingsPath("background")
        assertTrue(path.contains("Permissions > Location > Allow all the time"))
        assertTrue(path.contains("Use precise location"))
    }
}
