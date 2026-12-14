package com.imagevault.compress

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompressionLogicTest {

    private val big = 2L * 1024 * 1024

    @Test
    fun skipsSmallFiles() {
        assertEquals("under 150 KB", CompressionLogic.skipReason("a.jpg", "DCIM/Camera/", "image/jpeg", 100 * 1024))
        assertNull(CompressionLogic.skipReason("a.jpg", "DCIM/Camera/", "image/jpeg", 150L * 1024))
    }

    @Test
    fun skipsScreenshots() {
        assertEquals("screenshot", CompressionLogic.skipReason("Screenshot_2024.png", "DCIM/", "image/png", big))
        assertEquals("screenshot", CompressionLogic.skipReason("IMG_1.png", "Pictures/Screenshots/", "image/png", big))
        assertNull(CompressionLogic.skipReason("IMG_1.jpg", "DCIM/Camera/", "image/jpeg", big))
    }

    @Test
    fun skipsNonImagesAndUnsupportedTypes() {
        assertEquals("not an image", CompressionLogic.skipReason("a.mp4", null, "video/mp4", big))
        assertEquals("not an image", CompressionLogic.skipReason("a", null, null, big))
        assertEquals("unsupported type", CompressionLogic.skipReason("a.gif", null, "image/gif", big))
    }

    @Test
    fun targetSizeNeverUpscales() {
        assertEquals(1000 to 800, CompressionLogic.targetSize(1000, 800))
        assertEquals(2048 to 2048, CompressionLogic.targetSize(2048, 2048))
    }

    @Test
    fun targetSizeScalesLongEdgeToMax() {
        assertEquals(2048 to 1536, CompressionLogic.targetSize(4096, 3072))
        assertEquals(1536 to 2048, CompressionLogic.targetSize(3072, 4096))
    }

    @Test
    fun sampleSizeKeepsLongEdgeAtLeastMax() {
        assertEquals(1, CompressionLogic.sampleSize(1500, 1000))
        assertEquals(1, CompressionLogic.sampleSize(3000, 2000))
        assertEquals(2, CompressionLogic.sampleSize(4096, 3072))
        assertEquals(4, CompressionLogic.sampleSize(8192, 6144))
    }

    @Test
    fun webpFormatNameDependsOnApiLevel() {
        assertEquals("WEBP", CompressionLogic.webpCompressFormatName(26))
        assertEquals("WEBP", CompressionLogic.webpCompressFormatName(29))
        assertEquals("WEBP_LOSSY", CompressionLogic.webpCompressFormatName(30))
        assertEquals("WEBP_LOSSY", CompressionLogic.webpCompressFormatName(35))
    }

    @Test
    fun webpIsPreferredAndJpegIsFallback() {
        assertEquals(listOf(OutputFormat.WEBP, OutputFormat.JPEG), CompressionLogic.formatCandidates())
    }

    @Test
    fun keepsOnlyStrictlySmallerResults() {
        assertTrue(CompressionLogic.shouldKeep(900, 1000))
        assertFalse(CompressionLogic.shouldKeep(1000, 1000))
        assertFalse(CompressionLogic.shouldKeep(1200, 1000))
        assertFalse(CompressionLogic.shouldKeep(0, 1000))
    }

    private fun encode(q: Int) = Candidate(q, q * 1000L, q)

    @Test
    fun searchFindsLowestPassingQuality() {
        val sel = CompressionLogic.searchQuality(60, 85, 0.70, this::encode) { it.quality / 100.0 }
        assertTrue(sel.meetsThreshold)
        assertEquals(70, sel.candidate.quality)
    }

    @Test
    fun searchReturnsMinimumWhenEverythingPasses() {
        val sel = CompressionLogic.searchQuality(60, 85, 0.10, this::encode) { it.quality / 100.0 }
        assertTrue(sel.meetsThreshold)
        assertEquals(60, sel.candidate.quality)
    }

    @Test
    fun searchFallsBackToHighestQualityWhenNothingPasses() {
        val sel = CompressionLogic.searchQuality(60, 85, 0.99, this::encode) { it.quality / 100.0 }
        assertFalse(sel.meetsThreshold)
        assertEquals(85, sel.candidate.quality)
    }

    @Test
    fun searchEncodesEachQualityAtMostOnceAndStaysLogarithmic() {
        val seen = HashSet<Int>()
        val sel = CompressionLogic.searchQuality(
            60, 85, 0.99,
            { q -> assertTrue("encoded $q twice", seen.add(q)); encode(q) },
            { it.quality / 100.0 },
        )
        assertTrue(sel.evaluations <= 5)
    }

    @Test
    fun ssimOfIdenticalImagesIsOne() {
        val img = IntArray(32 * 32) { (it * 7) % 256 }
        assertEquals(1.0, ImageMetrics.ssim(img, img.copyOf(), 32, 32), 1e-9)
    }

    @Test
    fun ssimDropsForDifferentImages() {
        val a = IntArray(32 * 32) { (it * 7) % 256 }
        val b = IntArray(32 * 32) { 255 - ((it * 13) % 256) }
        assertTrue(ImageMetrics.ssim(a, b, 32, 32) < 0.5)
    }

    @Test
    fun ssimHandlesImagesSmallerThanWindow() {
        val a = IntArray(4 * 4) { it * 10 }
        assertEquals(1.0, ImageMetrics.ssim(a, a.copyOf(), 4, 4), 1e-9)
    }

    @Test
    fun psnrIdenticalIsCappedAndNoisyIsLower() {
        val a = IntArray(100) { 100 }
        assertEquals(100.0, ImageMetrics.psnr(a, a.copyOf()), 0.0)
        val b = IntArray(100) { 110 }
        // MSE = 100 -> 10*log10(65025/100) ~= 28.13 dB
        assertEquals(28.13, ImageMetrics.psnr(a, b), 0.01)
    }

    @Test
    fun metricScoreDispatches() {
        val img = IntArray(16 * 16) { it % 256 }
        assertEquals(1.0, QualityMetric.SSIM.score(img, img.copyOf(), 16, 16), 1e-9)
        assertEquals(100.0, QualityMetric.PSNR.score(img, img.copyOf(), 16, 16), 0.0)
        assertNotNull(QualityMetric.valueOf("SSIM"))
    }
}
