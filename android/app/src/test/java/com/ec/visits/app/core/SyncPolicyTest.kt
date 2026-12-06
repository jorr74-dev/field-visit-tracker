package com.ec.visits.app.core

import com.ec.visits.engine.Json
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncPolicyTest {

    @Test
    fun backoffDoublesFrom30sAndCapsAt30min() {
        assertEquals(0L, Backoff.delayMs(0))
        assertEquals(30_000L, Backoff.delayMs(1))
        assertEquals(60_000L, Backoff.delayMs(2))
        assertEquals(120_000L, Backoff.delayMs(3))
        assertEquals(960_000L, Backoff.delayMs(6))
        assertEquals(1_800_000L, Backoff.delayMs(7))
        assertEquals(1_800_000L, Backoff.delayMs(500))
    }

    @Test
    fun evictionDropsTrackSamplesFirstAndNeverVisitEvents() {
        val counts = mapOf("TRACK_SAMPLE" to 10, "HEARTBEAT" to 5, "TRANSITION" to 40, "VISIT_CLOSED" to 5)
        assertEquals(listOf(Pair("TRACK_SAMPLE", 8)), OutboxPolicy.evictionPlan(counts, cap = 52))
        assertEquals(listOf(Pair("TRACK_SAMPLE", 10), Pair("HEARTBEAT", 2)), OutboxPolicy.evictionPlan(counts, cap = 48))
        val all = OutboxPolicy.evictionPlan(counts, cap = 10)
        assertTrue(all.none { it.first in OutboxPolicy.NEVER_EVICT })
        assertEquals(15, all.sumOf { it.second })
    }

    @Test
    fun noEvictionUnderCap() {
        assertEquals(emptyList<Pair<String, Int>>(), OutboxPolicy.evictionPlan(mapOf("TRACK_SAMPLE" to 3), cap = 3))
    }

    @Test
    fun batchSelectionRespectsCountAndBytes() {
        val rows = (1..300).map { OutboxPolicy.Row("e$it", "x".repeat(99)) }
        assertEquals(200, OutboxPolicy.selectBatch(rows).size)
        assertEquals(10, OutboxPolicy.selectBatch(rows, maxEvents = 200, maxBytes = 1000).size)
        assertEquals("e1", OutboxPolicy.selectBatch(rows).first().eventId)
        // A single oversized row still goes alone.
        assertEquals(1, OutboxPolicy.selectBatch(listOf(OutboxPolicy.Row("big", "y".repeat(5000))), maxBytes = 10).size)
        assertEquals(0, OutboxPolicy.selectBatch(emptyList()).size)
    }

    private val okBody = """{"accepted": 2, "duplicates": 0, "rejected": []}"""

    @Test
    fun onlyA2xxWithTheExpectedJsonIsAccepted() {
        assertIs<UploadOutcome.Accepted>(UploadPolicy.classify(200, okBody, 2))
        assertIs<UploadOutcome.Retry>(UploadPolicy.classify(200, "<html>captive portal</html>", 2))
        assertIs<UploadOutcome.Retry>(UploadPolicy.classify(200, """{"accepted": 2}""", 2))
        assertIs<UploadOutcome.Retry>(UploadPolicy.classify(200, null, 2))
    }

    @Test
    fun a2xxMustAccountForEveryEventSent() {
        // M1: accepted + duplicates + rejected must equal the batch size, else nothing is deleted.
        assertIs<UploadOutcome.Retry>(UploadPolicy.classify(200, """{"accepted": 0, "duplicates": 0, "rejected": []}""", 200))
        assertIs<UploadOutcome.Retry>(UploadPolicy.classify(200, okBody, 3))
        assertIs<UploadOutcome.Retry>(UploadPolicy.classify(200, okBody, 1))
        assertIs<UploadOutcome.Accepted>(
            UploadPolicy.classify(200, """{"accepted": 1, "duplicates": 1, "rejected": [{"event_id": "x", "reason": "r"}]}""", 3),
        )
    }

    @Test
    fun captivePortalsProxiesAndMisroutesAreRetryable() {
        for (code in listOf(-1, -2, 301, 302, 307, 400, 403, 404, 405, 408, 409, 429, 500, 502, 503)) {
            assertIs<UploadOutcome.Retry>(UploadPolicy.classify(code, """{"detail": "x"}""", 2), "HTTP $code")
        }
        assertEquals(
            UploadOutcome.Retry("Wi-Fi sign-in page or proxy in the way (HTTP 302)"),
            UploadPolicy.classify(302, "<html>", 2),
        )
        assertEquals(UploadOutcome.Retry("Server address not found (HTTP 404)"), UploadPolicy.classify(404, null, 2))
    }

    // Replaces only401Reenrols (F3 item 7 deliberately changes it): a 401 re-enrols only when the
    // body is the server's own JSON; a proxy's or portal's 401 is retried and keeps syncing alive.
    @Test
    fun only401WithServerJsonReenrols() {
        assertEquals(UploadOutcome.Reenrol, UploadPolicy.classify(401, """{"detail": "invalid device token"}""", 2))
        assertIs<UploadOutcome.Retry>(UploadPolicy.classify(401, null, 2))
        assertIs<UploadOutcome.Retry>(UploadPolicy.classify(401, "<html>Proxy authentication</html>", 2))
        assertIs<UploadOutcome.Retry>(UploadPolicy.classify(401, """{"error": "unauthorized"}""", 2))
        for (code in listOf(200, 400, 403, 404, 422, 500)) {
            assertTrue(UploadPolicy.classify(code, """{"detail": "x"}""", 2) != UploadOutcome.Reenrol, "HTTP $code")
        }
    }

    @Test
    fun clientErrorOnlyFor413OrServerJson422() {
        assertIs<UploadOutcome.ClientError>(UploadPolicy.classify(413, null, 2))
        assertIs<UploadOutcome.ClientError>(UploadPolicy.classify(422, """{"detail": [{"loc": ["body"], "msg": "bad"}]}""", 2))
        assertIs<UploadOutcome.Retry>(UploadPolicy.classify(422, "<html>blocked</html>", 2))
        assertIs<UploadOutcome.Retry>(UploadPolicy.classify(422, """{"error": "proxy"}""", 2))
    }

    @Test
    fun holdTimeGrowsAndIsCapped() {
        assertEquals(30L * 60_000L, OutboxPolicy.holdDurationMs(0))
        assertEquals(60L * 60_000L, OutboxPolicy.holdDurationMs(1))
        assertEquals(120L * 60_000L, OutboxPolicy.holdDurationMs(2))
        assertEquals(OutboxPolicy.MAX_HOLD_MS, OutboxPolicy.holdDurationMs(20))
    }

    @Test
    fun poisonCodes() {
        assertTrue(UploadPolicy.countsTowardPoison(400))
        assertTrue(UploadPolicy.countsTowardPoison(500))
        // F4 ruling 5 (deliberate change from F3, where 503 counted): gateway/outage codes never count.
        for (code in listOf(501, 502, 503, 504, 599)) assertTrue(!UploadPolicy.countsTowardPoison(code), "HTTP $code")
        assertTrue(!UploadPolicy.countsTowardPoison(-1))
        assertTrue(!UploadPolicy.countsTowardPoison(-2))
        assertTrue(!UploadPolicy.countsTowardPoison(302))
        assertTrue(!UploadPolicy.countsTowardPoison(429))
    }

    @Test
    fun clientErrorShrinksThenDropsOnlyLowPriority() {
        val rows = (1..200).map { OutboxPolicy.Row("e$it", "{}", "TRACK_SAMPLE") }
        assertEquals(OutboxPolicy.ClientErrorAction.Shrink(100), OutboxPolicy.onClientError(rows))
        assertEquals(OutboxPolicy.ClientErrorAction.Shrink(1), OutboxPolicy.onClientError(rows.take(2)))
        assertEquals(OutboxPolicy.ClientErrorAction.DropSingle, OutboxPolicy.onClientError(rows.take(1)))
        for (t in listOf("TRANSITION", "VISIT_CLOSED", "REP_CONFIRM")) {
            assertEquals(
                OutboxPolicy.ClientErrorAction.HoldSingle,
                OutboxPolicy.onClientError(listOf(OutboxPolicy.Row("p", "{}", t))),
                t,
            )
        }
        assertEquals(OutboxPolicy.ClientErrorAction.HoldSingle, OutboxPolicy.onClientError(emptyList()))
    }

    @Test
    fun protectedRowsForTheClientErrorAndPoisonPaths() {
        fun health(kind: String) = OutboxPolicy.Row("h", """{"event_id":"h","type":"HEALTH","payload":{"kind":"$kind","detail":null}}""", "HEALTH")
        for (t in listOf("TRANSITION", "VISIT_CLOSED", "REP_CONFIRM")) {
            assertTrue(OutboxPolicy.isProtected(OutboxPolicy.Row("p", "{}", t), poisonPath = false), t)
        }
        assertTrue(OutboxPolicy.isProtected(health("KEY_LOST"), poisonPath = false))
        assertTrue(OutboxPolicy.isProtected(health("START_REFUSED"), poisonPath = true))
        assertTrue(!OutboxPolicy.isProtected(health("LOCATION_DISABLED"), poisonPath = true))
        // WIFI_PROPOSAL: held during a 400/500 streak, still droppable on a 413/422 the server named.
        val wifi = OutboxPolicy.Row("w", "{}", "WIFI_PROPOSAL")
        assertTrue(OutboxPolicy.isProtected(wifi, poisonPath = true))
        assertTrue(!OutboxPolicy.isProtected(wifi, poisonPath = false))
        assertEquals(OutboxPolicy.ClientErrorAction.HoldSingle, OutboxPolicy.onClientError(listOf(health("KEY_LOST"))))
        assertEquals(OutboxPolicy.ClientErrorAction.HoldSingle, OutboxPolicy.onClientError(listOf(wifi), poisonPath = true))
        assertEquals(OutboxPolicy.ClientErrorAction.DropSingle, OutboxPolicy.onClientError(listOf(wifi), poisonPath = false))
        assertTrue(!OutboxPolicy.isProtected(OutboxPolicy.Row("t", "{}", "TRACK_SAMPLE"), poisonPath = true))
    }

    @Test
    fun strictResponseParsing() {
        assertNull(BatchCodec.parseResponse("""{"accepted": 1, "duplicates": 0}"""))
        assertNull(BatchCodec.parseResponse("""{"accepted": 1, "rejected": []}"""))
        assertNull(BatchCodec.parseResponse("""{"accepted": 1, "duplicates": 0, "rejected": ["x"]}"""))
        assertNull(BatchCodec.parseResponse("""{"accepted": -1, "duplicates": 0, "rejected": []}"""))
    }

    @Test
    fun rejectionReasonsAreSanitized() {
        assertEquals("payload.lat # out of range", DiagnosticsPolicy.sanitizeReason("payload.lat 133.58121 out of range"))
        assertEquals("t_ms outside the accepted window", DiagnosticsPolicy.sanitizeReason(" t_ms outside the accepted window "))
        assertEquals(DiagnosticsPolicy.MAX_REASON_CHARS, DiagnosticsPolicy.sanitizeReason("x".repeat(1000)).length)
    }

    @Test
    fun batchBodyIsValidJson() {
        val body = BatchCodec.body("b-1", 1795000000000L, listOf("""{"event_id":"a"}""", """{"event_id":"b"}"""))
        val m = Json.parse(body) as Map<*, *>
        assertEquals("b-1", m["batch_id"])
        assertEquals("1795000000000", m["sent_at_ms"].toString())
        assertEquals(2, (m["events"] as List<*>).size)
        val empty = Json.parse(BatchCodec.body("b", 1L, emptyList())) as Map<*, *>
        assertEquals(0, (empty["events"] as List<*>).size)
    }

    @Test
    fun parsesBatchResponse() {
        val r = assertNotNull(
            BatchCodec.parseResponse("""{"accepted": 3, "duplicates": 1, "rejected": [{"event_id": "x", "reason": "t_ms outside"}]}"""),
        )
        assertEquals(3, r.accepted)
        assertEquals(1, r.duplicates)
        assertEquals(listOf(BatchCodec.Rejected("x", "t_ms outside")), r.rejected)
        assertNull(BatchCodec.parseResponse("""{"ok": true}"""))
        assertNull(BatchCodec.parseResponse("<html>"))
    }
}
