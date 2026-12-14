package com.imagevault.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Home-screen pictures. They are not in the app or in git: scripts/deploy.sh publishes them with the
 * Worker, and the app downloads them once (content-hashed names, so nothing is fetched twice).
 */
class ImageStore(context: Context) {
    private val dir = File(context.filesDir, "ui").apply { mkdirs() }
    private val manifestFile = File(dir, MANIFEST)

    /** Pictures already on the phone, in manifest order. Safe to call offline. */
    fun cached(): List<File> {
        val names = try {
            parse(manifestFile.readText())
        } catch (e: Exception) {
            emptyList()
        }
        return names.map { File(dir, it) }.filter { it.exists() }
    }

    /** Downloads the manifest and any missing pictures (blocking). */
    fun refresh(baseUrl: String) {
        val manifest = httpGet("$baseUrl/ui/$MANIFEST").toString(Charsets.UTF_8)
        val names = parse(manifest)
        for (name in names) {
            val target = File(dir, name)
            if (target.exists()) continue
            val temp = File(dir, "$name.part")
            temp.writeBytes(httpGet("$baseUrl/ui/$name"))
            if (!temp.renameTo(target)) temp.delete()
        }
        manifestFile.writeText(manifest)
        dir.listFiles()?.forEach { f ->
            if (f.name != MANIFEST && f.name !in names) f.delete()
        }
    }

    private fun parse(text: String): List<String> {
        val array = JSONObject(text).getJSONArray("files")
        val names = ArrayList<String>()
        for (i in 0 until array.length()) {
            val name = array.getString(i)
            if (NAME.matches(name)) names.add(name) // also blocks path traversal
        }
        return names
    }

    private fun httpGet(url: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            val code = conn.responseCode
            if (code !in 200..299) throw java.io.IOException("HTTP $code for $url")
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val MANIFEST = "manifest.json"
        private val NAME = Regex("^[0-9a-f]{12}\\.(jpg|png|webp)$")

        /** Decodes a downsampled copy so a large picture never costs more memory than the screen needs. */
        fun decodeSampled(file: File, maxEdge: Int): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            return BitmapFactory.decodeFile(file.path, options)
        }
    }
}
