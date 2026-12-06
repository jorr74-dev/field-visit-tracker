package com.ec.visits.app.core

/** One HTTP reply: [code] -1 = no connection, -2 = refused locally. */
data class HttpReply(val code: Int, val body: String?)

data class RejectionRecord(val eventType: String, val reason: String, val tMs: Long)

/** What the sync decision logic needs from the outbox (SQLite on the tablet, a fake in tests). */
interface OutboxPort {
    /** The oldest row whose hold has expired after being held at least once, or null. */
    fun nextOffHold(nowMs: Long): OutboxPolicy.Row?

    /** Oldest never-held rows, insertion order. */
    fun oldestReady(limit: Int, nowMs: Long): List<OutboxPolicy.Row>

    fun markAttempt(ids: List<String>)
    fun delete(ids: List<String>)

    /** Parks the row until [untilMs] and increments its hold count. */
    fun hold(id: String, untilMs: Long)

    fun recordRejections(list: List<RejectionRecord>)
}

/**
 * The upload decision logic of SyncManager, free of Android so it can be driven with fake replies.
 * Not thread-safe: SyncManager calls it only from its sync thread.
 *
 * Rules:
 * - a 2xx deletes the batch only when the reply accounts for every event (else Retry);
 * - 401 with the server's JSON -> re-enrol; any other failure -> keep every row and back off;
 * - 413 / 422-with-server-JSON, or [UploadPolicy.POISON_THRESHOLD] consecutive 400/5xx replies with
 *   the same first event_id, -> halve the batch until the bad event is alone, then hold it if it is
 *   protected (never dropped) or drop it with a diagnostics entry if it is low priority;
 * - a row that comes off hold is sent alone; failing again re-holds it for twice as long.
 */
class SyncRunner(
    private val outbox: OutboxPort,
    private val clock: () -> Long,
    private val newBatchId: () -> String,
) {
    sealed class Result {
        /** Nothing more ready to send, or the per-run batch budget was used. */
        data class Drained(val batches: Int) : Result()
        data class Backoff(val delayMs: Long, val reason: String) : Result()
        data class Reenrol(val reason: String) : Result()
    }

    var failures: Int = 0
        private set
    var nextAllowedMs: Long = 0L
        private set
    var batchLimit: Int = OutboxPolicy.BATCH_MAX
        private set
    var lastError: String? = null
        private set
    var lastSuccessMs: Long = 0L
        private set

    private var rejectedAdded = 0L
    private var poisonFirstId: String? = null
    private var poisonCount = 0
    private var ladderFor: String? = null

    /** Events the server (or the client-error path) refused since the last call. */
    fun takeRejectedCount(): Long {
        val n = rejectedAdded
        rejectedAdded = 0L
        return n
    }

    fun resetBackoff() {
        failures = 0
        nextAllowedMs = 0L
    }

    fun run(post: (String) -> HttpReply, maxBatches: Int = 25): Result {
        var batches = 0
        while (batches < maxBatches) {
            val now = clock()
            val offHold = outbox.nextOffHold(now)
            val rows = if (offHold != null) {
                listOf(offHold)
            } else {
                OutboxPolicy.selectBatch(outbox.oldestReady(batchLimit, now), batchLimit)
            }
            if (rows.isEmpty()) break
            val ids = rows.map { it.eventId }
            outbox.markAttempt(ids)
            val reply = post(BatchCodec.body(newBatchId(), now, rows.map { it.json }))
            when (val o = UploadPolicy.classify(reply.code, reply.body, rows.size)) {
                is UploadOutcome.Accepted -> onAccepted(rows, o.response)
                is UploadOutcome.Reenrol -> {
                    val reason = "The server no longer accepts this tablet (needs enrolment again)."
                    lastError = reason
                    return Result.Reenrol(reason)
                }
                is UploadOutcome.ClientError -> handleClientError(rows, o.reason)
                is UploadOutcome.Retry -> {
                    val alreadyIsolated = rows.size == 1 && rows[0].holdCount > 0
                    if (UploadPolicy.countsTowardPoison(reply.code) && (alreadyIsolated || poisonReached(rows[0].eventId))) {
                        handleClientError(rows, "${o.reason}, repeatedly for the same events", poisonPath = true)
                    } else {
                        if (reply.code >= 0 && !UploadPolicy.countsTowardPoison(reply.code)) resetPoison()
                        return backoff(o.reason)
                    }
                }
            }
            batches++
        }
        return Result.Drained(batches)
    }

    private fun onAccepted(rows: List<OutboxPolicy.Row>, response: BatchCodec.Response) {
        val now = clock()
        outbox.delete(rows.map { it.eventId })
        if (response.rejected.isNotEmpty()) {
            val typeById = HashMap<String, String>()
            for (row in rows) typeById[row.eventId] = row.type
            outbox.recordRejections(
                response.rejected.map { rj ->
                    val id = rj.eventId
                    val type = if (id != null) typeById[id] ?: "UNKNOWN" else "UNKNOWN"
                    RejectionRecord(type, rj.reason, now)
                },
            )
            rejectedAdded += response.rejected.size
        }
        lastSuccessMs = now
        lastError = null
        failures = 0
        nextAllowedMs = 0L
        batchLimit = OutboxPolicy.BATCH_MAX
        resetPoison()
    }

    /** True once the same first event_id has failed POISON_THRESHOLD times in a row (or the ladder is running for it). */
    private fun poisonReached(firstId: String): Boolean {
        if (ladderFor == firstId) return true
        if (poisonFirstId == firstId) {
            poisonCount++
        } else {
            poisonFirstId = firstId
            poisonCount = 1
        }
        if (poisonCount >= UploadPolicy.POISON_THRESHOLD) {
            ladderFor = firstId
            return true
        }
        return false
    }

    private fun resetPoison() {
        poisonFirstId = null
        poisonCount = 0
        ladderFor = null
    }

    private fun handleClientError(rows: List<OutboxPolicy.Row>, reason: String, poisonPath: Boolean = false) {
        val now = clock()
        when (val action = OutboxPolicy.onClientError(rows, poisonPath)) {
            is OutboxPolicy.ClientErrorAction.Shrink -> {
                batchLimit = action.newLimit
                lastError = "$reason; retrying in smaller pieces"
            }
            is OutboxPolicy.ClientErrorAction.DropSingle -> {
                val row = rows[0]
                outbox.delete(listOf(row.eventId))
                outbox.recordRejections(listOf(RejectionRecord(row.type.ifEmpty { "UNKNOWN" }, "$reason; dropped on the tablet", now)))
                rejectedAdded += 1
                lastError = "$reason; one low-priority event was dropped"
                batchLimit = OutboxPolicy.BATCH_MAX
                resetPoison()
            }
            is OutboxPolicy.ClientErrorAction.HoldSingle -> {
                val row = rows.firstOrNull()
                if (row != null) {
                    val holdMs = OutboxPolicy.holdDurationMs(row.holdCount)
                    outbox.hold(row.eventId, now + holdMs)
                    lastError = "$reason; one important event is kept on the tablet and retried in ${holdMs / 60_000L} minutes"
                }
                batchLimit = OutboxPolicy.BATCH_MAX
                resetPoison()
            }
        }
    }

    private fun backoff(reason: String): Result {
        failures++
        val delay = Backoff.delayMs(failures)
        nextAllowedMs = clock() + delay
        lastError = reason
        return Result.Backoff(delay, reason)
    }
}
