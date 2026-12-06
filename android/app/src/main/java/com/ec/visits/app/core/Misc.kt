package com.ec.visits.app.core

import com.ec.visits.engine.Site
import com.ec.visits.engine.SiteJson
import com.ec.visits.engine.TrackerState
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/** Server URL rules for enrolment: https only unless cleartext is allowed (debug builds). */
object UrlRules {
    sealed class Result {
        data class Ok(val baseUrl: String) : Result()
        data class Bad(val reason: String) : Result()
    }

    fun normalize(input: String, allowCleartext: Boolean): Result {
        var s = input.trim()
        if (s.isEmpty() || s == "https://" || s == "http://") return Result.Bad("Enter the server address.")
        if (!s.contains("://")) s = "https://$s"
        val uri = try {
            URI(s)
        } catch (e: URISyntaxException) {
            return Result.Bad("That is not a valid web address.")
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme == "http" && !allowCleartext) return Result.Bad("The address must start with https://")
        if (scheme != "https" && scheme != "http") return Result.Bad("The address must start with https://")
        val host = uri.host
        if (host.isNullOrEmpty()) return Result.Bad("That is not a valid web address.")
        if (uri.rawQuery != null || uri.rawFragment != null || uri.rawUserInfo != null) {
            return Result.Bad("Remove anything after ? or # from the address.")
        }
        val path = (uri.rawPath ?: "").trimEnd('/')
        val port = if (uri.port != -1) ":${uri.port}" else ""
        return Result.Ok("$scheme://${host.lowercase(Locale.ROOT)}$port$path")
    }
}

/** `POST /api/v1/device/enroll` response. */
object EnrollResponse {
    data class Parsed(val deviceId: String, val token: String, val repId: String?, val repName: String?)

    fun parse(text: String?): Parsed? {
        val m = JsonRead.parseObject(text) ?: return null
        val deviceId = JsonRead.string(m, "device_id")?.takeIf { it.isNotBlank() } ?: return null
        val token = JsonRead.string(m, "token")?.takeIf { it.isNotBlank() } ?: return null
        return Parsed(deviceId, token, JsonRead.string(m, "rep_id"), JsonRead.string(m, "rep_name"))
    }
}

/** `GET /api/v1/sites` response: `{"version": n, "sites": [...]}`. Parsed once, sites via the engine's SiteJson. */
object SitesResponse {
    class Parsed(val version: Long?, val sites: List<Site>, val rawCount: Int)

    fun parse(text: String?): Parsed? {
        val m = JsonRead.parseObject(text) ?: return null
        val arr = JsonRead.list(m, "sites") ?: return null
        val sites = ArrayList<Site>()
        for (x in arr) {
            val sm = x as? Map<*, *> ?: continue
            val s = try {
                SiteJson.siteFromMap(sm)
            } catch (e: RuntimeException) {
                null
            }
            if (s != null) sites.add(s)
        }
        return Parsed(JsonRead.long(m, "version"), sites, arr.size)
    }

    /** `?since=` answered "unchanged": same version and an empty list. */
    fun isUnchanged(p: Parsed, knownVersion: Long): Boolean = p.version == knownVersion && p.rawCount == 0

    enum class Decision {
        /** Keep the stored list. */
        UNCHANGED,

        /** Save this response as the whole site list (may be empty, when confirmed). */
        REPLACE,

        /** Empty list would erase a non-empty stored list: re-fetch once without `since` first. */
        CONFIRM_EMPTY,

        /** Not the server's sites JSON: keep the stored list. */
        REJECT,
    }

    /**
     * An empty `sites` list counts as "no sites" only when it is the server's JSON (object with a
     * numeric `version` and an explicit `sites: []`) AND the version differs from the stored one;
     * and when a non-empty stored list would be erased by a `since` fetch, it must first be
     * confirmed by a full fetch ([wasFullFetch]).
     */
    fun decide(p: Parsed?, knownVersion: Long, hasStoredFile: Boolean, storedCount: Int, wasFullFetch: Boolean): Decision {
        if (p == null) return Decision.REJECT
        if (p.rawCount > 0) return Decision.REPLACE
        val v = p.version ?: return Decision.REJECT
        if (hasStoredFile && v == knownVersion) return Decision.UNCHANGED
        if (hasStoredFile && storedCount > 0 && !wasFullFetch) return Decision.CONFIRM_EMPTY
        return Decision.REPLACE
    }
}

/** Which Keystore failures mean the key or ciphertext can never work again (N9, F8 M4). */
object KeyErrors {
    /** Permanent on their own, anywhere in the cause chain (matched by simple class name, incl. superclasses). */
    private val PERMANENT_SIMPLE_NAMES = setOf("KeyPermanentlyInvalidatedException", "AEADBadTagException")

    private const val UNRECOVERABLE = "java.security.UnrecoverableKeyException"

    /** An UnrecoverableKeyException must repeat after more than this before it counts as permanent. */
    const val UNRECOVERABLE_REPEAT_MS = 10L * 60_000L

    /** Thrown by the app itself when the key alias is gone while ciphertext exists. */
    class KeyMissingException : Exception("device key missing")

    private fun chain(t: Throwable): List<Throwable> {
        val out = ArrayList<Throwable>()
        var cur: Throwable? = t
        while (cur != null && out.size < 10) {
            out.add(cur)
            cur = cur.cause
        }
        return out
    }

    private fun classNames(t: Throwable): List<Class<*>> {
        val out = ArrayList<Class<*>>()
        var c: Class<*>? = t.javaClass
        while (c != null) {
            out.add(c)
            c = c.superclass
        }
        return out
    }

    /**
     * Permanent immediately: key invalidated (KeyPermanentlyInvalidatedException), tag mismatch
     * (AEADBadTagException) or key missing, anywhere in the cause chain. An
     * UnrecoverableKeyException alone is NOT permanent (Keystore2 can wrap transient errors in it).
     */
    fun isPermanent(t: Throwable): Boolean = chain(t).any { e ->
        e is KeyMissingException || classNames(e).any { PERMANENT_SIMPLE_NAMES.contains(it.simpleName) }
    }

    fun isUnrecoverable(t: Throwable): Boolean = chain(t).any { e -> classNames(e).any { it.name == UNRECOVERABLE } }

    /** Thrown by the app when the alias exists but getKey() returns null (may be transient; F11). */
    class KeyNullException : Exception("device key returned null")

    /** Failures that wipe the key only when they repeat ([decide]). */
    fun isRepeatClass(t: Throwable): Boolean = isUnrecoverable(t) || chain(t).any { it is KeyNullException }

    /** Distinct failures needed across process lifetimes (restarts) before the key is wiped. */
    const val CROSS_RESTART_FAILURES = 3

    /**
     * Persisted across restarts: how many distinct process lifetimes saw a repeat-class failure
     * since the last success, and the last such process.
     */
    data class RepeatState(val processFailures: Int = 0, val lastProcessId: String? = null)

    /**
     * [firstInProcessMs]: first repeat-class failure in THIS process (keep in memory only);
     * [state]: persist it. Both reset on wipe and on success.
     */
    data class Decision(val wipe: Boolean, val firstInProcessMs: Long?, val state: RepeatState)

    /**
     * F11. Wipe the key for an [isPermanent] failure at once. A repeat-class failure
     * (UnrecoverableKeyException, getKey() null) wipes it only when it repeats more than
     * [UNRECOVERABLE_REPEAT_MS] after the first one in the SAME process lifetime, or when it has
     * been seen in [CROSS_RESTART_FAILURES] different process lifetimes (two boot races do not
     * wipe). Anything else is transient and changes nothing.
     */
    fun decide(t: Throwable, nowMs: Long, processId: String, firstInProcessMs: Long?, state: RepeatState): Decision {
        if (isPermanent(t)) return Decision(true, null, RepeatState())
        if (!isRepeatClass(t)) return Decision(false, firstInProcessMs, state)
        val count = if (state.lastProcessId == processId) state.processFailures else state.processFailures + 1
        val sameProcessRepeat = firstInProcessMs != null && nowMs - firstInProcessMs > UNRECOVERABLE_REPEAT_MS
        if (sameProcessRepeat || count >= CROSS_RESTART_FAILURES) return Decision(true, null, RepeatState())
        return Decision(false, firstInProcessMs ?: nowMs, RepeatState(count, processId))
    }

    /** After a successful read: nothing pending. */
    fun afterSuccess(): Decision = Decision(false, null, RepeatState())
}

/** GNSS snapshot math (contract: avgCn0DbHzTop4 = mean of the four strongest C/N0 values > 0). */
object GnssMath {
    data class Summary(val usedSatellites: Int, val avgCn0DbHzTop4: Float)

    fun summarize(usedInFix: BooleanArray, cn0DbHz: FloatArray): Summary? {
        val n = minOf(usedInFix.size, cn0DbHz.size)
        var used = 0
        val values = ArrayList<Float>()
        for (i in 0 until n) {
            if (usedInFix[i]) used++
            val c = cn0DbHz[i]
            if (!c.isNaN() && !c.isInfinite() && c > 0f) values.add(c)
        }
        if (values.isEmpty()) return null
        values.sortDescending()
        val k = minOf(4, values.size)
        var sum = 0f
        for (i in 0 until k) sum += values[i]
        return Summary(used, sum / k)
    }

    /** GNSS must have been registered this long before "no satellites" counts as indoor evidence. */
    const val NO_SIGNAL_MIN_REGISTERED_MS = 30_000L

    /**
     * The snapshot to feed the engine for one status callback. When no satellite reports C/N0 > 0
     * (deep indoors) this returns used = 0, cn0 = 0 (full indoor evidence for the engine), but only
     * in NEAR/INSIDE, with location enabled and GNSS registered for at least 30 s. Otherwise null.
     */
    fun snapshotFor(
        usedInFix: BooleanArray,
        cn0DbHz: FloatArray,
        registeredForMs: Long,
        nearOrInside: Boolean,
        locationEnabled: Boolean,
    ): Summary? {
        val s = summarize(usedInFix, cn0DbHz)
        if (s != null) return s
        if (!nearOrInside || !locationEnabled || registeredForMs < NO_SIGNAL_MIN_REGISTERED_MS) return null
        return Summary(0, 0f)
    }
}

/** Rules applied when an enrolment succeeds. */
object EnrolRules {
    /**
     * Re-enrolment to a new device id or a different rep invalidates the cached sites version, so
     * the first fetch is a full one (never `?since=` against another enrolment's version).
     * A first enrolment (no previous device id) also needs a full fetch.
     */
    fun needsFullSiteFetch(oldDeviceId: String?, oldRepId: String?, newDeviceId: String, newRepId: String?): Boolean =
        oldDeviceId == null || oldDeviceId != newDeviceId || oldRepId != newRepId

    /**
     * F8: the previous enrolment's data (outbox, engine state, sites) must be discarded before the
     * new token is stored. True when there was a previous enrolment and the rep differs, or when it
     * cannot be proven to be the same rep (a rep id missing on either side).
     */
    fun isDifferentRep(oldDeviceId: String?, oldRepId: String?, newRepId: String?): Boolean {
        if (oldDeviceId == null) return false
        if (oldRepId == null || newRepId == null) return true
        return oldRepId != newRepId
    }

    /** Plain-language confirmation before re-enrolling with unsent data on the tablet. */
    fun discardWarning(pendingEvents: Int, openVisit: Boolean, previousRepName: String?): String {
        val who = if (previousRepName.isNullOrBlank()) "the previous enrolment" else "the previous enrolment ($previousRepName)"
        val events = if (pendingEvents == 1) "1 unsent event" else "$pendingEvents unsent events"
        val visit = if (openVisit) " and a visit that is still open" else ""
        return "This tablet still has $events$visit from $who. If you enrol as a different rep, they will be " +
            "discarded and never sent. If you enrol again as the same rep, they are kept and sent."
    }
}

/** Plain-language enrolment failure messages. */
object EnrolMessages {
    /** The server's own `{"detail": "..."}` text, when the body is that JSON with a string detail. */
    fun serverDetail(body: String?): String? {
        val m = JsonRead.parseObject(body) ?: return null
        val d = (m["detail"] as? String)?.trim() ?: return null
        return if (d.isEmpty()) null else d.take(300)
    }

    fun forFailure(httpCode: Int, localError: String?, body: String? = null): String = when {
        // 409 carries the server's reason (e.g. "rep not tracked ..."); "try again" only without one.
        httpCode == 409 && serverDetail(body) != null -> "The server refused enrolment: ${serverDetail(body)}"
        httpCode == -2 -> localError ?: "Only https:// server addresses are allowed."
        httpCode < 0 -> "Could not reach the server. Check the address and the internet connection."
        httpCode in 200..299 -> "The server's reply was not understood. Check the server address."
        httpCode == 404 || httpCode == 405 ->
            "The server address looks wrong (HTTP $httpCode). Use the address your manager gave you, " +
                "without /api/... at the end."
        httpCode == 409 -> "The server was busy finishing another enrolment (HTTP 409). Try again in a moment."
        httpCode in 300..399 -> "A Wi-Fi sign-in page or proxy is in the way (HTTP $httpCode). Sign in to the Wi-Fi or use mobile data."
        httpCode in 400..499 -> "The server did not accept this code (HTTP $httpCode). It may be mistyped, already used, or expired."
        else -> "The server had a problem (HTTP $httpCode). Try again in a few minutes."
    }
}

/** Text for the rep UI. Words, never colour alone. */
object StatusText {
    const val SWITCHED_OFF_TEXT = "Tracking is switched off for this account by your manager"

    fun headline(
        trackingActive: Boolean,
        inWindow: Boolean,
        state: TrackerState?,
        siteName: String?,
        trackingEnabled: Boolean = true,
    ): String {
        if (!trackingEnabled) return "TRACKING SWITCHED OFF"
        if (!trackingActive) return if (inWindow) "NOT TRACKING" else "OUTSIDE WORK HOURS"
        val name = if (siteName.isNullOrBlank()) "account" else siteName
        return when (state ?: TrackerState.IDLE) {
            TrackerState.IDLE -> "TRACKING"
            TrackerState.NEAR -> "NEAR $name"
            TrackerState.ON_LOT -> "ON LOT $name"
            TrackerState.INSIDE -> "INSIDE $name"
        }
    }

    /** 754_000 ms -> "12:34"; 3_754_000 ms -> "1:02:34". */
    fun clock(ms: Long): String {
        val s = if (ms < 0L) 0L else ms / 1000L
        val h = s / 3600L
        val m = (s % 3600L) / 60L
        val sec = s % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        } else {
            String.format(Locale.US, "%d:%02d", m, sec)
        }
    }

    /** Seconds rounded to whole minutes, e.g. "23 min". */
    fun minutes(seconds: Long): String {
        val s = if (seconds < 0L) 0L else seconds
        return "${(s + 30L) / 60L} min"
    }

    fun visitStatus(status: String, ambiguous: Boolean, confirmedByRep: Boolean): String = when (status) {
        "OPEN" -> "In progress"
        "CONFIRMED" -> "Confirmed"
        "LOT_ONLY" -> "Parking lot only"
        "UNVERIFIED" -> when {
            confirmedByRep -> "Store chosen by you"
            ambiguous -> "Needs your answer"
            else -> "Unverified"
        }
        "TRACKING_GAP" -> "Tracking gap"
        else -> status
    }
}
