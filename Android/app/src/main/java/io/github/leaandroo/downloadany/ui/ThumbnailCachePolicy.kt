package io.github.leaandroo.downloadany.ui

import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure JVM policy helpers for memory-bounded thumbnail caching, downsampled bitmap decoding,
 * and memory-trim actions. Kept free of android.* imports so it is directly unit-testable on JVM.
 */
internal object ThumbnailCachePolicy {

    const val MIN_CACHE_SIZE_KB: Int = 4 * 1024 // 4 MB
    const val MAX_CACHE_SIZE_KB: Int = 20 * 1024 // 20 MB
    const val MEMORY_CACHE_DIVISOR: Long = 8L
    const val DEFAULT_BYTES_PER_PIXEL: Int = 4 // ARGB_8888

    const val DOWNLOAD_THUMBNAIL_MAX_WIDTH: Int = 240
    const val DOWNLOAD_THUMBNAIL_MAX_HEIGHT: Int = 160

    const val TRIM_PREVIEW_MAX_WIDTH: Int = 640
    const val TRIM_PREVIEW_MAX_HEIGHT: Int = 368

    // Mirror of android.content.ComponentCallbacks2.TRIM_MEMORY_* integer levels.
    const val TRIM_MEMORY_RUNNING_MODERATE: Int = 5
    const val TRIM_MEMORY_RUNNING_LOW: Int = 10
    const val TRIM_MEMORY_RUNNING_CRITICAL: Int = 15
    const val TRIM_MEMORY_UI_HIDDEN: Int = 20
    const val TRIM_MEMORY_BACKGROUND: Int = 40
    const val TRIM_MEMORY_MODERATE: Int = 60
    const val TRIM_MEMORY_COMPLETE: Int = 80

    enum class TrimAction {
        NONE,
        TRIM_HALF,
        EVICT_ALL,
    }

    /**
     * Computes the LruCache memory cap in kilobytes: 1/8 of [maxMemoryBytes],
     * clamped to [[MIN_CACHE_SIZE_KB], [MAX_CACHE_SIZE_KB]] (4 MB .. 20 MB).
     */
    fun calculateCacheMaxSizeKb(maxMemoryBytes: Long): Int {
        if (maxMemoryBytes <= 0L) return MIN_CACHE_SIZE_KB
        val eighthKb = (maxMemoryBytes / MEMORY_CACHE_DIVISOR) / 1024L
        return eighthKb
            .coerceIn(MIN_CACHE_SIZE_KB.toLong(), MAX_CACHE_SIZE_KB.toLong())
            .toInt()
    }

    /**
     * Estimates the in-memory footprint of an ImageBitmap in kilobytes (minimum 1 KB)
     * for use in LruCache.sizeOf.
     */
    fun estimateImageBitmapSizeKb(
        width: Int,
        height: Int,
        bytesPerPixel: Int = DEFAULT_BYTES_PER_PIXEL,
    ): Int {
        if (width <= 0 || height <= 0 || bytesPerPixel <= 0) return 1
        val pixels = width.toLong() * height.toLong()
        val maxSafePixels = (Long.MAX_VALUE - 1023L) / bytesPerPixel.toLong()
        if (pixels > maxSafePixels) return Int.MAX_VALUE
        val bytes = pixels * bytesPerPixel.toLong()
        val kb = (bytes + 1023L) / 1024L
        return kb.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * Calculates a power-of-two BitmapFactory.Options.inSampleSize (1, 2, 4, ...)
     * so decoded dimensions stay >= [reqWidth]x[reqHeight] while avoiding full-resolution decodes.
     * Returns 1 for invalid/non-positive inputs.
     */
    fun calculateInSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        reqWidth: Int,
        reqHeight: Int,
    ): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) {
            return 1
        }
        var inSampleSize = 1
        if (srcHeight > reqHeight || srcWidth > reqWidth) {
            val halfHeight = srcHeight / 2
            val halfWidth = srcWidth / 2
            while (
                inSampleSize <= Int.MAX_VALUE / 2 &&
                (halfHeight / inSampleSize) >= reqHeight &&
                (halfWidth / inSampleSize) >= reqWidth
            ) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    /**
     * Computes aspect-ratio-preserving destination dimensions that fit within
     * [maxWidth]x[maxHeight] without upscaling already small sources.
     */
    fun calculateScaledDimensions(
        srcWidth: Int,
        srcHeight: Int,
        maxWidth: Int,
        maxHeight: Int,
    ): Pair<Int, Int> {
        if (srcWidth <= 0 || srcHeight <= 0 || maxWidth <= 0 || maxHeight <= 0) {
            return 0 to 0
        }
        if (srcWidth <= maxWidth && srcHeight <= maxHeight) {
            return srcWidth to srcHeight
        }
        val scale = min(
            maxWidth.toDouble() / srcWidth.toDouble(),
            maxHeight.toDouble() / srcHeight.toDouble(),
        )
        val targetWidth = (srcWidth * scale).roundToInt().coerceIn(1, maxWidth)
        val targetHeight = (srcHeight * scale).roundToInt().coerceIn(1, maxHeight)
        return targetWidth to targetHeight
    }

    /**
     * Maps a ComponentCallbacks2.onTrimMemory level to a cache eviction policy.
     */
    fun trimActionForMemoryLevel(level: Int): TrimAction = when {
        level >= TRIM_MEMORY_MODERATE ||
            level == TRIM_MEMORY_UI_HIDDEN ||
            level == TRIM_MEMORY_RUNNING_CRITICAL -> TrimAction.EVICT_ALL
        level == TRIM_MEMORY_BACKGROUND ||
            level == TRIM_MEMORY_RUNNING_LOW -> TrimAction.TRIM_HALF
        else -> TrimAction.NONE
    }
}
