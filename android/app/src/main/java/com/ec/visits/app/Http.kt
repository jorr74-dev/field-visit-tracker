package com.ec.visits.app

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Minimal HttpURLConnection wrapper. TLS only unless BuildConfig.ALLOW_CLEARTEXT. 20 s timeouts. */
object Http {
    const val TIMEOUT_MS = 20_000

    /** [code] is the HTTP status, -1 for a network error, -2 when the URL is refused locally. */
    class Result(val code: Int, val body: String?, val error: String?) {
        val ok: Boolean get() = code in 200..299
    }

    fun request(method: String, url: String, token: String?, jsonBody: String?): Result {
        if (!url.startsWith("https://", ignoreCase = true)) {
            val httpAllowed = BuildConfig.ALLOW_CLEARTEXT && url.startsWith("http://", ignoreCase = true)
            if (!httpAllowed) return Result(-2, null, "Only https:// server addresses are allowed.")
        }
        var conn: HttpURLConnection? = null
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            conn = c
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.requestMethod = method
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "ECVisits-Android/" + BuildConfig.VERSION_NAME)
            if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
            if (jsonBody != null) {
                val bytes = jsonBody.toByteArray(Charsets.UTF_8)
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            Result(code, text, null)
        } catch (e: IOException) {
            Result(-1, null, e.javaClass.simpleName)
        } catch (e: RuntimeException) {
            Result(-1, null, e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }
}
