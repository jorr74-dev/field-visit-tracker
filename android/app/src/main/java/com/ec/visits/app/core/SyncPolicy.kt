package com.ec.visits.app.core

import com.ec.visits.engine.Json

/** Exponential backoff for sync failures: 30 s, 60 s, 120 s ... capped at 30 min. */
object Backoff {
    const val MIN_MS = 30_000L
    const val MAX_MS = 1_800_000L

    fun delayMs(consecutiveFailures: Int): Long {
        if (consecutiveFailures <= 0) return 0L
        var d = MIN_MS
        var i = 1
        while (i < consecutiveFailures && d < MAX_MS) {
            d *= 2
            i++
        }
        return if (d > MAX_MS) MAX_MS else d
    }
}

/** Outbox size cap, eviction order, batch selection and the client-error rule. */
object OutboxPolicy {
    const val MAX_ROWS = 50_000
    const val BATCH_MAX = 200
    const val BATCH_MAX_BYTES = 900_000

    /** First hold of a protected event the server refused on its own (it is never dropped). */
    const val HOLD_MS = Backoff.MAX_MS

    /** Hold time doubles with every re-hold, capped here. */
    const val MAX_HOLD_MS = 24L * 3_600_000L

    /** Hold duration for a row that has already been held [previousHolds] times. */
    fun holdDurationMs(previousHolds: Int): Long {
        var d = HOLD_MS
        var i = 0
        while (i < previousHolds && d < MAX_HOLD_MS) {
            d *= 2
            i++
        }
        return if (d > MAX_HOLD_MS) MAX_HOLD_MS else d
    }

    /** Evicted oldest-first in this type order once the cap is exceeded. */
    val EVICTION_ORDER: List<String> = listOf("TRACK_SAMPLE", "HEARTBEAT", "HEALTH", "WIFI_PROPOSAL")

    /**
     * Never evicted and never dropped by the client: the visit record itself and the rep's own
     * answers. Only the server naming the event_id in `rejected` removes them.
     */
    val NEVER_EVICT: Set<String> = setOf("TRANSITION", "VISIT_CLOSED", "REP_CONFIRM")

    /** [holdCount] > 0: the row has been held before; once its hold expires it is sent alone. */
    data class Row(val eventId: String, val json: String, val type: String = "", val holdCount: Int = 0)

    /**
     * How many of the oldest rows of each type to delete so the total is back at [cap].
     * May leave the table above the cap if only never-evict rows remain.
     */
    fun evictionPlan(countsByType: Map<String, Int>, cap: Int = MAX_ROWS): List<Pair<String, Int>> {
        var excess = countsByType.values.sum() - cap
        if (excess <= 0) return emptyList()
        val plan = ArrayList<Pair<String, Int>>()
        for (t in EVICTION_ORDER) {
            if (excess <= 0) break
            val have = countsByType[t] ?: 0
            val n = if (have < excess) have else excess
            if (n > 0) {
                plan.add(Pair(t, n))
                excess -= n
            }
        }
        return plan
    }

    /** Takes rows in order (oldest first) up to [maxEvents] and roughly [maxBytes]; always at least one. */
    fun selectBatch(rowsOldestFirst: List<Row>, maxEvents: Int = BATCH_MAX, maxBytes: Int = BATCH_MAX_BYTES): List<Row> {
        val out = ArrayList<Row>()
        var bytes = 0
        for (r in rowsOldestFirst) {
            if (out.size >= maxEvents) break
            val size = r.json.length + 1
            if (out.isNotEmpty() && bytes + size > maxBytes) break
            out.add(r)
            bytes += size
        }
        return out
    }

    sealed class ClientErrorAction {
        /** Retry the same rows in smaller batches to isolate the bad event. */
        data class Shrink(val newLimit: Int) : ClientErrorAction()

        /** A single low-priority event the server refused: drop it (counted in diagnostics). */
        object DropSingle : ClientErrorAction()

        /** A single protected event the server refused: keep it, park it for [HOLD_MS], let others pass. */
        object HoldSingle : ClientErrorAction()
    }

    /** HEALTH kinds that report a broken tablet; never dropped by the client (N8). */
    val PROTECTED_HEALTH_KINDS: Set<String> = setOf("KEY_LOST", "START_REFUSED")

    /**
     * Never dropped by the client-error or poison path: the visit record, the rep's answers, and
     * HEALTH KEY_LOST / START_REFUSED. In the poison path (a 400/500 streak, which may be a
     * server-side bug rather than a bad event) WIFI_PROPOSAL is held too.
     */
    fun isProtected(row: Row, poisonPath: Boolean): Boolean {
        if (NEVER_EVICT.contains(row.type)) return true
        if (poisonPath && row.type == "WIFI_PROPOSAL") return true
        if (row.type == "HEALTH") {
            val payload = JsonRead.parseObject(row.json)?.let { JsonRead.obj(it, "payload") }
            val kind = payload?.let { JsonRead.string(it, "kind") }
            if (kind != null && PROTECTED_HEALTH_KINDS.contains(kind)) return true
        }
        return false
    }

    /**
     * For [UploadOutcome.ClientError] (HTTP 413, or 422 with the server's own JSON) and for the
     * poison ladder ([poisonPath]). Halve the batch until the bad event is alone; then drop it only
     * if it is not protected.
     */
    fun onClientError(batch: List<Row>, poisonPath: Boolean = false): ClientErrorAction {
        if (batch.size > 1) return ClientErrorAction.Shrink(maxOf(1, batch.size / 2))
        val only = batch.firstOrNull() ?: return ClientErrorAction.HoldSingle
        return if (isProtected(only, poisonPath)) ClientErrorAction.HoldSingle else ClientErrorAction.DropSingle
    }
}

/** What a `POST /api/v1/events/batch` reply means for the outbox. */
sealed class UploadOutcome {
    /** HTTP 2xx with the expected JSON: delete the batch, record `rejected`. */
    data class Accepted(val response: BatchCodec.Response) : UploadOutcome()

    /** HTTP 401: stop syncing, keep the outbox, ask for enrolment. */
    object Reenrol : UploadOutcome()

    /** Anything else: keep every row, back off, show [reason]. */
    data class Retry(val reason: String) : UploadOutcome()

    /** HTTP 413, or 422 with the server's JSON body: the batch content itself is refused. */
    data class ClientError(val reason: String) : UploadOutcome()
}

object UploadPolicy {

    /**
     * Replies that, repeated for the same oldest event, suggest that event breaks the server:
     * only 400 and 500. Gateway/outage codes (502/503/504), other 5xx and network errors never
     * count, so an outage can never isolate or drop anything.
     */
    fun countsTowardPoison(httpCode: Int): Boolean = httpCode == 400 || httpCode == 500

    /** Consecutive poison-class replies with the same first event_id before the shrink ladder starts. */
    const val POISON_THRESHOLD = 5

    /**
     * [sentCount] is the number of events in the batch. A 2xx deletes rows only when the reply
     * accounts for every one of them (accepted + duplicates + rejected == sentCount).
     */
    fun classify(httpCode: Int, body: String?, sentCount: Int): UploadOutcome {
        if (httpCode in 200..299) {
            val r = BatchCodec.parseResponse(body)
                ?: return UploadOutcome.Retry("Unexpected reply from the server (HTTP $httpCode); events kept and resent later")
            val total = r.accepted.toLong() + r.duplicates.toLong() + r.rejected.size.toLong()
            if (total != sentCount.toLong()) {
                return UploadOutcome.Retry(
                    "Server reply did not account for every event ($total of $sentCount); events kept and resent later",
                )
            }
            return UploadOutcome.Accepted(r)
        }
        if (httpCode == 401) {
            return if (isServerJson(body)) {
                UploadOutcome.Reenrol
            } else {
                UploadOutcome.Retry("Sign-in refused by a proxy or network, not the server (HTTP 401)")
            }
        }
        if (httpCode == 413) return UploadOutcome.ClientError("Server refused a batch as too large (HTTP 413)")
        if (httpCode == 422 && isServerJson(body)) return UploadOutcome.ClientError("Server refused an event (HTTP 422)")
        return UploadOutcome.Retry(describe(httpCode))
    }

    /** The backend answers errors as a JSON object with "detail"; proxies and portals do not. */
    fun isServerJson(body: String?): Boolean {
        val m = JsonRead.parseObject(body) ?: return false
        return m.containsKey("detail")
    }

    /** Plain-language reason for a retryable failure. [httpCode] -1 = no connection, -2 = refused locally. */
    fun describe(httpCode: Int): String = when {
        httpCode == -1 -> "No connection to the server"
        httpCode == -2 -> "Server address is not https://"
        httpCode in 300..399 -> "Wi-Fi sign-in page or proxy in the way (HTTP $httpCode)"
        httpCode == 403 -> "Blocked by a network filter or proxy (HTTP 403)"
        httpCode == 404 -> "Server address not found (HTTP 404)"
        httpCode == 405 -> "Server address points at the wrong service (HTTP 405)"
        httpCode == 408 -> "Server took too long to answer (HTTP 408)"
        httpCode == 409 -> "Server asked to send again (HTTP 409)"
        httpCode == 422 -> "Upload refused by something other than the server (HTTP 422)"
        httpCode == 429 -> "Server busy (HTTP 429)"
        httpCode in 500..599 -> "Server error (HTTP $httpCode)"
        httpCode in 400..499 -> "Server or proxy refused the upload (HTTP $httpCode)"
        else -> "Unexpected reply (HTTP $httpCode)"
    }
}

/** Batch body and response for `POST /api/v1/events/batch`. */
object BatchCodec {

    /** Events are stored as finished wire JSON objects, so the body is assembled textually. */
    fun body(batchId: String, sentAtMs: Long, eventJsons: List<String>): String {
        val sb = StringBuilder()
        sb.append("{\"batch_id\":")
        Json.writeString(sb, batchId)
        sb.append(",\"sent_at_ms\":").append(sentAtMs)
        sb.append(",\"events\":[")
        for (i in eventJsons.indices) {
            if (i > 0) sb.append(',')
            sb.append(eventJsons[i])
        }
        sb.append("]}")
        return sb.toString()
    }

    data class Rejected(val eventId: String?, val reason: String)
    data class Response(val accepted: Int, val duplicates: Int, val rejected: List<Rejected>)

    /** Strict: `accepted` and `duplicates` integers and a `rejected` list of objects, else null. */
    fun parseResponse(text: String?): Response? {
        val m = JsonRead.parseObject(text) ?: return null
        val accepted = JsonRead.int(m, "accepted") ?: return null
        val duplicates = JsonRead.int(m, "duplicates") ?: return null
        val list = JsonRead.list(m, "rejected") ?: return null
        if (accepted < 0 || duplicates < 0) return null
        val rej = ArrayList<Rejected>()
        for (x in list) {
            val r = x as? Map<*, *> ?: return null
            rej.add(Rejected(r["event_id"] as? String, r["reason"] as? String ?: ""))
        }
        return Response(accepted, duplicates, rej)
    }
}

/** Local diagnostics rules (no coordinates are ever stored). */
object DiagnosticsPolicy {
    const val MAX_REJECTIONS = 50
    const val MAX_REASON_CHARS = 200

    private val COORD_LIKE = Regex("-?\\d{1,3}\\.\\d{4,}")

    /** Truncates and masks anything that looks like a coordinate. */
    fun sanitizeReason(reason: String): String {
        val masked = COORD_LIKE.replace(reason.trim(), "#")
        return if (masked.length > MAX_REASON_CHARS) masked.substring(0, MAX_REASON_CHARS) else masked
    }
}
