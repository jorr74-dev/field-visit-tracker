package com.ec.visits.app

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.ec.visits.app.core.DiagnosticsPolicy
import com.ec.visits.app.core.EngineEvents
import com.ec.visits.app.core.JsonRead
import com.ec.visits.app.core.OutboxPolicy
import com.ec.visits.app.core.TimeUtil
import com.ec.visits.engine.EngineEvent
import com.ec.visits.engine.Json
import com.ec.visits.engine.TransitionKind
import com.ec.visits.engine.WireFormat
import java.util.UUID

/**
 * One app-private SQLite database: the event outbox, the engine snapshot (written in the same
 * transaction as the events it produced), the rep's local visit list and sync diagnostics.
 */
class AppDb private constructor(context: Context) : SQLiteOpenHelper(context, "field_visits.db", null, 3) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE outbox (" +
                "event_id TEXT PRIMARY KEY NOT NULL, " +
                "type TEXT NOT NULL, " +
                "t_ms INTEGER NOT NULL, " +
                "json TEXT NOT NULL, " +
                "attempts INTEGER NOT NULL DEFAULT 0, " +
                "held_until_ms INTEGER NOT NULL DEFAULT 0, " +
                "hold_count INTEGER NOT NULL DEFAULT 0)",
        )
        db.execSQL("CREATE INDEX outbox_type ON outbox(type)")
        db.execSQL(
            "CREATE TABLE visits (" +
                "visit_id TEXT PRIMARY KEY NOT NULL, " +
                "site_id TEXT NOT NULL, " +
                "site_name TEXT NOT NULL, " +
                "lot_arrive_ms INTEGER NOT NULL, " +
                "lot_depart_ms INTEGER, " +
                "inside_seconds INTEGER NOT NULL DEFAULT 0, " +
                "status TEXT NOT NULL, " +
                "ambiguous INTEGER NOT NULL DEFAULT 0, " +
                "candidates_json TEXT, " +
                "confirmed_site_id TEXT)",
        )
        db.execSQL("CREATE INDEX visits_arrive ON visits(lot_arrive_ms)")
        createV2Tables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE outbox ADD COLUMN held_until_ms INTEGER NOT NULL DEFAULT 0")
            createV2Tables(db)
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE outbox ADD COLUMN hold_count INTEGER NOT NULL DEFAULT 0")
            // Rows held under v2 count as held once.
            db.execSQL("UPDATE outbox SET hold_count = 1 WHERE held_until_ms > 0")
        }
    }

    private fun createV2Tables(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS engine_state (" +
                "id INTEGER PRIMARY KEY NOT NULL, " +
                "json TEXT NOT NULL, " +
                "saved_ms INTEGER NOT NULL)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS rejections (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "t_ms INTEGER NOT NULL, " +
                "event_type TEXT NOT NULL, " +
                "reason TEXT NOT NULL)",
        )
    }

    companion object {
        @Volatile
        private var instance: AppDb? = null

        fun get(context: Context): AppDb {
            val existing = instance
            if (existing != null) return existing
            synchronized(this) {
                val again = instance
                if (again != null) return again
                val created = AppDb(context.applicationContext)
                instance = created
                return created
            }
        }
    }
}

/**
 * Pending events (contract section 3 wire JSON). Engine events are converted with the engine's
 * WireFormat and inserted, together with the local visit-list update and the engine snapshot, in
 * one transaction on the tracking worker thread that produced them.
 */
class Outbox private constructor(private val helper: AppDb, private val visits: VisitLog) {

    companion object {
        const val TABLE = "outbox"
        private const val SNAPSHOT_ROW_ID = 1L

        @Volatile
        private var instance: Outbox? = null

        fun get(context: Context): Outbox {
            val existing = instance
            if (existing != null) return existing
            synchronized(this) {
                val again = instance
                if (again != null) return again
                val created = Outbox(AppDb.get(context), VisitLog.get(context))
                instance = created
                return created
            }
        }
    }

    /**
     * Events + visit list + engine snapshot ([snapshotJson], the state after these events) commit
     * together, so a restored engine never re-emits or re-mints a visit the outbox already has.
     */
    fun recordEngineEvents(events: List<EngineEvent>, siteName: (String) -> String, snapshotJson: String?) {
        if (events.isEmpty() && snapshotJson == null) return
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            for (e in events) {
                val id = UUID.randomUUID().toString()
                val t = EngineEvents.timeMs(e)
                val json = WireFormat.eventToJson(e, id, TimeUtil.tzOffsetMin(t))
                insert(db, id, EngineEvents.wireType(e), t, json)
                visits.applyInTx(db, e, siteName)
            }
            if (snapshotJson != null) writeSnapshot(db, snapshotJson)
            if (events.isNotEmpty()) enforceCap(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun saveSnapshot(json: String) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            writeSnapshot(db, json)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun loadSnapshot(): String? {
        return helper.readableDatabase.rawQuery(
            "SELECT json FROM engine_state WHERE id = ?",
            arrayOf(SNAPSHOT_ROW_ID.toString()),
        ).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }

    private fun writeSnapshot(db: SQLiteDatabase, json: String) {
        val cv = ContentValues()
        cv.put("id", SNAPSHOT_ROW_ID)
        cv.put("json", json)
        cv.put("saved_ms", System.currentTimeMillis())
        db.insertWithOnConflict("engine_state", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun enqueue(eventId: String, type: String, tMs: Long, json: String) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            insert(db, eventId, type, tMs, json)
            enforceCap(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun insert(db: SQLiteDatabase, id: String, type: String, tMs: Long, json: String) {
        val cv = ContentValues()
        cv.put("event_id", id)
        cv.put("type", type)
        cv.put("t_ms", tMs)
        cv.put("json", json)
        cv.put("attempts", 0)
        cv.put("held_until_ms", 0L)
        db.insertWithOnConflict(TABLE, null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun pendingCount(): Int = DatabaseUtils.queryNumEntries(helper.readableDatabase, TABLE).toInt()

    /**
     * F8: re-enrolment as a different rep. Drops every pending event and the local visit list and
     * stores [freshSnapshotJson] as the engine state, in one transaction, so nothing of the previous
     * rep is ever uploaded under the new token.
     */
    fun discardAllForNewEnrolment(freshSnapshotJson: String?) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            db.delete(TABLE, null, null)
            db.delete(VisitLog.TABLE, null, null)
            if (freshSnapshotJson != null) writeSnapshot(db, freshSnapshotJson) else db.delete("engine_state", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Oldest never-held rows first (insertion order). Held rows go through [nextOffHold], alone. */
    fun oldestReady(limit: Int, nowMs: Long): List<OutboxPolicy.Row> {
        val out = ArrayList<OutboxPolicy.Row>()
        helper.readableDatabase.rawQuery(
            "SELECT event_id, json, type, hold_count FROM outbox " +
                "WHERE hold_count = 0 AND held_until_ms <= ? ORDER BY rowid LIMIT ?",
            arrayOf(nowMs.toString(), limit.toString()),
        ).use { c ->
            while (c.moveToNext()) out.add(OutboxPolicy.Row(c.getString(0), c.getString(1), c.getString(2), c.getInt(3)))
        }
        return out
    }

    /** The oldest previously held row whose hold has expired. */
    fun nextOffHold(nowMs: Long): OutboxPolicy.Row? {
        return helper.readableDatabase.rawQuery(
            "SELECT event_id, json, type, hold_count FROM outbox " +
                "WHERE hold_count > 0 AND held_until_ms <= ? ORDER BY rowid LIMIT 1",
            arrayOf(nowMs.toString()),
        ).use { c ->
            if (c.moveToFirst()) OutboxPolicy.Row(c.getString(0), c.getString(1), c.getString(2), c.getInt(3)) else null
        }
    }

    fun markAttempt(ids: List<String>) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            for (id in ids) db.execSQL("UPDATE outbox SET attempts = attempts + 1 WHERE event_id = ?", arrayOf<Any>(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Keeps the row, parks it until [untilMs] and counts the hold (it is then sent alone). */
    fun hold(id: String, untilMs: Long) {
        helper.writableDatabase.execSQL(
            "UPDATE outbox SET held_until_ms = ?, hold_count = hold_count + 1 WHERE event_id = ?",
            arrayOf<Any>(untilMs, id),
        )
    }

    fun delete(ids: List<String>) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            for (id in ids) db.delete(TABLE, "event_id = ?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Cap at 50,000 rows: drop oldest TRACK_SAMPLE first; never TRANSITION / VISIT_CLOSED / REP_CONFIRM. */
    private fun enforceCap(db: SQLiteDatabase) {
        val total = DatabaseUtils.queryNumEntries(db, TABLE)
        if (total <= OutboxPolicy.MAX_ROWS) return
        val counts = HashMap<String, Int>()
        db.rawQuery("SELECT type, COUNT(*) FROM outbox GROUP BY type", arrayOf<String>()).use { c ->
            while (c.moveToNext()) counts[c.getString(0)] = c.getInt(1)
        }
        for ((type, n) in OutboxPolicy.evictionPlan(counts)) {
            db.execSQL(
                "DELETE FROM outbox WHERE rowid IN (SELECT rowid FROM outbox WHERE type = ? ORDER BY rowid LIMIT $n)",
                arrayOf<Any>(type),
            )
        }
        L.w("outbox over cap; evicted oldest low-priority events")
    }
}

/** Last 50 events the server refused (type, reason, time; never coordinates). */
class Diagnostics private constructor(private val helper: AppDb) {

    data class Rejection(val eventType: String, val reason: String, val tMs: Long)

    companion object {
        @Volatile
        private var instance: Diagnostics? = null

        fun get(context: Context): Diagnostics {
            val existing = instance
            if (existing != null) return existing
            synchronized(this) {
                val again = instance
                if (again != null) return again
                val created = Diagnostics(AppDb.get(context))
                instance = created
                return created
            }
        }
    }

    fun recordRejections(list: List<Rejection>) {
        if (list.isEmpty()) return
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            for (r in list) {
                val cv = ContentValues()
                cv.put("t_ms", r.tMs)
                cv.put("event_type", r.eventType)
                cv.put("reason", DiagnosticsPolicy.sanitizeReason(r.reason))
                db.insert("rejections", null, cv)
            }
            db.execSQL(
                "DELETE FROM rejections WHERE id NOT IN " +
                    "(SELECT id FROM rejections ORDER BY id DESC LIMIT ${DiagnosticsPolicy.MAX_REJECTIONS})",
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun latestRejection(): Rejection? {
        return helper.readableDatabase.rawQuery(
            "SELECT event_type, reason, t_ms FROM rejections ORDER BY id DESC LIMIT 1",
            arrayOf<String>(),
        ).use { c ->
            if (c.moveToFirst()) Rejection(c.getString(0), c.getString(1), c.getLong(2)) else null
        }
    }
}

/** The rep's local visit list (today's visits screen and the ambiguous-visit question). */
class VisitLog private constructor(private val helper: AppDb) {

    data class Choice(val siteId: String, val name: String)

    data class Entry(
        val visitId: String,
        val siteId: String,
        val siteName: String,
        val lotArriveMs: Long,
        val lotDepartMs: Long?,
        val insideSeconds: Long,
        val status: String,
        val ambiguous: Boolean,
        val candidates: List<Choice>,
        val confirmedSiteId: String?,
    )

    companion object {
        const val TABLE = "visits"
        const val STATUS_OPEN = "OPEN"

        @Volatile
        private var instance: VisitLog? = null

        fun get(context: Context): VisitLog {
            val existing = instance
            if (existing != null) return existing
            synchronized(this) {
                val again = instance
                if (again != null) return again
                val created = VisitLog(AppDb.get(context))
                instance = created
                return created
            }
        }
    }

    fun applyInTx(db: SQLiteDatabase, e: EngineEvent, siteName: (String) -> String) {
        when (e) {
            is EngineEvent.Transition -> {
                if (e.kind == TransitionKind.LOT_ARRIVE) {
                    val cv = ContentValues()
                    cv.put("visit_id", e.visitId)
                    cv.put("site_id", e.siteId)
                    cv.put("site_name", siteName(e.siteId))
                    cv.put("lot_arrive_ms", e.tMs)
                    cv.put("inside_seconds", 0L)
                    cv.put("status", STATUS_OPEN)
                    cv.put("ambiguous", 0)
                    db.insertWithOnConflict(TABLE, null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                } else {
                    val cv = ContentValues()
                    cv.put("site_id", e.siteId)
                    cv.put("site_name", siteName(e.siteId))
                    db.update(TABLE, cv, "visit_id = ? AND status = ?", arrayOf(e.visitId, STATUS_OPEN))
                }
            }
            is EngineEvent.VisitClosed -> {
                val s = e.summary
                val choices = s.candidates.map { c ->
                    linkedMapOf<String, Any?>("site_id" to c.siteId, "name" to siteName(c.siteId))
                }
                val cv = ContentValues()
                cv.put("site_id", s.siteId)
                cv.put("site_name", siteName(s.siteId))
                cv.put("lot_arrive_ms", s.lotArriveMs)
                cv.put("lot_depart_ms", s.lotDepartMs)
                cv.put("inside_seconds", s.insideSeconds)
                cv.put("status", s.status.name)
                cv.put("ambiguous", if (s.ambiguous) 1 else 0)
                cv.put("candidates_json", Json.write(choices))
                val n = db.update(TABLE, cv, "visit_id = ?", arrayOf(s.visitId))
                if (n == 0) {
                    cv.put("visit_id", s.visitId)
                    db.insertWithOnConflict(TABLE, null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                }
            }
            else -> Unit
        }
    }

    fun since(startMs: Long): List<Entry> {
        val out = ArrayList<Entry>()
        helper.readableDatabase.rawQuery(
            "SELECT visit_id, site_id, site_name, lot_arrive_ms, lot_depart_ms, inside_seconds, status, " +
                "ambiguous, candidates_json, confirmed_site_id FROM visits WHERE lot_arrive_ms >= ? ORDER BY lot_arrive_ms",
            arrayOf(startMs.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    Entry(
                        visitId = c.getString(0),
                        siteId = c.getString(1),
                        siteName = c.getString(2),
                        lotArriveMs = c.getLong(3),
                        lotDepartMs = if (c.isNull(4)) null else c.getLong(4),
                        insideSeconds = c.getLong(5),
                        status = c.getString(6),
                        ambiguous = c.getInt(7) != 0,
                        candidates = parseChoices(if (c.isNull(8)) null else c.getString(8)),
                        confirmedSiteId = if (c.isNull(9)) null else c.getString(9),
                    ),
                )
            }
        }
        return out
    }

    fun confirm(visitId: String, siteId: String, siteName: String) {
        val cv = ContentValues()
        cv.put("confirmed_site_id", siteId)
        cv.put("site_id", siteId)
        cv.put("site_name", siteName)
        helper.writableDatabase.update(TABLE, cv, "visit_id = ?", arrayOf(visitId))
    }

    fun prune(olderThanMs: Long) {
        helper.writableDatabase.delete(TABLE, "lot_arrive_ms < ?", arrayOf(olderThanMs.toString()))
    }

    private fun parseChoices(text: String?): List<Choice> {
        val list = JsonRead.parse(text) as? List<*> ?: return emptyList()
        val out = ArrayList<Choice>()
        for (x in list) {
            val m = x as? Map<*, *> ?: continue
            val id = m["site_id"] as? String ?: continue
            out.add(Choice(id, m["name"] as? String ?: id))
        }
        return out
    }
}
