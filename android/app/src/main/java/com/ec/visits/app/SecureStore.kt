package com.ec.visits.app

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.ec.visits.app.core.KeyErrors
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Device token encrypted with an AES-GCM key held in the Android Keystore (ciphertext + IV in
 * SharedPreferences). Everything else (server URL, device id, rep name, local diagnostics) is in
 * plain app-private prefs. The token is never logged.
 */
class SecureStore private constructor(context: Context) {

    companion object {
        private const val PREFS = "field_visits"
        private const val KEY_ALIAS = "field_visits_device_token_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        @Volatile
        private var instance: SecureStore? = null

        fun get(context: Context): SecureStore {
            val existing = instance
            if (existing != null) return existing
            synchronized(this) {
                val again = instance
                if (again != null) return again
                val app = context.applicationContext
                val created = SecureStore(app)
                created.onKeystoreFailureHook = {
                    Background.run {
                        AppEvents.health(
                            app, com.ec.visits.app.core.AppHealthKind.KEY_LOST,
                            "stored token unreadable; re-enrolment needed",
                        )
                    }
                }
                instance = created
                return created
            }
        }
    }

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile
    private var cachedToken: String? = null

    // ------------------------------------------------------------------ token (encrypted)

    /** Encrypts and stores the token. On failure the key alias is deleted and the attempt retried once. */
    @Synchronized
    fun saveToken(token: String): Boolean {
        if (encryptAndStore(token)) return true
        deleteKeyQuietly()
        return encryptAndStore(token)
    }

    private fun encryptAndStore(token: String): Boolean {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val ct = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
            val ok = prefs.edit()
                .putString("token_iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .putString("token_ct", Base64.encodeToString(ct, Base64.NO_WRAP))
                .commit()
            if (ok) cachedToken = token
            ok
        } catch (e: Exception) {
            L.w("token encryption failed", e)
            false
        }
    }

    /** True while a transient Keystore failure prevents reading the token ("not available now"). */
    @Volatile
    var tokenTemporarilyUnavailable: Boolean = false
        private set

    /**
     * The device token, or null when there is none or it is not available right now. Only a
     * key-invalidated / unrecoverable-key / tag-mismatch / key-missing failure, or corrupted stored
     * ciphertext, wipes the key and asks for re-enrolment ([KeyErrors.isPermanent]); any other
     * failure is transient: null now, retried on the next call, no re-enrolment (N9).
     */
    fun token(): String? {
        cachedToken?.let { return it }
        val ivText = prefs.getString("token_iv", null) ?: return null
        val ctText = prefs.getString("token_ct", null) ?: return null
        val decoded: Pair<ByteArray, ByteArray> = try {
            Pair(Base64.decode(ivText, Base64.NO_WRAP), Base64.decode(ctText, Base64.NO_WRAP))
        } catch (e: IllegalArgumentException) {
            L.w("stored token is corrupted", e)
            onKeystoreFailure()
            return null
        }
        val iv = decoded.first
        val ct = decoded.second
        return try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
            ks.load(null)
            if (!ks.containsAlias(KEY_ALIAS)) throw KeyErrors.KeyMissingException()
            // F11: alias present but no key returned may be transient: repeat-class, not permanent.
            val key = ks.getKey(KEY_ALIAS, null) as? SecretKey ?: throw KeyErrors.KeyNullException()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            val plain = String(cipher.doFinal(ct), Charsets.UTF_8)
            cachedToken = plain
            tokenTemporarilyUnavailable = false
            applyKeyDecision(KeyErrors.afterSuccess())
            plain
        } catch (e: Exception) {
            val state = KeyErrors.RepeatState(
                prefs.getInt("key_fail_process_count", 0),
                prefs.getString("key_fail_last_process", null),
            )
            val d = KeyErrors.decide(e, System.currentTimeMillis(), processId, firstKeyFailureInProcessMs, state)
            applyKeyDecision(d)
            if (d.wipe) {
                L.w("token key permanently unusable", e)
                onKeystoreFailure()
            } else {
                L.w("token not available right now; will retry", e)
                tokenTemporarilyUnavailable = true
            }
            null
        }
    }

    /** Identifies this process lifetime for the cross-restart failure count (F11). */
    private val processId: String = java.util.UUID.randomUUID().toString()

    /** First repeat-class key failure in this process lifetime (memory only, by design). */
    @Volatile
    private var firstKeyFailureInProcessMs: Long? = null

    private fun applyKeyDecision(d: KeyErrors.Decision) {
        firstKeyFailureInProcessMs = d.firstInProcessMs
        val ed = prefs.edit()
        ed.remove("first_unrecoverable_ms") // F8 key, superseded
        if (d.state.processFailures == 0 && d.state.lastProcessId == null) {
            ed.remove("key_fail_process_count").remove("key_fail_last_process")
        } else {
            ed.putInt("key_fail_process_count", d.state.processFailures)
            ed.putString("key_fail_last_process", d.state.lastProcessId)
        }
        ed.apply()
    }

    /** Ciphertext is stored (the token itself may be temporarily unreadable). */
    val hasStoredToken: Boolean
        get() = prefs.getString("token_ct", null) != null && prefs.getString("token_iv", null) != null

    /**
     * The stored token can no longer be decrypted (key lost or corrupted, e.g. after a system
     * update or a device transfer). Wipe the broken key and ciphertext so a fresh enrolment can
     * succeed, ask for re-enrolment with a plain reason, and record a HEALTH event. The outbox is
     * kept and sent after enrolment.
     */
    @Synchronized
    private fun onKeystoreFailure() {
        if (prefs.getString("token_ct", null) == null) return // already handled
        deleteKeyQuietly()
        prefs.edit()
            .remove("token_iv")
            .remove("token_ct")
            .putBoolean("needs_reenrol", true)
            .putString(
                "reenrol_reason",
                "This tablet's secure key stopped working (this can happen after a system update). " +
                    "Ask your manager for a new one-time code and enrol again. Visits recorded meanwhile stay on the tablet.",
            )
            .commit()
        cachedToken = null
        onKeystoreFailureHook?.invoke()
    }

    /** Set by the app to enqueue the HEALTH event (kept out of this class to avoid a cycle at init). */
    @Volatile
    var onKeystoreFailureHook: (() -> Unit)? = null

    private fun deleteKeyQuietly() {
        try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
            ks.load(null)
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
        } catch (e: Exception) {
            L.w("key alias delete failed", e)
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
        ks.load(null)
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        kg.init(spec)
        return kg.generateKey()
    }

    /**
     * Enrolled = server, device id and stored token ciphertext. Does not decrypt, so a transient
     * Keystore error never sends the rep back to the enrolment screen; callers that need the token
     * call [token] and retry later when it is null.
     */
    val isEnrolled: Boolean
        get() = serverUrl != null && deviceId != null && hasStoredToken

    // ------------------------------------------------------------------ plain prefs

    private fun str(k: String): String? = prefs.getString(k, null)
    private fun putStr(k: String, v: String?) {
        prefs.edit().putString(k, v).apply()
    }
    private fun lng(k: String, def: Long): Long = prefs.getLong(k, def)
    private fun putLng(k: String, v: Long) {
        prefs.edit().putLong(k, v).apply()
    }
    private fun bool(k: String): Boolean = prefs.getBoolean(k, false)
    private fun putBool(k: String, v: Boolean) {
        prefs.edit().putBoolean(k, v).apply()
    }

    var serverUrl: String?
        get() = str("server_url")
        set(value) = putStr("server_url", value)

    var deviceId: String?
        get() = str("device_id")
        set(value) = putStr("device_id", value)

    var repId: String?
        get() = str("rep_id")
        set(value) = putStr("rep_id", value)

    var repName: String?
        get() = str("rep_name")
        set(value) = putStr("rep_name", value)

    var deviceLabel: String?
        get() = str("device_label")
        set(value) = putStr("device_label", value)

    /** Set on HTTP 401: sync stops, the outbox is kept, the UI asks for a new code. */
    var needsReenrol: Boolean
        get() = bool("needs_reenrol")
        set(value) = putBool("needs_reenrol", value)

    /** Plain-language reason shown with the re-enrolment request. */
    var reenrolReason: String?
        get() = str("reenrol_reason")
        set(value) = putStr("reenrol_reason", value)

    /** True when the last exact alarm had to fall back to an inexact one. */
    var exactAlarmsDenied: Boolean
        get() = bool("exact_alarms_denied")
        set(value) = putBool("exact_alarms_denied", value)

    var lastStartRefusedReportMs: Long
        get() = lng("last_start_refused_report_ms", 0L)
        set(value) = putLng("last_start_refused_report_ms", value)

    /** Persisted tracking timebase and the boot it belongs to (-1 = none). */
    val timebaseOffsetMs: Long get() = lng("timebase_offset_ms", 0L)
    val timebaseBootCount: Int get() = prefs.getInt("timebase_boot_count", -1)

    fun saveTimebase(offsetMs: Long, bootCount: Int) {
        prefs.edit().putLong("timebase_offset_ms", offsetMs).putInt("timebase_boot_count", bootCount).apply()
    }

    var timebaseRecapturedAtMs: Long
        get() = lng("timebase_recaptured_at_ms", 0L)
        set(value) = putLng("timebase_recaptured_at_ms", value)

    /** Permission steps where Android will no longer show its dialog (denied, no rationale). */
    val blockedSteps: Set<String>
        get() = HashSet(prefs.getStringSet("blocked_steps", null) ?: emptySet<String>())

    fun setStepBlocked(key: String, blocked: Boolean) {
        val s = HashSet(blockedSteps)
        if (blocked) s.add(key) else s.remove(key)
        prefs.edit().putStringSet("blocked_steps", s).apply()
    }

    /** Raw `GET /api/v1/config` body. */
    var configJson: String?
        get() = str("config_json")
        set(value) = putStr("config_json", value)

    var sitesVersion: Long
        get() = lng("sites_version", -1L)
        set(value) = putLng("sites_version", value)

    var lastRefreshMs: Long
        get() = lng("last_refresh_ms", 0L)
        set(value) = putLng("last_refresh_ms", value)

    var lastSyncMs: Long
        get() = lng("last_sync_ms", 0L)
        set(value) = putLng("last_sync_ms", value)

    var lastSyncError: String?
        get() = str("last_sync_error")
        set(value) = putStr("last_sync_error", value)

    /** Local diagnostics: events the server refused (deleted from the outbox). */
    var rejectedTotal: Long
        get() = lng("rejected_total", 0L)
        set(value) = putLng("rejected_total", value)

    var lastHeartbeatMs: Long
        get() = lng("last_heartbeat_ms", 0L)
        set(value) = putLng("last_heartbeat_ms", value)

    /** True while the tracking service is running; still true after a process kill -> restart detection. */
    var serviceRunning: Boolean
        get() = bool("service_running")
        set(value) = putBool("service_running", value)

    /** Whether a visit was open at the last engine snapshot (used when deciding to start outside the window). */
    var visitOpenHint: Boolean
        get() = bool("visit_open_hint")
        set(value) = putBool("visit_open_hint", value)

    var reportedLocationOff: Boolean
        get() = bool("reported_location_off")
        set(value) = putBool("reported_location_off", value)

    /** Diagnostics: location time minus the tracking timebase, ms (Long.MIN_VALUE = not measured yet). */
    var clockSkewMs: Long
        get() = lng("clock_skew_ms", Long.MIN_VALUE)
        set(value) = putLng("clock_skew_ms", value)

    var clockSkewAtMs: Long
        get() = lng("clock_skew_at_ms", 0L)
        set(value) = putLng("clock_skew_at_ms", value)

    /**
     * F7: BSSIDs of the rep's own hotspots/tethers (most recent first, at most 5). BSSIDs only,
     * never SSIDs; kept on the tablet, never sent.
     */
    var hotspotBssids: List<String>
        get() = (str("hotspot_bssids") ?: "").split(",").map { it.trim() }.filter { it.isNotEmpty() }
        set(value) = putStr("hotspot_bssids", value.joinToString(","))

    /**
     * F8 (M2) one-time migration: F7 remembered any metered network, which can be a customer's AP.
     * Keep only entries that are hotspots by BSSID alone; real tethers are re-learned on the next
     * connection (gateway rule).
     */
    fun migrateHotspotsOnce() {
        if (bool("hotspot_v2_migrated")) return
        hotspotBssids = com.ec.visits.app.core.HotspotFilter.migrateRemembered(hotspotBssids)
        putBool("hotspot_v2_migrated", true)
    }

    /** A visit that was still open when the service stopped (the app does not invent a close). */
    val openAtStopVisitId: String? get() = str("open_at_stop_visit_id")
    val openAtStopSiteName: String? get() = str("open_at_stop_site_name")
    val openAtStopMs: Long get() = lng("open_at_stop_ms", 0L)

    fun setOpenAtStop(visitId: String, siteName: String, atMs: Long) {
        prefs.edit()
            .putString("open_at_stop_visit_id", visitId)
            .putString("open_at_stop_site_name", siteName)
            .putLong("open_at_stop_ms", atMs)
            .apply()
    }

    fun clearOpenAtStop() {
        prefs.edit()
            .remove("open_at_stop_visit_id")
            .remove("open_at_stop_site_name")
            .remove("open_at_stop_ms")
            .apply()
    }

    fun permSeen(name: String): Boolean = bool("perm_seen_$name")
    fun setPermSeen(name: String, v: Boolean) = putBool("perm_seen_$name", v)
    fun revokedReported(name: String): Boolean = bool("perm_revoked_reported_$name")
    fun setRevokedReported(name: String, v: Boolean) = putBool("perm_revoked_reported_$name", v)

    /** Permission-walkthrough steps the rep chose "Not now" for. */
    val skippedSteps: Set<String>
        get() = HashSet(prefs.getStringSet("skipped_steps", null) ?: emptySet<String>())

    fun skipStep(key: String) {
        val s = HashSet(skippedSteps)
        s.add(key)
        prefs.edit().putStringSet("skipped_steps", s).apply()
    }

    fun clearSkippedSteps() {
        prefs.edit().remove("skipped_steps").apply()
    }
}
