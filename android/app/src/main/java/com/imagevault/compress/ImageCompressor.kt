package com.imagevault.compress

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed class CompressResult {
    class Done(val format: OutputFormat, val bytes: Long) : CompressResult()
    class Skipped(val reason: String) : CompressResult()
}

/** The source image could not be decoded or encoded (corrupt file, out of memory, ...). */
class CompressionException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The source file no longer exists or cannot be opened. */
class MediaGoneException(message: String) : Exception(message)

/**
 * Decodes, downsizes to <= 2048 px, bakes in EXIF orientation and re-encodes as WebP (JPEG fallback),
 * searching the lowest quality that still meets the similarity threshold. Never touches the original.
 */
class ImageCompressor(private val context: Context) {

    fun compress(
        uri: Uri,
        originalSize: Long,
        dateTakenMillis: Long,
        outDir: File,
        baseName: String,
        metric: QualityMetric,
        threshold: Double,
    ): CompressResult {
        try {
            val (orientation, exifDate) = readExif(uri)

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openStream(uri).use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return CompressResult.Skipped("undecodable image")

            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = CompressionLogic.sampleSize(bounds.outWidth, bounds.outHeight)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = openStream(uri).use { BitmapFactory.decodeStream(it, null, decodeOptions) }
                ?: return CompressResult.Skipped("undecodable image")

            val reference = prepare(decoded, orientation)
            try {
                val refLuma = luma(reference)
                for (format in CompressionLogic.formatCandidates()) {
                    var encoded: ByteArray? = null
                    try {
                        encoded = encodeBest(reference, refLuma, format, metric, threshold)
                    } catch (e: Exception) {
                        Log.w(TAG, "encode failed for ${format.ext}: ${e.message}")
                    }
                    val bytes = encoded ?: continue
                    if (!CompressionLogic.shouldKeep(bytes.size.toLong(), originalSize)) continue

                    outDir.mkdirs()
                    val file = File(outDir, "$baseName.${format.ext}")
                    file.writeBytes(bytes)
                    writeMetadata(file, exifDate, dateTakenMillis)
                    val finalSize = file.length()
                    if (!CompressionLogic.shouldKeep(finalSize, originalSize)) {
                        file.delete()
                        continue
                    }
                    if (dateTakenMillis > 0) file.setLastModified(dateTakenMillis)
                    return CompressResult.Done(format, finalSize)
                }
                return CompressResult.Skipped("not smaller than original")
            } finally {
                if (!reference.isRecycled) reference.recycle()
            }
        } catch (e: FileNotFoundException) {
            throw MediaGoneException(e.message ?: "file not found")
        } catch (e: SecurityException) {
            throw MediaGoneException(e.message ?: "no access")
        } catch (e: OutOfMemoryError) {
            throw CompressionException("out of memory", e)
        } catch (e: java.io.IOException) {
            throw CompressionException(e.message ?: "I/O error", e)
        }
    }

    private fun openStream(uri: Uri) =
        context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException("cannot open $uri")

    private fun readExif(uri: Uri): Pair<Int, String?> = try {
        openStream(uri).use { stream ->
            val exif = ExifInterface(stream)
            val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            val date = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
            orientation to date
        }
    } catch (e: FileNotFoundException) {
        throw e
    } catch (e: Exception) {
        ExifInterface.ORIENTATION_NORMAL to null
    }

    /** Downscale (never upscale) and apply the EXIF orientation to the pixels. */
    private fun prepare(source: Bitmap, orientation: Int): Bitmap {
        var bitmap = source
        val (tw, th) = CompressionLogic.targetSize(bitmap.width, bitmap.height)
        if (tw != bitmap.width || th != bitmap.height) {
            val scaled = Bitmap.createScaledBitmap(bitmap, tw, th, true)
            if (scaled !== bitmap) bitmap.recycle()
            bitmap = scaled
        }
        val matrix = orientationMatrix(orientation)
        if (matrix != null) {
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap) bitmap.recycle()
            bitmap = rotated
        }
        return bitmap
    }

    private fun orientationMatrix(orientation: Int): Matrix? {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.postRotate(90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.postRotate(-90f)
                m.postScale(-1f, 1f)
            }
            else -> return null
        }
        return m
    }

    private fun luma(bitmap: Bitmap): IntArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xff
            val g = (p shr 8) and 0xff
            val b = p and 0xff
            pixels[i] = (r * 299 + g * 587 + b * 114) / 1000
        }
        return pixels
    }

    private fun encodeBest(
        reference: Bitmap,
        refLuma: IntArray,
        format: OutputFormat,
        metric: QualityMetric,
        threshold: Double,
    ): ByteArray {
        val source = if (format == OutputFormat.JPEG && reference.hasAlpha()) flatten(reference) else reference
        try {
            val selection = CompressionLogic.searchQuality(
                CompressionConfig.MIN_QUALITY,
                CompressionConfig.MAX_QUALITY,
                threshold,
                { quality ->
                    val bytes = encode(source, format, quality)
                    Candidate(quality, bytes.size.toLong(), bytes)
                },
                { candidate -> similarity(candidate.payload, refLuma, reference.width, reference.height, metric) },
            )
            return selection.candidate.payload
        } finally {
            if (source !== reference) source.recycle()
        }
    }

    private fun encode(bitmap: Bitmap, format: OutputFormat, quality: Int): ByteArray {
        val compressFormat = when (format) {
            OutputFormat.WEBP ->
                if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY
                else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
            OutputFormat.JPEG -> Bitmap.CompressFormat.JPEG
        }
        val out = ByteArrayOutputStream(256 * 1024)
        check(bitmap.compress(compressFormat, quality, out)) { "Bitmap.compress returned false" }
        return out.toByteArray()
    }

    private fun similarity(encoded: ByteArray, refLuma: IntArray, width: Int, height: Int, metric: QualityMetric): Double {
        val decoded = BitmapFactory.decodeByteArray(encoded, 0, encoded.size) ?: return 0.0
        try {
            if (decoded.width != width || decoded.height != height) return 0.0
            return metric.score(refLuma, luma(decoded), width, height)
        } finally {
            decoded.recycle()
        }
    }

    private fun flatten(bitmap: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(bitmap, 0f, 0f, null)
        return out
    }

    /** Orientation is already baked into the pixels, so it is reset to normal; the capture date is kept. */
    private fun writeMetadata(file: File, exifDate: String?, dateTakenMillis: Long) {
        try {
            val date = exifDate
                ?: if (dateTakenMillis > 0) {
                    SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(dateTakenMillis))
                } else {
                    null
                }
            val exif = ExifInterface(file.absolutePath)
            if (date != null) {
                exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, date)
                exif.setAttribute(ExifInterface.TAG_DATETIME, date)
            }
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            exif.saveAttributes()
        } catch (e: Exception) {
            Log.w(TAG, "could not write EXIF: ${e.message}")
        }
    }

    private companion object {
        const val TAG = "ImageCompressor"
    }
}
