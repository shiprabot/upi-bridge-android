package com.upibridge.app

import org.json.JSONObject
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Tiny shared HTTP helper for talking to the Cloudflare Worker. Used by the login screen,
 *  the main screen and the background service, so the request-building logic lives in one place. */
object Net {

    data class Result(val code: Int, val body: String)

    fun get(base: String, path: String, secret: String, timeoutMs: Int = 10000): Result =
        call("GET", base, path, secret, null, timeoutMs)

    fun postJson(base: String, path: String, secret: String, jsonBody: String, timeoutMs: Int = 10000): Result =
        call("POST", base, path, secret, jsonBody, timeoutMs)

    private fun call(method: String, base: String, path: String, secret: String, body: String?, timeoutMs: Int): Result {
        val url = URL(base.trimEnd('/') + path)
        val c = url.openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false
            c.setRequestProperty("x-proxy-secret", secret)
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "UpiBridgeAndroid/1.0")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                val out: OutputStream = c.outputStream
                out.write(body.toByteArray(Charsets.UTF_8))
                out.close()
            }
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return Result(code, text)
        } finally {
            c.disconnect()
        }
    }

    /** Best-effort error message out of one of our Worker's {"error":{"message":...}} bodies. */
    fun errorMessage(body: String, fallback: String): String = try {
        JSONObject(body).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() } ?: fallback
    } catch (e: Exception) {
        fallback
    }
}
