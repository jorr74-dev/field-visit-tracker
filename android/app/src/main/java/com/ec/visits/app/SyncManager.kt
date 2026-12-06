package com.ec.visits.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.HandlerThread
import com.ec.visits.app.core.AppConfig
import com.ec.visits.app.core.Backoff
import com.ec.visits.app.core.ConfigParser
import com.ec.visits.app.core.HttpReply
import com.ec.visits.app.core.OutboxPolicy
import com.ec.visits.app.core.OutboxPort
import com.ec.visits.app.core.RejectionRecord
import com.ec.visits.app.core.SitesResponse
import com.ec.visits.app.core.SyncRunner
import com.ec.visits.app.core.UploadPolicy
import com.ec.visits.engine.Site
import java.util.UUID

/**
 * Uploads the outbox and refreshes config and sites. Runs on its own HandlerThread; all mutable
 * fields below are touched only on that thread (except the volatile ones). The upload decisions
 * live in the pure [SyncRunner] (unit-tested with fake replies).
 */
object SyncManager {

    interface Listener {
        fun onSitesUpdated(sites: List<Site>)
        fun onConfigUpdated(config: AppConfig)
    }

    private const val PERIOD_MS = 5L * 60_000L
    private const val REFRESH_INTERVAL_MS = 6L * 3_600_000L
    private const val MAX_BATCHES_PER_RUN = 25

    @Volatile
    var listener: Listener? = null

    @Volatile
    private var handler: Handler? = null
    private lateinit var appCtx: Context
    private var runner: SyncRunner? = null

    // sync-thread state
    private var periodicScheduled = false

    private val periodic = Runnable {
        periodicScheduled = false
        runSync(false)
    }

    private val refreshTimer = Runnable { refresh(false) }

    @Synchronized
    fun init(ctx: Context) {
        if (handler != null) return
        appCtx = ctx.applicationContext
        val t = HandlerThread("ec-sync")
        t.start()
        val h = Handler(t.looper)
        handler = h
        registerNetworkCallback(h)
        h.post { runSync(false) }
    }

    fun requestSync(ignoreBackoff: Boolean = false) {
        handler?.post { runSync(ignoreBackoff) }
    }

    fun requestRefresh(force: Boolean) {
        handler?.post { refresh(force) }
    }

    /** Refresh config/sites if the last successful refresh is older than [maxAgeMs]. */
    fun requestRefreshIfOlderThan(maxAgeMs: Long) {
        handler?.post {
            val store = SecureStore.get(appCtx)
            if (System.currentTimeMillis() - store.lastRefreshMs >= maxAgeMs) refresh(true)
        }
    }

    /** Called after events were inserted: make sure a periodic upload is pending. */
    fun notifyEnqueued() {
        handler?.post { ensurePeriodic(PERIOD_MS) }
    }

    private fun runner(): SyncRunner {
        val existing = runner
        if (existing != null) return existing
        val created = SyncRunner(OutboxAdapter(appCtx), { System.currentTimeMillis() }, { UUID.randomUUID().toString() })
        runner = created
        return created
    }

    /** SQLite outbox + diagnostics table behind the pure [OutboxPort]. */
    private class OutboxAdapter(ctx: Context) : OutboxPort {
        private val outbox = Outbox.get(ctx)
        private val diagnostics = Diagnostics.get(ctx)

        override fun nextOffHold(nowMs: Long): OutboxPolicy.Row? = outbox.nextOffHold(nowMs)
        override fun oldestReady(limit: Int, nowMs: Long): List<OutboxPolicy.Row> = outbox.oldestReady(limit, nowMs)
        override fun markAttempt(ids: List<String>) = outbox.markAttempt(ids)
        override fun delete(ids: List<String>) = outbox.delete(ids)
        override fun hold(id: String, untilMs: Long) = outbox.hold(id, untilMs)
        override fun recordRejections(list: List<RejectionRecord>) {
            diagnostics.recordRejections(list.map { Diagnostics.Rejection(it.eventType, it.reason, it.tMs) })
        }
    }

    private fun registerNetworkCallback(h: Handler) {
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Runs on the sync thread (handler passed below).
                runner().resetBackoff()
                runSync(true)
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb, h)
        } catch (e: RuntimeException) {
            L.w("network callback not registered", e)
        }
    }

    private fun isOnline(): Boolean {
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return try {
            val n = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(n) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (e: RuntimeException) {
            false
        }
    }

    private fun pendingCount(): Int = try {
        Outbox.get(appCtx).pendingCount()
    } catch (e: RuntimeException) {
        0
    }

    private fun ensurePeriodic(delayMs: Long) {
        val h = handler ?: return
        if (periodicScheduled) return
        if (pendingCount() <= 0) return
        h.postDelayed(periodic, delayMs)
        periodicScheduled = true
    }

    private fun reschedule(delayMs: Long) {
        val h = handler ?: return
        h.removeCallbacks(periodic)
        periodicScheduled = false
        h.postDelayed(periodic, delayMs)
        periodicScheduled = true
    }

    private fun markReenrol(store: SecureStore, reason: String) {
        store.needsReenrol = true
        store.reenrolReason = reason
        store.lastSyncError = reason
        handler?.removeCallbacks(periodic)
        periodicScheduled = false
    }

    /**
     * Outside tracking (end of day) the in-process handler may die with the process: back it up
     * with a one-shot alarm so the last visits are not left until the next morning.
     */
    private fun scheduleRetryAlarmIfIdle(delayMs: Long) {
        if (TrackingStatus.current.trackingActive) return
        if (pendingCount() <= 0) return
        Alarms.scheduleSyncRetry(appCtx, System.currentTimeMillis() + maxOf(delayMs, Backoff.MIN_MS))
    }

    // ------------------------------------------------------------------ upload

    private fun runSync(ignoreBackoff: Boolean) {
        val store = SecureStore.get(appCtx)
        if (store.needsReenrol) return
        val base = store.serverUrl ?: return
        val token = store.token()
        if (token == null) {
            // Keystore not available right now (transient): keep the rows and try again later.
            if (store.hasStoredToken) {
                store.lastSyncError = "The secure key is not available right now; sending will be retried."
                reschedule(Backoff.MIN_MS * 2)
            }
            return
        }
        if (store.deviceId == null) return
        val r = runner()
        val now = System.currentTimeMillis()
        if (!ignoreBackoff && now < r.nextAllowedMs) {
            reschedule(r.nextAllowedMs - now)
            return
        }
        if (!isOnline()) {
            ensurePeriodic(PERIOD_MS)
            scheduleRetryAlarmIfIdle(PERIOD_MS)
            return
        }
        if (now - store.lastRefreshMs >= REFRESH_INTERVAL_MS) refresh(false)
        if (store.needsReenrol) return

        val url = "$base/api/v1/events/batch"
        val result = r.run({ body ->
            val reply = Http.request("POST", url, token, body)
            HttpReply(reply.code, reply.body)
        }, MAX_BATCHES_PER_RUN)

        val added = r.takeRejectedCount()
        if (added > 0L) {
            store.rejectedTotal = store.rejectedTotal + added
            L.w("server or client-error path refused $added event(s)")
        }
        if (r.lastSuccessMs > store.lastSyncMs) store.lastSyncMs = r.lastSuccessMs
        store.lastSyncError = r.lastError
        when (result) {
            is SyncRunner.Result.Drained -> ensurePeriodic(PERIOD_MS)
            is SyncRunner.Result.Backoff -> {
                reschedule(result.delayMs)
                scheduleRetryAlarmIfIdle(result.delayMs)
            }
            is SyncRunner.Result.Reenrol -> markReenrol(store, result.reason)
        }
    }

    // ------------------------------------------------------------------ config + sites

    private fun refresh(force: Boolean) {
        val h = handler ?: return
        val store = SecureStore.get(appCtx)
        if (store.needsReenrol) return
        val base = store.serverUrl ?: return
        val token = store.token() ?: return
        val now = System.currentTimeMillis()
        if (!force && now - store.lastRefreshMs < REFRESH_INTERVAL_MS) return
        if (!isOnline()) return
        val okConfig = refreshConfig(base, token, store)
        if (store.needsReenrol) return
        val okSites = refreshSites(base, token, store)
        if (store.needsReenrol) return
        if (okConfig && okSites) store.lastRefreshMs = now
        h.removeCallbacks(refreshTimer)
        h.postDelayed(refreshTimer, if (okConfig && okSites) REFRESH_INTERVAL_MS else Backoff.MAX_MS)
    }

    /** 401 means re-enrol only when the body is the server's own JSON; a proxy's 401 is ignored. */
    private fun isServer401(r: Http.Result): Boolean = r.code == 401 && UploadPolicy.isServerJson(r.body)

    private fun refreshConfig(base: String, token: String, store: SecureStore): Boolean {
        val r = Http.request("GET", "$base/api/v1/config", token, null)
        if (isServer401(r)) {
            markReenrol(store, "The server no longer accepts this tablet (needs enrolment again).")
            return false
        }
        if (!r.ok) return false
        val body = r.body ?: return false
        val cfg = ConfigParser.parse(body) ?: return false
        val wasEnabled = ConfigStore.load(appCtx).trackingEnabled
        store.configJson = body
        // Alarms follow tracking_enabled; a running service stops itself via onConfigUpdated.
        TrackingSwitch.apply(appCtx, cfg, wasEnabled)
        listener?.onConfigUpdated(cfg)
        return true
    }

    /**
     * `?since=` when a version and a stored list exist. An empty list erases the stored sites only
     * when it is the server's JSON with a new version, and (if sites are stored) only after a full
     * fetch without `since` confirms it ([SitesResponse.decide]).
     */
    private fun refreshSites(base: String, token: String, store: SecureStore): Boolean {
        val known = store.sitesVersion
        val hasFile = SiteStore.exists(appCtx)
        val useSince = known >= 0L && hasFile
        return fetchSites(base, token, store, known, hasFile, wasFullFetch = !useSince, allowConfirm = true)
    }

    private fun fetchSites(
        base: String, token: String, store: SecureStore, known: Long, hasFile: Boolean,
        wasFullFetch: Boolean, allowConfirm: Boolean,
    ): Boolean {
        val url = if (wasFullFetch) "$base/api/v1/sites" else "$base/api/v1/sites?since=$known"
        val r = Http.request("GET", url, token, null)
        if (isServer401(r)) {
            markReenrol(store, "The server no longer accepts this tablet (needs enrolment again).")
            return false
        }
        if (!r.ok) return false
        val body = r.body ?: return false
        val parsed = SitesResponse.parse(body)
        val storedCount = if (hasFile && parsed != null && parsed.rawCount == 0) SiteStore.load(appCtx).size else 0
        return when (SitesResponse.decide(parsed, known, hasFile, storedCount, wasFullFetch)) {
            SitesResponse.Decision.UNCHANGED -> true
            SitesResponse.Decision.REJECT -> false
            SitesResponse.Decision.CONFIRM_EMPTY ->
                if (allowConfirm) {
                    fetchSites(base, token, store, known, hasFile, wasFullFetch = true, allowConfirm = false)
                } else {
                    false
                }
            SitesResponse.Decision.REPLACE -> {
                val p = parsed ?: return false
                if (!SiteStore.save(appCtx, body)) return false
                store.sitesVersion = p.version ?: -1L
                // Removed sites are dropped locally: the stored file and the engine get the new list.
                listener?.onSitesUpdated(p.sites)
                true
            }
        }
    }
}
