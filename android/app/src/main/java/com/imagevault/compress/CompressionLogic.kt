package com.imagevault.compress

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt

/** Pure (no Android imports) so it can be unit-tested on the JVM. */
object CompressionConfig {
    const val MAX_LONG_EDGE = 2048
    const val MIN_QUALITY = 60
    const val MAX_QUALITY = 85
}

enum class OutputFormat(val ext: String, val mime: String) {
    WEBP("webp", "image/webp"),
    JPEG("jpg", "image/jpeg");

    companion object {
        fun fromExt(ext: String): OutputFormat = entries.firstOrNull { it.ext == ext } ?: JPEG
    }
}

enum class QualityMetric(
    val label: String,
    val defaultThreshold: Double,
    val minThreshold: Double,
    val maxThreshold: Double,
) {
    SSIM("SSIM", 0.95, 0.90, 0.99),
    PSNR("PSNR (dB)", 38.0, 30.0, 45.0);

    fun score(reference: IntArray, candidate: IntArray, width: Int, height: Int): Double =
        when (this) {
            SSIM -> ImageMetrics.ssim(reference, candidate, width, height)
            PSNR -> ImageMetrics.psnr(reference, candidate)
        }
}

class Candidate<T>(val quality: Int, val sizeBytes: Long, val payload: T)

class Selection<T>(
    val candidate: Candidate<T>,
    /** False when even the highest quality missed the threshold; the highest quality is then used. */
    val meetsThreshold: Boolean,
    val evaluations: Int,
)

object CompressionLogic {

    /** Everything MediaStore reports as an image is backed up; only non-images are ignored. */
    fun skipReason(mimeType: String?): String? =
        if (mimeType?.lowercase()?.startsWith("image/") == true) null else "not an image"

    private val EXT_BY_MIME = mapOf(
        "image/jpeg" to "jpg",
        "image/jpg" to "jpg",
        "image/png" to "png",
        "image/webp" to "webp",
        "image/gif" to "gif",
        "image/heic" to "heic",
        "image/heif" to "heif",
        "image/avif" to "avif",
        "image/bmp" to "bmp",
        "image/tiff" to "tif",
        "image/x-adobe-dng" to "dng",
    )

    private val MIME_BY_EXT = mapOf(
        "jpg" to "image/jpeg",
        "png" to "image/png",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "avif" to "image/avif",
        "bmp" to "image/bmp",
        "tif" to "image/tiff",
        "dng" to "image/x-adobe-dng",
    )

    /** Extension used when an original is uploaded unchanged. Must be one the Worker accepts. */
    fun originalExt(mimeType: String?): String = EXT_BY_MIME[mimeType?.lowercase()] ?: "bin"

    fun mimeForExt(ext: String): String = MIME_BY_EXT[ext] ?: "application/octet-stream"

    /** Scales so the long edge is at most [maxEdge]; never upscales. */
    fun targetSize(width: Int, height: Int, maxEdge: Int = CompressionConfig.MAX_LONG_EDGE): Pair<Int, Int> {
        val longEdge = max(width, height)
        if (longEdge <= maxEdge || longEdge <= 0) return width to height
        val scale = maxEdge.toDouble() / longEdge
        return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
    }

    /** Largest power-of-two sample size that still leaves the decoded long edge >= [maxEdge]. */
    fun sampleSize(width: Int, height: Int, maxEdge: Int = CompressionConfig.MAX_LONG_EDGE): Int {
        val longEdge = max(width, height)
        var sample = 1
        while (longEdge / (sample * 2) >= maxEdge) sample *= 2
        return sample
    }

    /** WebP first (smallest), JPEG as the fallback. */
    fun formatCandidates(): List<OutputFormat> = listOf(OutputFormat.WEBP, OutputFormat.JPEG)

    /** Name of the Bitmap.CompressFormat constant to use for WebP on this API level. */
    fun webpCompressFormatName(sdkInt: Int): String = if (sdkInt >= 30) "WEBP_LOSSY" else "WEBP"

    /** A result is only kept when it is strictly smaller than the original. */
    fun shouldKeep(compressedBytes: Long, originalBytes: Long): Boolean =
        compressedBytes in 1 until originalBytes

    /**
     * Binary search for the lowest quality in [minQuality, maxQuality] whose similarity
     * to the reference is at least [threshold]. File size shrinks as quality drops, so the
     * lowest passing quality is the smallest acceptable result.
     */
    fun <T> searchQuality(
        minQuality: Int,
        maxQuality: Int,
        threshold: Double,
        encode: (Int) -> Candidate<T>,
        similarity: (Candidate<T>) -> Double,
    ): Selection<T> {
        require(minQuality <= maxQuality) { "minQuality must be <= maxQuality" }
        val memo = HashMap<Int, Candidate<T>>()
        fun encoded(q: Int): Candidate<T> = memo.getOrPut(q) { encode(q) }

        var lo = minQuality
        var hi = maxQuality
        var best: Candidate<T>? = null
        var evaluations = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val candidate = encoded(mid)
            evaluations++
            if (similarity(candidate) >= threshold) {
                best = candidate
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        return if (best != null) {
            Selection(best, true, evaluations)
        } else {
            Selection(encoded(maxQuality), false, evaluations)
        }
    }
}

object ImageMetrics {
    private const val C1 = 6.5025 // (0.01 * 255)^2
    private const val C2 = 58.5225 // (0.03 * 255)^2
    private const val WINDOW = 8

    /** Mean SSIM over non-overlapping 8x8 windows of two luma (0..255) images. */
    fun ssim(a: IntArray, b: IntArray, width: Int, height: Int): Double {
        require(width > 0 && height > 0) { "empty image" }
        require(a.size >= width * height && b.size >= width * height) { "buffer too small" }
        if (width < WINDOW || height < WINDOW) return window(a, b, width, 0, 0, width, height)
        var sum = 0.0
        var count = 0
        var y = 0
        while (y + WINDOW <= height) {
            var x = 0
            while (x + WINDOW <= width) {
                sum += window(a, b, width, x, y, WINDOW, WINDOW)
                count++
                x += WINDOW
            }
            y += WINDOW
        }
        return sum / count
    }

    private fun window(a: IntArray, b: IntArray, stride: Int, x0: Int, y0: Int, w: Int, h: Int): Double {
        val n = (w * h).toDouble()
        var sumA = 0.0
        var sumB = 0.0
        for (y in y0 until y0 + h) {
            val row = y * stride
            for (x in x0 until x0 + w) {
                sumA += a[row + x]
                sumB += b[row + x]
            }
        }
        val meanA = sumA / n
        val meanB = sumB / n
        var varA = 0.0
        var varB = 0.0
        var cov = 0.0
        for (y in y0 until y0 + h) {
            val row = y * stride
            for (x in x0 until x0 + w) {
                val da = a[row + x] - meanA
                val db = b[row + x] - meanB
                varA += da * da
                varB += db * db
                cov += da * db
            }
        }
        varA /= n
        varB /= n
        cov /= n
        return ((2 * meanA * meanB + C1) * (2 * cov + C2)) /
            ((meanA * meanA + meanB * meanB + C1) * (varA + varB + C2))
    }

    /** PSNR in dB on luma values, capped at 100 for identical images. */
    fun psnr(a: IntArray, b: IntArray): Double {
        require(a.size == b.size && a.isNotEmpty()) { "size mismatch" }
        var sum = 0.0
        for (i in a.indices) {
            val d = (a[i] - b[i]).toDouble()
            sum += d * d
        }
        val mse = sum / a.size
        if (mse == 0.0) return 100.0
        return minOf(100.0, 10.0 * log10(255.0 * 255.0 / mse))
    }
}
