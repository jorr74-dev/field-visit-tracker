package com.ec.visits.app

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.ec.visits.app.core.AppConfig
import com.ec.visits.app.core.ConfigParser
import com.ec.visits.engine.EngineState
import com.ec.visits.engine.EngineStateJson
import com.ec.visits.engine.Site
import com.ec.visits.engine.SiteJson
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Settings.Global.BOOT_COUNT, or null when the platform does not report it. */
internal fun currentBootCount(ctx: Context): Int? = try {
    val v = android.provider.Settings.Global.getInt(ctx.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
    if (v >= 0) v else null
} catch (e: RuntimeException) {
    null
}

/** Logging: debug only in debug builds; warnings never contain tokens, coordinates or BSSIDs. */
internal object L {
    private const val TAG = "ECVisits"

    fun d(msg: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, msg)
    }

    fun w(msg: String, t: Throwable? = null) {
        if (t != null) Log.w(TAG, msg + " (" + t.javaClass.simpleName + ")") else Log.w(TAG, msg)
    }
}

/** One shared background thread for small disk jobs (receivers, UI reads). */
object Background {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "ec-background") }

    fun run(block: () -> Unit) {
        executor.execute {
            try {
                block()
            } catch (e: Exception) {
                L.w("background task failed", e)
            }
        }
    }
}

/** Atomic app-private files. */
object FileStore {
    fun write(ctx: Context, name: String, text: String): Boolean {
        val f = AtomicFile(File(ctx.filesDir, name))
        var out: FileOutputStream? = null
        return try {
            val o = f.startWrite()
            out = o
            o.write(text.toByteArray(Charsets.UTF_8))
            f.finishWrite(o)
            true
        } catch (e: IOException) {
            val o = out
            if (o != null) f.failWrite(o)
            L.w("file write failed: $name", e)
            false
        }
    }

    fun read(ctx: Context, name: String): String? {
        val file = File(ctx.filesDir, name)
        val backup = File(ctx.filesDir, "$name.bak")
        if (!file.exists() && !backup.exists()) return null
        return try {
            String(AtomicFile(file).readFully(), Charsets.UTF_8)
        } catch (e: IOException) {
            L.w("file read failed: $name", e)
            null
        }
    }

    fun exists(ctx: Context, name: String): Boolean = File(ctx.filesDir, name).exists()
}

object SiteStore {
    const val FILE = "sites.json"

    fun load(ctx: Context): List<Site> {
        val text = FileStore.read(ctx, FILE) ?: return emptyList()
        return try {
            SiteJson.parseSites(text)
        } catch (e: RuntimeException) {
            L.w("stored sites unreadable", e)
            emptyList()
        }
    }

    fun save(ctx: Context, text: String): Boolean = FileStore.write(ctx, FILE, text)

    fun exists(ctx: Context): Boolean = FileStore.exists(ctx, FILE)

    /** F8: forget the site list (re-enrolment as a different rep). */
    fun delete(ctx: Context) {
        try {
            File(ctx.filesDir, FILE).delete()
            File(ctx.filesDir, "$FILE.bak").delete()
        } catch (e: SecurityException) {
            L.w("site list not deleted", e)
        }
    }
}

/**
 * Engine snapshot, stored in the outbox database (table engine_state) so it can be committed in
 * the same transaction as the events it produced. The pre-F1 file is read only as a fallback.
 */
object EngineStateStore {
    private const val LEGACY_FILE = "engine_state.json"

    fun encode(state: EngineState): String? = try {
        EngineStateJson.encode(state)
    } catch (e: RuntimeException) {
        L.w("engine state encode failed", e)
        null
    }

    /** Snapshot alone (periodic / shutdown); event-producing steps use Outbox.recordEngineEvents. */
    fun save(ctx: Context, state: EngineState): Boolean {
        val json = encode(state) ?: return false
        return try {
            Outbox.get(ctx).saveSnapshot(json)
            true
        } catch (e: RuntimeException) {
            L.w("engine state save failed", e)
            false
        }
    }

    fun load(ctx: Context): EngineState? {
        val fromDb = try {
            Outbox.get(ctx).loadSnapshot()
        } catch (e: RuntimeException) {
            L.w("engine state read failed", e)
            null
        }
        val text = fromDb ?: FileStore.read(ctx, LEGACY_FILE) ?: return null
        return try {
            EngineStateJson.decode(text)
        } catch (e: RuntimeException) {
            L.w("engine state unreadable; starting fresh", e)
            null
        }
    }
}

/** Current server config (cached parse of the stored JSON). */
object ConfigStore {
    @Volatile
    private var cache: Pair<String, AppConfig>? = null

    fun load(ctx: Context): AppConfig {
        val text = SecureStore.get(ctx).configJson ?: return AppConfig.DEFAULT
        val c = cache
        if (c != null && c.first == text) return c.second
        val parsed = ConfigParser.parse(text) ?: AppConfig.DEFAULT
        cache = Pair(text, parsed)
        return parsed
    }
}
