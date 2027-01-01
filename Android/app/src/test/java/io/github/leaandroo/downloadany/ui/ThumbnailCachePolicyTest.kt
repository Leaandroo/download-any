package io.github.leaandroo.downloadany.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbnailCachePolicyTest {

    @Test
    fun calculateCacheMaxSizeKbClampsLowRamToMinimum() {
        val lowRamBytes = 16L * 1024L * 1024L // 16 MB -> 1/8 is 2 MB
        assertEquals(
            ThumbnailCachePolicy.MIN_CACHE_SIZE_KB,
            ThumbnailCachePolicy.calculateCacheMaxSizeKb(lowRamBytes),
        )
        assertEquals(
            ThumbnailCachePolicy.MIN_CACHE_SIZE_KB,
            ThumbnailCachePolicy.calculateCacheMaxSizeKb(0L),
        )
        assertEquals(
            ThumbnailCachePolicy.MIN_CACHE_SIZE_KB,
            ThumbnailCachePolicy.calculateCacheMaxSizeKb(-1024L),
        )
    }

    @Test
    fun calculateCacheMaxSizeKbUsesOneEighthForTypicalHeaps() {
        val heap64Mb = 64L * 1024L * 1024L
        val heap128Mb = 128L * 1024L * 1024L

        assertEquals(8 * 1024, ThumbnailCachePolicy.calculateCacheMaxSizeKb(heap64Mb))
        assertEquals(16 * 1024, ThumbnailCachePolicy.calculateCacheMaxSizeKb(heap128Mb))
    }

    @Test
    fun calculateCacheMaxSizeKbCapsLargeHeapAtMaximum() {
        val heap256Mb = 256L * 1024L * 1024L
        val heap512Mb = 512L * 1024L * 1024L

        assertEquals(
            ThumbnailCachePolicy.MAX_CACHE_SIZE_KB,
            ThumbnailCachePolicy.calculateCacheMaxSizeKb(heap256Mb),
        )
        assertEquals(
            ThumbnailCachePolicy.MAX_CACHE_SIZE_KB,
            ThumbnailCachePolicy.calculateCacheMaxSizeKb(heap512Mb),
        )
        assertEquals(
            ThumbnailCachePolicy.MAX_CACHE_SIZE_KB,
            ThumbnailCachePolicy.calculateCacheMaxSizeKb(Long.MAX_VALUE),
        )
    }

    @Test
    fun estimateImageBitmapSizeKbAccountsForResolutionAndEnforcesMinimumOneKb() {
        // 240 * 160 * 4 bytes = 153,600 bytes = 150 KB exact
        val thumbKb = ThumbnailCachePolicy.estimateImageBitmapSizeKb(240, 160)
        assertEquals(150, thumbKb)

        // 3000 * 3000 * 4 bytes = 36,000,000 bytes -> ceil(35,156.25) = 35,157 KB
        val coverArtKb = ThumbnailCachePolicy.estimateImageBitmapSizeKb(3000, 3000)
        assertEquals(35_157, coverArtKb)
        assertTrue(coverArtKb > thumbKb * 200)

        // RGB_565 (2 bytes/px): 240 * 160 * 2 = 76,800 bytes = 75 KB
        assertEquals(75, ThumbnailCachePolicy.estimateImageBitmapSizeKb(240, 160, bytesPerPixel = 2))

        // Tiny and invalid dimensions always return at least 1 KB for LruCache.sizeOf safety
        assertEquals(1, ThumbnailCachePolicy.estimateImageBitmapSizeKb(1, 1))
        assertEquals(1, ThumbnailCachePolicy.estimateImageBitmapSizeKb(0, 100))
        assertEquals(1, ThumbnailCachePolicy.estimateImageBitmapSizeKb(-50, 100))
        assertEquals(1, ThumbnailCachePolicy.estimateImageBitmapSizeKb(100, 100, bytesPerPixel = 0))
    }

    @Test
    fun calculateInSampleSizeComputesPowerOfTwoForLargeMedia() {
        // 4K (3840x2160) -> 240x160: half=1920x1080 -> /8 = 240x135 (stops at 8)
        assertEquals(8, ThumbnailCachePolicy.calculateInSampleSize(3840, 2160, 240, 160))

        // 3000x3000 embedded album art -> 240x160: half=1500x1500 -> /4=375 >= 240, /8=187 < 240 -> 8
        assertEquals(8, ThumbnailCachePolicy.calculateInSampleSize(3000, 3000, 240, 160))

        // 1080p (1920x1080) -> 240x160: half=960x540 -> /4=240x135 (stops at 4)
        assertEquals(4, ThumbnailCachePolicy.calculateInSampleSize(1920, 1080, 240, 160))
    }

    @Test
    fun calculateInSampleSizeReturnsOneForSmallOrInvalidDimensions() {
        assertEquals(1, ThumbnailCachePolicy.calculateInSampleSize(240, 160, 240, 160))
        assertEquals(1, ThumbnailCachePolicy.calculateInSampleSize(120, 80, 240, 160))
        assertEquals(1, ThumbnailCachePolicy.calculateInSampleSize(300, 200, 240, 160))

        // Invalid dimensions must not crash or divide by zero
        assertEquals(1, ThumbnailCachePolicy.calculateInSampleSize(0, 1080, 240, 160))
        assertEquals(1, ThumbnailCachePolicy.calculateInSampleSize(1920, -1, 240, 160))
        assertEquals(1, ThumbnailCachePolicy.calculateInSampleSize(1920, 1080, 0, 160))
        assertEquals(1, ThumbnailCachePolicy.calculateInSampleSize(1920, 1080, 240, -10))
    }

    @Test
    fun calculateScaledDimensionsPreservesAspectRatioWithoutUpscaling() {
        // Landscape 16:9
        assertEquals(240 to 135, ThumbnailCachePolicy.calculateScaledDimensions(1920, 1080, 240, 160))

        // Portrait 9:16
        assertEquals(90 to 160, ThumbnailCachePolicy.calculateScaledDimensions(1080, 1920, 240, 160))

        // Square cover art
        assertEquals(160 to 160, ThumbnailCachePolicy.calculateScaledDimensions(3000, 3000, 240, 160))

        // 4K video for trim preview dialog
        assertEquals(
            640 to 360,
            ThumbnailCachePolicy.calculateScaledDimensions(
                3840,
                2160,
                ThumbnailCachePolicy.TRIM_PREVIEW_MAX_WIDTH,
                ThumbnailCachePolicy.TRIM_PREVIEW_MAX_HEIGHT,
            ),
        )

        // Already small image is not upscaled
        assertEquals(120 to 80, ThumbnailCachePolicy.calculateScaledDimensions(120, 80, 240, 160))
        assertEquals(240 to 160, ThumbnailCachePolicy.calculateScaledDimensions(240, 160, 240, 160))

        // Extreme aspect ratio never collapses below 1 px
        assertEquals(240 to 1, ThumbnailCachePolicy.calculateScaledDimensions(4000, 10, 240, 160))

        // Invalid dimensions return 0x0 safely
        assertEquals(0 to 0, ThumbnailCachePolicy.calculateScaledDimensions(0, 100, 240, 160))
        assertEquals(0 to 0, ThumbnailCachePolicy.calculateScaledDimensions(100, 100, 0, 160))
    }

    @Test
    fun trimActionForMemoryLevelHandlesAllTrimLevels() {
        assertEquals(
            ThumbnailCachePolicy.TrimAction.EVICT_ALL,
            ThumbnailCachePolicy.trimActionForMemoryLevel(ThumbnailCachePolicy.TRIM_MEMORY_UI_HIDDEN),
        )
        assertEquals(
            ThumbnailCachePolicy.TrimAction.EVICT_ALL,
            ThumbnailCachePolicy.trimActionForMemoryLevel(ThumbnailCachePolicy.TRIM_MEMORY_MODERATE),
        )
        assertEquals(
            ThumbnailCachePolicy.TrimAction.EVICT_ALL,
            ThumbnailCachePolicy.trimActionForMemoryLevel(ThumbnailCachePolicy.TRIM_MEMORY_COMPLETE),
        )
        assertEquals(
            ThumbnailCachePolicy.TrimAction.EVICT_ALL,
            ThumbnailCachePolicy.trimActionForMemoryLevel(ThumbnailCachePolicy.TRIM_MEMORY_RUNNING_CRITICAL),
        )
        assertEquals(
            ThumbnailCachePolicy.TrimAction.TRIM_HALF,
            ThumbnailCachePolicy.trimActionForMemoryLevel(ThumbnailCachePolicy.TRIM_MEMORY_RUNNING_LOW),
        )
        assertEquals(
            ThumbnailCachePolicy.TrimAction.TRIM_HALF,
            ThumbnailCachePolicy.trimActionForMemoryLevel(ThumbnailCachePolicy.TRIM_MEMORY_BACKGROUND),
        )
        assertEquals(
            ThumbnailCachePolicy.TrimAction.NONE,
            ThumbnailCachePolicy.trimActionForMemoryLevel(ThumbnailCachePolicy.TRIM_MEMORY_RUNNING_MODERATE),
        )
        assertEquals(
            ThumbnailCachePolicy.TrimAction.NONE,
            ThumbnailCachePolicy.trimActionForMemoryLevel(0),
        )
    }
}
