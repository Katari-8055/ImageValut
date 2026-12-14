package com.imagevault.net

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** The Worker (or B2) answered with a non-2xx status. Network failures are plain [IOException]s. */
class ApiException(val code: Int, message: String) : Exception("HTTP $code: $message")

data class Registration(val deviceId: String, val token: String)

data class PresignResult(val exists: Boolean, val key: String, val url: String?)

/** Blocking client; call from Dispatchers.IO. Talks only to the Worker and to the presigned URL. */
class ApiClient(private val baseUrl: String) {

    fun register(): Registration {
        val json = request("POST", "/register", null, JSONObject())
        return Registration(json.getString("deviceId"), json.getString("token"))
    }

    fun presign(token: String, sha256: String, ext: String, size: Long, contentType: String): PresignResult {
        val body = JSONObject()
            .put("sha256", sha256)
            .put("ext", ext)
            .put("size", size)
            .put("contentType", contentType)
        val json = request("POST", "/presign", token, body)
        val exists = json.optBoolean("exists", false)
        val key = json.getString("key")
        val url = if (exists) null else json.getString("url")
        return PresignResult(exists, key, url)
    }

    /** PUTs the file to the presigned B2 URL. */
    fun upload(url: String, file: File, contentType: String) {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "PUT"
            conn.doOutput = true
            conn.connectTimeout = 20_000
            conn.readTimeout = 120_000
            conn.setFixedLengthStreamingMode(file.length())
            conn.setRequestProperty("Content-Type", contentType)
            file.inputStream().use { input ->
                conn.outputStream.use { output -> input.copyTo(output, 64 * 1024) }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val text = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw ApiException(code, text.take(200))
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Asks the Worker to verify the object exists; returns its size in bytes. */
    fun complete(token: String, key: String): Long {
        val json = request("POST", "/complete", token, JSONObject().put("key", key))
        return json.optLong("size", 0L)
    }

    /** Deletes all remote objects for this device; loops until the Worker reports completion. */
    fun deleteAllRemote(token: String): Int {
        var total = 0
        repeat(MAX_DELETE_ROUNDS) {
            val json = request("DELETE", "/data", token, null)
            total += json.optInt("deleted", 0)
            if (json.optBoolean("done", false)) return total
        }
        throw IOException("Remote deletion did not finish; try again")
    }

    private fun request(method: String, path: String, token: String?, body: JSONObject?): JSONObject {
        val conn = URL(baseUrl + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("Accept", "application/json")
            if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw ApiException(code, text.take(200))
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private companion object {
        const val MAX_DELETE_ROUNDS = 2000
    }
}
