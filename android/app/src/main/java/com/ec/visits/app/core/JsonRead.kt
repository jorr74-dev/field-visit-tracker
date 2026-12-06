package com.ec.visits.app.core

import com.ec.visits.engine.Json
import com.ec.visits.engine.JsonNumber

/**
 * Typed readers over the engine's [Json.parse] tree. The engine's own accessors (jNum, jStr, ...)
 * are `internal` to the engine module, so the app has its own. No Android imports.
 */
object JsonRead {

    fun parse(text: String?): Any? {
        if (text == null) return null
        return try {
            Json.parse(text)
        } catch (e: RuntimeException) {
            null
        }
    }

    fun parseObject(text: String?): Map<*, *>? = parse(text) as? Map<*, *>

    fun double(m: Map<*, *>, key: String): Double? {
        val n = m[key] as? JsonNumber ?: return null
        val d = n.raw.toDoubleOrNull() ?: return null
        return if (d.isNaN() || d.isInfinite()) null else d
    }

    fun long(m: Map<*, *>, key: String): Long? {
        val n = m[key] as? JsonNumber ?: return null
        n.raw.toLongOrNull()?.let { return it }
        val d = double(m, key) ?: return null
        return d.toLong()
    }

    fun int(m: Map<*, *>, key: String): Int? {
        val v = long(m, key) ?: return null
        if (v < Int.MIN_VALUE.toLong() || v > Int.MAX_VALUE.toLong()) return null
        return v.toInt()
    }

    fun string(m: Map<*, *>, key: String): String? = m[key] as? String

    fun bool(m: Map<*, *>, key: String): Boolean? = m[key] as? Boolean

    fun obj(m: Map<*, *>, key: String): Map<*, *>? = m[key] as? Map<*, *>

    fun list(m: Map<*, *>, key: String): List<*>? = m[key] as? List<*>
}
