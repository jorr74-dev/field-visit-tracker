package com.ec.visits.app.core

import com.ec.visits.engine.Json
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Drives the extracted sync decision logic with a fake outbox and fake HTTP replies. */
class SyncRunnerTest {

    private class FakeOutbox : OutboxPort {
        class R(val id: String, val type: String, var heldUntil: Long = 0L, var holdCount: Int = 0, val kind: String? = null)

        val rows = ArrayList<R>()
        val rejections = ArrayList<RejectionRecord>()

        /** [kind]: the HEALTH payload kind, when the row is a HEALTH event. */
        fun add(id: String, type: String, kind: String? = null) {
            rows.add(R(id, type, kind = kind))
        }

        fun ids(): List<String> = rows.map { it.id }
        fun row(id: String): R = rows.first { it.id == id }

        private fun toRow(r: R): OutboxPolicy.Row {
            val json = if (r.kind != null) {
                """{"event_id":"${r.id}","type":"${r.type}","payload":{"kind":"${r.kind}","detail":null}}"""
            } else {
                """{"event_id":"${r.id}"}"""
            }
            return OutboxPolicy.Row(r.id, json, r.type, r.holdCount)
        }

        override fun nextOffHold(nowMs: Long): OutboxPolicy.Row? =
            rows.firstOrNull { it.holdCount > 0 && it.heldUntil <= nowMs }?.let { toRow(it) }

        override fun oldestReady(limit: Int, nowMs: Long): List<OutboxPolicy.Row> =
            rows.filter { it.holdCount == 0 && it.heldUntil <= nowMs }.take(limit).map { toRow(it) }

        override fun markAttempt(ids: List<String>) = Unit

        override fun delete(ids: List<String>) {
            rows.removeAll { ids.contains(it.id) }
        }

        override fun hold(id: String, untilMs: Long) {
            val r = row(id)
            r.heldUntil = untilMs
            r.holdCount++
        }

        override fun recordRejections(list: List<RejectionRecord>) {
            rejections.addAll(list)
        }
    }

    private var now = 1_000_000_000L
    private val outbox = FakeOutbox()
    private val runner = SyncRunner(outbox, { now }, { "batch" })
    private val sent = ArrayList<List<String>>()

    private fun idsIn(body: String): List<String> {
        val m = Json.parse(body) as Map<*, *>
        return (m["events"] as List<*>).map { (it as Map<*, *>)["event_id"] as String }
    }

    private fun ok(n: Int) = HttpReply(200, """{"accepted": $n, "duplicates": 0, "rejected": []}""")

    /** Server that answers [failure] whenever the batch contains [bad], else accepts everything. */
    private fun serverFailingOn(bad: String, failure: HttpReply): (String) -> HttpReply = { body ->
        val ids = idsIn(body)
        sent.add(ids)
        if (ids.contains(bad)) failure else ok(ids.size)
    }

    private fun recordingServer(reply: (List<String>) -> HttpReply): (String) -> HttpReply = { body ->
        val ids = idsIn(body)
        sent.add(ids)
        reply(ids)
    }

    private val serverJson422 = HttpReply(422, """{"detail": [{"msg": "bad event"}]}""")

    @Test
    fun acceptedDeletesTheBatchAndRecordsRejections() {
        for (i in 1..3) outbox.add("e$i", if (i == 2) "TRANSITION" else "TRACK_SAMPLE")
        val result = runner.run(
            recordingServer {
                HttpReply(200, """{"accepted": 2, "duplicates": 0, "rejected": [{"event_id": "e2", "reason": "t_ms outside"}]}""")
            },
        )
        assertIs<SyncRunner.Result.Drained>(result)
        assertEquals(emptyList<String>(), outbox.ids())
        assertEquals(listOf(RejectionRecord("TRANSITION", "t_ms outside", now)), outbox.rejections)
        assertEquals(1L, runner.takeRejectedCount())
        assertEquals(0L, runner.takeRejectedCount())
        assertEquals(null, runner.lastError)
        assertEquals(now, runner.lastSuccessMs)
    }

    @Test
    fun replyThatDoesNotAccountForEveryEventDeletesNothing() {
        for (i in 1..3) outbox.add("e$i", "VISIT_CLOSED")
        val result = runner.run(recordingServer { HttpReply(200, """{"accepted": 0, "duplicates": 0, "rejected": []}""") })
        assertIs<SyncRunner.Result.Backoff>(result)
        assertEquals(listOf("e1", "e2", "e3"), outbox.ids())
        assertEquals(0L, runner.takeRejectedCount())
    }

    @Test
    fun captivePortalKeepsRowsAndBacksOffExponentially() {
        outbox.add("e1", "TRANSITION")
        val portal = recordingServer { HttpReply(302, "<html>sign in</html>") }
        val first = assertIs<SyncRunner.Result.Backoff>(runner.run(portal))
        assertEquals(30_000L, first.delayMs)
        assertEquals("Wi-Fi sign-in page or proxy in the way (HTTP 302)", first.reason)
        assertEquals(now + 30_000L, runner.nextAllowedMs)
        val second = assertIs<SyncRunner.Result.Backoff>(runner.run(portal))
        assertEquals(60_000L, second.delayMs)
        assertEquals(listOf("e1"), outbox.ids())
        runner.resetBackoff()
        assertEquals(0, runner.failures)
    }

    @Test
    fun proxy401IsRetriedButServer401Reenrols() {
        outbox.add("e1", "TRANSITION")
        assertIs<SyncRunner.Result.Backoff>(runner.run(recordingServer { HttpReply(401, "<html>proxy login</html>") }))
        assertEquals(listOf("e1"), outbox.ids())
        assertIs<SyncRunner.Result.Reenrol>(runner.run(recordingServer { HttpReply(401, """{"detail": "invalid token"}""") }))
        assertEquals(listOf("e1"), outbox.ids())
    }

    @Test
    fun serverRefusedLowPriorityEventIsIsolatedAndDropped() {
        for (i in 1..9) outbox.add("e$i", "TRACK_SAMPLE")
        outbox.add("bad", "TRACK_SAMPLE")
        for (i in 10..20) outbox.add("e$i", "TRANSITION")
        val result = runner.run(serverFailingOn("bad", serverJson422))
        assertIs<SyncRunner.Result.Drained>(result)
        assertEquals(emptyList<String>(), outbox.ids())
        assertEquals(1, outbox.rejections.size)
        assertEquals("TRACK_SAMPLE", outbox.rejections[0].eventType)
        assertEquals(1L, runner.takeRejectedCount())
    }

    @Test
    fun serverRefusedProtectedEventIsHeldNeverDropped_thenSentAloneWithGrowingHold() {
        outbox.add("e1", "TRACK_SAMPLE")
        outbox.add("bad", "VISIT_CLOSED")
        for (i in 2..6) outbox.add("e$i", "TRANSITION")
        runner.run(serverFailingOn("bad", serverJson422))
        assertEquals(listOf("bad"), outbox.ids(), "everything else delivered, the protected event kept")
        assertEquals(0, outbox.rejections.size)
        assertEquals(1, outbox.row("bad").holdCount)
        assertEquals(now + 30L * 60_000L, outbox.row("bad").heldUntil)

        // New events arrive; while held, the bad row is not sent.
        outbox.add("n1", "TRANSITION")
        sent.clear()
        runner.run(serverFailingOn("bad", serverJson422))
        assertEquals(listOf(listOf("n1")), sent)

        // Hold expires: the row is sent alone even though other rows are ready, and re-held for twice as long.
        now += 31L * 60_000L
        outbox.add("n2", "TRANSITION")
        outbox.add("n3", "TRANSITION")
        sent.clear()
        runner.run(serverFailingOn("bad", serverJson422))
        assertEquals(listOf("bad"), sent[0])
        assertEquals(listOf(listOf("bad"), listOf("n2", "n3")), sent)
        assertEquals(2, outbox.row("bad").holdCount)
        assertEquals(now + 60L * 60_000L, outbox.row("bad").heldUntil)
        assertEquals(listOf("bad"), outbox.ids())
    }

    @Test
    fun repeated5xxOnTheSameFirstEventStartsTheLadderAfterFiveReplies() {
        outbox.add("bad", "VISIT_CLOSED")
        for (i in 1..9) outbox.add("e$i", "TRANSITION")
        val server = serverFailingOn("bad", HttpReply(500, "Internal Server Error"))
        for (attempt in 1..4) {
            assertIs<SyncRunner.Result.Backoff>(runner.run(server), "attempt $attempt")
            assertEquals(10, outbox.rows.size, "nothing deleted or held before the threshold")
        }
        assertEquals(4, runner.failures)
        val fifth = runner.run(server)
        assertIs<SyncRunner.Result.Drained>(fifth)
        assertEquals(listOf("bad"), outbox.ids(), "protected poison event held, the rest delivered")
        assertEquals(1, outbox.row("bad").holdCount)
        assertEquals(0, outbox.rejections.size)
        assertEquals(0, runner.failures)
    }

    @Test
    fun repeated400OnALowPriorityFirstEventDropsOnlyThatEvent() {
        outbox.add("bad", "HEARTBEAT")
        outbox.add("e1", "TRANSITION")
        val server = serverFailingOn("bad", HttpReply(400, "Bad Request"))
        repeat(4) { runner.run(server) }
        assertEquals(listOf("bad", "e1"), outbox.ids())
        runner.run(server)
        assertEquals(emptyList<String>(), outbox.ids())
        assertEquals(listOf("HEARTBEAT"), outbox.rejections.map { it.eventType })
    }

    // ---- F6 item 7 (N8): a 500 streak never drops KEY_LOST / START_REFUSED or WIFI_PROPOSAL

    private fun fiveFailuresThenRest(bad: String) {
        val server = serverFailingOn(bad, HttpReply(500, "Internal Server Error"))
        repeat(4) { assertIs<SyncRunner.Result.Backoff>(runner.run(server)) }
        runner.run(server)
    }

    @Test
    fun keyLostHealthIsHeldNotDroppedDuringA500Streak() {
        outbox.add("bad", "HEALTH", kind = "KEY_LOST")
        outbox.add("e1", "TRANSITION")
        fiveFailuresThenRest("bad")
        assertEquals(listOf("bad"), outbox.ids())
        assertEquals(1, outbox.row("bad").holdCount)
        assertTrue(outbox.rejections.isEmpty())
    }

    @Test
    fun startRefusedHealthIsHeldNotDroppedDuringA500Streak() {
        outbox.add("bad", "HEALTH", kind = "START_REFUSED")
        fiveFailuresThenRest("bad")
        assertEquals(listOf("bad"), outbox.ids())
        assertEquals(1, outbox.row("bad").holdCount)
    }

    @Test
    fun wifiProposalIsHeldNotDroppedDuringA500Streak() {
        outbox.add("bad", "WIFI_PROPOSAL")
        outbox.add("e1", "TRACK_SAMPLE")
        fiveFailuresThenRest("bad")
        assertEquals(listOf("bad"), outbox.ids())
        assertEquals(1, outbox.row("bad").holdCount)
        assertTrue(outbox.rejections.isEmpty())
    }

    @Test
    fun ordinaryHealthIsStillDroppedDuringA500Streak() {
        outbox.add("bad", "HEALTH", kind = "LOCATION_DISABLED")
        fiveFailuresThenRest("bad")
        assertEquals(emptyList<String>(), outbox.ids())
        assertEquals(listOf("HEALTH"), outbox.rejections.map { it.eventType })
    }

    @Test
    fun poisonCountResetsWhenTheFailuresAreNotConsecutive() {
        outbox.add("bad", "TRACK_SAMPLE")
        outbox.add("e1", "TRACK_SAMPLE")
        // 500 (a counting code since F4) instead of 503, so the test still exercises the reset.
        val failing = serverFailingOn("bad", HttpReply(500, "Internal Server Error"))
        repeat(4) { runner.run(failing) }
        runner.run(recordingServer { HttpReply(302, "<html>") }) // a different reply breaks the run
        repeat(4) { runner.run(failing) }
        assertEquals(listOf("bad", "e1"), outbox.ids(), "8 failures, never 5 in a row: nothing dropped")
        assertTrue(outbox.rejections.isEmpty())
    }

    @Test
    fun gatewayOutageNeverIsolatesHoldsOrDropsAnything() {
        outbox.add("t1", "TRACK_SAMPLE")
        outbox.add("v1", "VISIT_CLOSED")
        for (code in listOf(502, 503, 504)) {
            val outage = recordingServer { HttpReply(code, "<html>Bad Gateway</html>") }
            repeat(12) { assertIs<SyncRunner.Result.Backoff>(runner.run(outage), "HTTP $code") }
        }
        assertEquals(listOf("t1", "v1"), outbox.ids())
        assertTrue(outbox.rows.all { it.holdCount == 0 })
        assertTrue(outbox.rejections.isEmpty())
        // Every request in the outage carried the whole batch: no shrinking either.
        assertTrue(sent.all { it == listOf("t1", "v1") })
    }

    @Test
    fun networkErrorsNeverIsolateOrDropAnything() {
        outbox.add("e1", "TRACK_SAMPLE")
        repeat(10) { runner.run(recordingServer { HttpReply(-1, null) }) }
        assertEquals(listOf("e1"), outbox.ids())
        assertEquals(10, runner.failures)
        assertEquals(Backoff.MAX_MS, Backoff.delayMs(runner.failures))
    }

    @Test
    fun budgetLimitsBatchesPerRun() {
        for (i in 1..450) outbox.add("e$i", "TRACK_SAMPLE")
        val result = assertIs<SyncRunner.Result.Drained>(runner.run(recordingServer { ok(it.size) }, maxBatches = 2))
        assertEquals(2, result.batches)
        assertEquals(50, outbox.rows.size)
        assertEquals(listOf(200, 200), sent.map { it.size })
    }
}
