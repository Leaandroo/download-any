package io.github.leaandroo.downloadany.stickers

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import io.github.leaandroo.downloadany.core.DownloadHistoryStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor

data class ConvertedStickerFiles(
    val webpFile: File,
    val opusFile: File?,
    val durationSeconds: Int,
    val fps: Int,
    val internalSizePx: Int,
    val webpQuality: Int,
)

object StickerConverter {

    const val MAX_WEBP_BYTES = 490_000L
    const val MAX_AUDIO_BYTES = 950_000L
    const val MAX_DURATION_SECONDS = 10
    const val TRIM_THRESHOLD_MS = 10_500L

    internal const val MAX_EFFECTIVE_DURATION_SECONDS = 9.8f
    internal const val MIN_EFFECTIVE_DURATION_SECONDS = 0.5f
    internal const val MIN_ANIMATED_FRAMES = AnimatedWebpValidator.MIN_FRAME_COUNT
    internal const val WEBP_COMPRESSION_LEVEL = 6
    internal const val MAX_SPEED_UP_FACTOR = 4.0f
    internal const val MAX_SPEED_UP_SOURCE_DURATION_SECONDS = 40f
    internal const val QUALITY_SEARCH_MAX_PROBES = 4
    internal const val QUALITY_SEARCH_MIN_STEP = 5

    private const val MAX_TRIM_STEM_LENGTH = 120
    private const val MAX_EXTENSION_LENGTH = 8
    private const val DEFAULT_TRIM_STEM_FALLBACK = "video"
    private const val DEFAULT_EXTENSION_FALLBACK = "mp4"
    private val FORBIDDEN_FILENAME_CHARS = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
    private val CONSECUTIVE_DOTS_REGEX = Regex("\\.{2,}")

    private const val MAX_GIF_PROBE_BYTES = 64L * 1024L * 1024L

    private inline fun probeDurationMsWith(configure: (MediaMetadataRetriever) -> Unit): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            configure(retriever)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceAtLeast(0L)
                ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    internal fun parseGifDurationMs(bytes: ByteArray): Long =
        ByteArrayInputStream(bytes).use { parseGifDurationMs(it) }

    /**
     * Parses a GIF87a/GIF89a byte stream to compute the total animation duration in milliseconds.
     * Returns `0L` for non-GIF inputs, corrupt streams, or single-frame static GIFs.
     * Delay clamping mirrors FFmpeg's `gifdec.c` (`delay == 0 -> 100ms`, `min_delay == 20ms`)
     * so trimmed windows match FFmpeg's output duration.
     */
    internal fun parseGifDurationMs(input: InputStream): Long {
        var bytesRead = 0L
        fun readByte(): Int {
            if (bytesRead >= MAX_GIF_PROBE_BYTES) return -1
            val b = input.read()
            if (b >= 0) bytesRead++
            return b
        }

        fun readFully(buf: ByteArray, count: Int = buf.size): Boolean {
            var offset = 0
            while (offset < count) {
                if (bytesRead >= MAX_GIF_PROBE_BYTES) return false
                val remaining = minOf(
                    (count - offset).toLong(),
                    MAX_GIF_PROBE_BYTES - bytesRead,
                ).toInt()
                if (remaining <= 0) return false
                val n = input.read(buf, offset, remaining)
                if (n <= 0) return false
                bytesRead += n
                offset += n
            }
            return true
        }

        fun skipBytesExact(count: Int): Boolean {
            var remaining = count
            val scratch = ByteArray(minOf(count.coerceAtLeast(1), 4096))
            while (remaining > 0) {
                val chunk = minOf(remaining, scratch.size)
                if (!readFully(scratch, chunk)) return false
                remaining -= chunk
            }
            return true
        }

        fun skipSubBlocks(): Boolean {
            while (true) {
                val blockSize = readByte()
                if (blockSize < 0) return false
                if (blockSize == 0) return true
                if (!skipBytesExact(blockSize)) return false
            }
        }

        val header = ByteArray(6)
        if (!readFully(header)) return 0L
        val isGif87a = header[0] == 'G'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == '8'.code.toByte() &&
            (header[4] == '7'.code.toByte() || header[4] == '9'.code.toByte()) &&
            header[5] == 'a'.code.toByte()
        if (!isGif87a) return 0L

        val lsd = ByteArray(7)
        if (!readFully(lsd)) return 0L
        val lsdPacked = lsd[4].toInt() and 0xFF
        if ((lsdPacked and 0x80) != 0) {
            val gctEntries = 1 shl ((lsdPacked and 0x07) + 1)
            if (!skipBytesExact(gctEntries * 3)) return 0L
        }

        var totalDurationMs = 0L
        var frameCount = 0
        var pendingDelayMs: Long? = null

        while (true) {
            when (val introducer = readByte()) {
                -1, 0x3B -> break // EOF or GIF Trailer
                0x00 -> continue // Padding byte
                0x21 -> { // Extension block
                    val label = readByte()
                    if (label < 0) break
                    if (label == 0xF9) { // Graphic Control Extension
                        val blockSize = readByte()
                        if (blockSize == 4) {
                            val gce = ByteArray(4)
                            if (!readFully(gce)) break
                            val delayCs = (gce[1].toInt() and 0xFF) or ((gce[2].toInt() and 0xFF) shl 8)
                            pendingDelayMs = if (delayCs == 0) 100L else maxOf(delayCs, 2) * 10L
                            if (!skipSubBlocks()) break
                        } else if (blockSize > 0) {
                            if (!skipBytesExact(blockSize) || !skipSubBlocks()) break
                        } else {
                            break
                        }
                    } else {
                        if (!skipSubBlocks()) break
                    }
                }
                0x2C -> { // Image Descriptor
                    val imgDesc = ByteArray(9)
                    if (!readFully(imgDesc)) break
                    frameCount += 1
                    totalDurationMs += (pendingDelayMs ?: 100L)
                    pendingDelayMs = null
                    val imgPacked = imgDesc[8].toInt() and 0xFF
                    if ((imgPacked and 0x80) != 0) {
                        val lctEntries = 1 shl ((imgPacked and 0x07) + 1)
                        if (!skipBytesExact(lctEntries * 3)) break
                    }
                    if (readByte() < 0) break // LZW minimum code size
                    if (!skipSubBlocks()) break
                }
                else -> break
            }
        }

        return if (frameCount >= 2) totalDurationMs else 0L
    }

    private fun probeGifDurationMs(file: File): Long {
        if (!file.isFile) return 0L
        return try {
            BufferedInputStream(file.inputStream()).use { parseGifDurationMs(it) }
        } catch (_: Exception) {
            0L
        }
    }

    private fun probeGifDurationMs(context: Context, uri: Uri): Long {
        return try {
            context.applicationContext.contentResolver.openInputStream(uri)?.use { stream ->
                BufferedInputStream(stream).use { parseGifDurationMs(it) }
            } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    fun probeDurationMs(file: File): Long {
        if (!file.isFile) return 0L
        val mediaMs = probeDurationMsWith { it.setDataSource(file.absolutePath) }
        if (mediaMs > 0L) return mediaMs
        return probeGifDurationMs(file)
    }

    fun probeDurationMs(context: Context, uri: Uri): Long {
        if (uri.scheme == "file") {
            val path = uri.path ?: return 0L
            return probeDurationMs(File(path))
        }
        val mediaMs = probeDurationMsWith { it.setDataSource(context, uri) }
        if (mediaMs > 0L) return mediaMs
        return probeGifDurationMs(context, uri)
    }

    private data class FfmpegEnvironment(
        val ffmpegBin: File,
        val extraLibDirs: List<String>,
    )

    private fun prepareFfmpegEnvironment(context: Context): Result<FfmpegEnvironment> {
        val appContext = context.applicationContext
        val ffmpegBin = File(appContext.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        val packagesRoot = File(appContext.noBackupFilesDir, "youtubedl-android/packages")
        val ffmpegLibDir = File(packagesRoot, "ffmpeg/usr/lib")
        val pythonLibDir = File(packagesRoot, "python/usr/lib")
        if (!pythonLibDir.isDirectory) {
            runCatching { YoutubeDL.getInstance().init(appContext) }
        }
        if (!ffmpegLibDir.isDirectory) {
            runCatching { FFmpeg.getInstance().init(appContext) }
        }
        if (!ffmpegBin.isFile) {
            return Result.failure(IOException("No se encontró el motor FFmpeg embebido."))
        }
        val extraLibDirs = buildList {
            add(ffmpegLibDir.absolutePath)
            add(pythonLibDir.absolutePath)
            packagesRoot.listFiles()?.forEach { pkgDir ->
                val usrLib = File(pkgDir, "usr/lib")
                if (usrLib.isDirectory) {
                    add(usrLib.absolutePath)
                }
            }
            add(appContext.applicationInfo.nativeLibraryDir)
        }.distinct()
        return Result.success(FfmpegEnvironment(ffmpegBin = ffmpegBin, extraLibDirs = extraLibDirs))
    }

    private suspend fun ensureNotCancelled(isCancelled: () -> Boolean) {
        currentCoroutineContext().ensureActive()
        if (Thread.currentThread().isInterrupted || isCancelled()) {
            throw CancellationException("Operación cancelada.")
        }
    }

    private suspend fun copyStreamCancellable(
        input: InputStream,
        destFile: File,
        isCancelled: () -> Boolean,
    ) {
        destFile.outputStream().use { output ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                ensureNotCancelled(isCancelled)
                val read = input.read(buffer)
                if (read == -1) break
                if (read > 0) {
                    output.write(buffer, 0, read)
                }
            }
        }
    }

    private suspend fun copyUriToTempFile(
        context: Context,
        sourceUri: Uri,
        destFile: File,
        isCancelled: () -> Boolean = { false },
    ): Result<File> {
        ensureNotCancelled(isCancelled)
        val copied = when (sourceUri.scheme) {
            "file" -> {
                val srcFile = sourceUri.path?.let { File(it) }
                if (srcFile != null && srcFile.isFile) {
                    srcFile.inputStream().use { input ->
                        copyStreamCancellable(input, destFile, isCancelled)
                    }
                    true
                } else {
                    false
                }
            }
            else -> {
                context.applicationContext.contentResolver.openInputStream(sourceUri)?.use { input ->
                    copyStreamCancellable(input, destFile, isCancelled)
                    true
                } ?: false
            }
        }
        return if (copied && destFile.isFile && destFile.length() > 0L) {
            Result.success(destFile)
        } else {
            Result.failure(IOException("No se pudo leer el archivo seleccionado."))
        }
    }

    internal data class WebpPreset(
        val fps: Int,
        val internalSize: Int,
        val minQuality: Int,
        val maxQuality: Int,
        val maxDurationSec: Int,
        val applySoftDenoise: Boolean = false,
    ) {
        val quality: Int
            get() = maxQuality
    }

    /**
     * Tiered compression presets ordered to lower FPS (24 -> 18 -> 15) before shrinking
     * resolution aggressively. Within each tier, binary search finds the highest `-q:v`
     * that fits under [MAX_WEBP_BYTES].
     */
    internal val presets = listOf(
        WebpPreset(fps = 24, internalSize = 512, minQuality = 45, maxQuality = 78, maxDurationSec = 10, applySoftDenoise = false),
        WebpPreset(fps = 18, internalSize = 512, minQuality = 38, maxQuality = 72, maxDurationSec = 10, applySoftDenoise = false),
        WebpPreset(fps = 15, internalSize = 512, minQuality = 30, maxQuality = 65, maxDurationSec = 10, applySoftDenoise = false),
        WebpPreset(fps = 15, internalSize = 384, minQuality = 28, maxQuality = 62, maxDurationSec = 10, applySoftDenoise = false),
        WebpPreset(fps = 15, internalSize = 320, minQuality = 24, maxQuality = 55, maxDurationSec = 10, applySoftDenoise = true),
        WebpPreset(fps = 12, internalSize = 256, minQuality = 20, maxQuality = 48, maxDurationSec = 10, applySoftDenoise = true),
        WebpPreset(fps = 12, internalSize = 224, minQuality = 16, maxQuality = 40, maxDurationSec = 8, applySoftDenoise = true),
        WebpPreset(fps = 10, internalSize = 192, minQuality = 12, maxQuality = 34, maxDurationSec = 6, applySoftDenoise = true),
    )

    internal data class SourceVideoGeometry(
        val width: Int,
        val height: Int,
        val hasAlphaSource: Boolean,
    ) {
        val isSquareOpaque: Boolean
            get() = width > 0 && height > 0 && width == height && !hasAlphaSource
    }

    internal sealed class QualityProbeOutcome<out T> {
        data class Fits<T>(val value: T) : QualityProbeOutcome<T>()
        data class TooLarge(val sizeBytes: Long = 0L) : QualityProbeOutcome<Nothing>()
        data class Failed(val detail: String = "") : QualityProbeOutcome<Nothing>()
        data class TimedOut(val message: String) : QualityProbeOutcome<Nothing>()
    }

    internal data class QualitySearchResult<T>(
        val bestQuality: Int?,
        val bestValue: T?,
        val timedOutMessage: String? = null,
        val lastError: String = "",
        val probesExecuted: Int = 0,
    )

    /**
     * Binary-searches `-q:v` inside `[minQuality, maxQuality]` to find the highest quality
     * that satisfies the size and validity constraints:
     * 1. Probes `maxQuality` first (fast-path when the clip compresses easily).
     * 2. Probes `minQuality` next (fast-fail to the next tier if even the lowest quality overflows).
     * 3. Binary-searches the upper midpoint while keeping the best valid result.
     */
    internal suspend fun <T> searchBestQualityInTier(
        minQuality: Int,
        maxQuality: Int,
        maxProbes: Int = QUALITY_SEARCH_MAX_PROBES,
        minStep: Int = QUALITY_SEARCH_MIN_STEP,
        probe: suspend (quality: Int) -> QualityProbeOutcome<T>,
    ): QualitySearchResult<T> {
        val clampedMin = minQuality.coerceIn(1, 100)
        val clampedMax = maxQuality.coerceIn(clampedMin, 100)
        val probeLimit = maxProbes.coerceAtLeast(1)
        val stepLimit = minStep.coerceAtLeast(1)

        var probes = 0
        var lastError = ""

        probes++
        when (val top = probe(clampedMax)) {
            is QualityProbeOutcome.Fits -> {
                return QualitySearchResult(
                    bestQuality = clampedMax,
                    bestValue = top.value,
                    probesExecuted = probes,
                )
            }
            is QualityProbeOutcome.TimedOut -> {
                return QualitySearchResult(
                    bestQuality = null,
                    bestValue = null,
                    timedOutMessage = top.message,
                    probesExecuted = probes,
                )
            }
            is QualityProbeOutcome.Failed -> {
                lastError = top.detail
            }
            is QualityProbeOutcome.TooLarge -> Unit
        }

        if (clampedMin == clampedMax || probes >= probeLimit) {
            return QualitySearchResult(
                bestQuality = null,
                bestValue = null,
                lastError = lastError,
                probesExecuted = probes,
            )
        }

        probes++
        var bestQuality: Int? = null
        var bestValue: T? = null
        when (val bottom = probe(clampedMin)) {
            is QualityProbeOutcome.Fits -> {
                bestQuality = clampedMin
                bestValue = bottom.value
            }
            is QualityProbeOutcome.TimedOut -> {
                return QualitySearchResult(
                    bestQuality = null,
                    bestValue = null,
                    timedOutMessage = bottom.message,
                    probesExecuted = probes,
                )
            }
            is QualityProbeOutcome.Failed -> {
                lastError = bottom.detail.ifBlank { lastError }
                return QualitySearchResult(
                    bestQuality = null,
                    bestValue = null,
                    lastError = lastError,
                    probesExecuted = probes,
                )
            }
            is QualityProbeOutcome.TooLarge -> {
                return QualitySearchResult(
                    bestQuality = null,
                    bestValue = null,
                    lastError = lastError,
                    probesExecuted = probes,
                )
            }
        }

        var low = clampedMin
        var high = clampedMax - 1
        while (probes < probeLimit && high - low >= stepLimit) {
            val mid = low + (high - low + 1) / 2
            if (mid <= low || mid >= clampedMax) break
            probes++
            when (val midOutcome = probe(mid)) {
                is QualityProbeOutcome.Fits -> {
                    bestQuality = mid
                    bestValue = midOutcome.value
                    low = mid
                }
                is QualityProbeOutcome.TooLarge -> {
                    high = mid - 1
                }
                is QualityProbeOutcome.Failed -> {
                    lastError = midOutcome.detail.ifBlank { lastError }
                    high = mid - 1
                }
                is QualityProbeOutcome.TimedOut -> {
                    return QualitySearchResult(
                        bestQuality = null,
                        bestValue = null,
                        timedOutMessage = midOutcome.message,
                        probesExecuted = probes,
                    )
                }
            }
        }

        return QualitySearchResult(
            bestQuality = bestQuality,
            bestValue = bestValue,
            lastError = lastError,
            probesExecuted = probes,
        )
    }

    internal fun isOpaqueVideoSource(mimeType: String?, fileName: String): Boolean {
        val normalizedMime = mimeType?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (normalizedMime.isNotEmpty()) {
            return when {
                normalizedMime.startsWith("image/") -> false
                normalizedMime.contains("webm") -> false
                normalizedMime.contains("quicktime") -> false
                normalizedMime == "video/mp4" ||
                    normalizedMime == "video/avc" ||
                    normalizedMime == "video/hevc" ||
                    normalizedMime == "video/mp4v-es" ||
                    normalizedMime == "video/3gpp" ||
                    normalizedMime == "video/3gpp2" -> true
                else -> false
            }
        }
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext == "mp4" || ext == "m4v" || ext == "3gp" || ext == "3g2"
    }

    internal fun isSquareOpaqueVideo(
        width: Int,
        height: Int,
        mimeType: String?,
        fileName: String,
    ): Boolean = width > 0 && height > 0 && width == height && isOpaqueVideoSource(mimeType, fileName)

    private fun probeSourceVideoGeometry(file: File): SourceVideoGeometry {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val rawWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val rawHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            val mimeType = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
            val (width, height) = if (rotation == 90 || rotation == 270) {
                rawHeight to rawWidth
            } else {
                rawWidth to rawHeight
            }
            val opaque = isOpaqueVideoSource(mimeType, file.name)
            SourceVideoGeometry(
                width = width,
                height = height,
                hasAlphaSource = !opaque,
            )
        } catch (_: Exception) {
            SourceVideoGeometry(width = 0, height = 0, hasAlphaSource = true)
        } finally {
            runCatching { retriever.release() }
        }
    }

    internal fun computeSpeedUpFactor(
        selectedDurationSeconds: Float,
        targetDurationSeconds: Float = MAX_EFFECTIVE_DURATION_SECONDS,
    ): Float {
        if (!selectedDurationSeconds.isFinite() || !targetDurationSeconds.isFinite()) return 1.0f
        if (targetDurationSeconds <= 0f || selectedDurationSeconds <= targetDurationSeconds + 0.05f) {
            return 1.0f
        }
        return (selectedDurationSeconds / targetDurationSeconds).coerceIn(1.0f, MAX_SPEED_UP_FACTOR)
    }

    internal fun buildAtempoFilterChain(speedFactor: Float): String? {
        if (!speedFactor.isFinite() || speedFactor <= 1.01f) return null
        var remaining = speedFactor.coerceIn(1.01f, MAX_SPEED_UP_FACTOR)
        val stages = mutableListOf<String>()
        while (remaining > 2.0f + 0.0001f) {
            stages.add("atempo=2.0")
            remaining /= 2.0f
        }
        stages.add(String.format(Locale.US, "atempo=%.4f", remaining.coerceIn(0.5f, 2.0f)))
        return stages.joinToString(",")
    }

    internal fun buildStickerVideoFilter(
        internalSize: Int,
        fps: Int,
        isSquareOpaque: Boolean,
        hasAlphaSource: Boolean = !isSquareOpaque,
        applySoftDenoise: Boolean = false,
        speedFactor: Float = 1.0f,
    ): String {
        val safeInternal = internalSize.coerceIn(64, 512)
        val safeFps = fps.coerceAtLeast(1)
        val stages = mutableListOf<String>()

        if (isSquareOpaque) {
            stages.add("format=yuv420p")
        } else if (!hasAlphaSource) {
            stages.add("format=yuv420p")
        } else {
            stages.add("format=rgba")
        }

        if (speedFactor.isFinite() && speedFactor > 1.01f) {
            val clamped = speedFactor.coerceIn(1.01f, MAX_SPEED_UP_FACTOR)
            stages.add(String.format(Locale.US, "setpts=PTS/%.4f", clamped))
        }

        if (isSquareOpaque) {
            if (safeInternal < 512) {
                stages.add("scale=$safeInternal:$safeInternal:flags=lanczos")
                stages.add("scale=512:512:flags=lanczos")
            } else {
                stages.add("scale=512:512:flags=lanczos")
            }
        } else {
            if (safeInternal < 512) {
                stages.add("scale=$safeInternal:$safeInternal:force_original_aspect_ratio=decrease:flags=lanczos")
                stages.add("scale=512:512:force_original_aspect_ratio=decrease:flags=lanczos")
            } else {
                stages.add("scale=512:512:force_original_aspect_ratio=decrease:flags=lanczos")
            }
        }

        if (applySoftDenoise && !hasAlphaSource) {
            stages.add("hqdn3d=1.5:1.5:3:3")
        }

        if (!isSquareOpaque) {
            if (!hasAlphaSource) {
                stages.add("format=rgba")
            }
            stages.add("pad=512:512:(ow-iw)/2:(oh-ih)/2:color=0x00000000")
        }

        stages.add("fps=$safeFps")
        return stages.joinToString(",")
    }

    internal fun buildStickerVideoArgs(
        ffmpegPath: String,
        inputPath: String,
        outputPath: String,
        startArg: String?,
        inputDurationArg: String?,
        outputDurationArg: String,
        maxFrames: Int,
        videoFilter: String,
        quality: Int,
    ): List<String> = buildList {
        add(ffmpegPath)
        add("-y")
        if (startArg != null) {
            add("-ss")
            add(startArg)
        }
        if (inputDurationArg != null) {
            add("-t")
            add(inputDurationArg)
        }
        add("-i")
        add(inputPath)
        add("-t")
        add(outputDurationArg)
        add("-frames:v")
        add(maxFrames.toString())
        add("-an")
        add("-vf")
        add(videoFilter)
        add("-c:v")
        add("libwebp_anim")
        add("-loop")
        add("0")
        add("-vsync")
        add("0")
        add("-preset")
        add("default")
        add("-compression_level")
        add(WEBP_COMPRESSION_LEVEL.toString())
        add("-q:v")
        add(quality.coerceIn(1, 100).toString())
        add(outputPath)
    }

    internal fun buildStickerAudioArgs(
        ffmpegPath: String,
        inputPath: String,
        outputPath: String,
        startArg: String?,
        inputDurationArg: String?,
        outputDurationArg: String,
        atempoFilter: String?,
    ): List<String> = buildList {
        add(ffmpegPath)
        add("-y")
        if (startArg != null) {
            add("-ss")
            add(startArg)
        }
        if (inputDurationArg != null) {
            add("-t")
            add(inputDurationArg)
        }
        add("-i")
        add(inputPath)
        if (!atempoFilter.isNullOrBlank()) {
            add("-af")
            add(atempoFilter)
        }
        add("-t")
        add(outputDurationArg)
        add("-vn")
        add("-ac")
        add("1")
        add("-ar")
        add("48000")
        add("-c:a")
        add("libopus")
        add("-b:a")
        add("32k")
        add("-f")
        add("ogg")
        add(outputPath)
    }

    private data class AcceptedStickerAttempt(
        val effectiveDurationSeconds: Float,
        val speedFactor: Float,
        val sourceWindowSeconds: Float,
        val preset: WebpPreset,
        val chosenQuality: Int,
        val webpInfo: AnimatedWebpInfo,
    )

    internal sealed class StickerWebpEvaluation {
        data class Valid(val info: AnimatedWebpInfo) : StickerWebpEvaluation()
        data class TooLarge(val sizeBytes: Long) : StickerWebpEvaluation()
        data class Rejected(
            val reason: AnimatedWebpRejectionReason,
            val detail: String,
        ) : StickerWebpEvaluation()
    }

    internal fun computeEffectiveDurationSeconds(
        requestedDurationSeconds: Float,
        presetMaxDurationSeconds: Int,
    ): Float {
        val safeRequested = if (requestedDurationSeconds.isFinite()) {
            requestedDurationSeconds
        } else {
            MAX_EFFECTIVE_DURATION_SECONDS
        }
        val presetCap = minOf(
            presetMaxDurationSeconds.coerceAtLeast(1).toFloat(),
            MAX_EFFECTIVE_DURATION_SECONDS,
        )
        return safeRequested.coerceIn(
            minOf(MIN_EFFECTIVE_DURATION_SECONDS, presetCap),
            presetCap,
        )
    }

    internal fun maxFrameDurationMsForFps(fps: Int): Long {
        val safeFps = fps.coerceAtLeast(1).toLong()
        return (1_000L + safeFps - 1L) / safeFps
    }

    internal fun computeMaxVideoFrames(
        effectiveDurationSeconds: Float,
        fps: Int,
    ): Int {
        val safeFps = fps.coerceAtLeast(1)
        val safeDuration = if (effectiveDurationSeconds.isFinite()) {
            effectiveDurationSeconds.coerceIn(
                MIN_EFFECTIVE_DURATION_SECONDS,
                MAX_EFFECTIVE_DURATION_SECONDS,
            )
        } else {
            MAX_EFFECTIVE_DURATION_SECONDS
        }
        val maxFrameMs = maxFrameDurationMsForFps(safeFps)
        val whatsappHardCapFrames = (AnimatedWebpValidator.MAX_DURATION_MS / maxFrameMs)
            .toInt()
            .coerceAtLeast(MIN_ANIMATED_FRAMES)
        val requestedFrames = floor(safeDuration.toDouble() * safeFps.toDouble()).toInt()
        return minOf(requestedFrames, whatsappHardCapFrames).coerceAtLeast(MIN_ANIMATED_FRAMES)
    }

    internal fun validateOrPromoteStickerWebp(
        webpFile: File,
        maxBytes: Long = MAX_WEBP_BYTES,
    ): StickerWebpEvaluation {
        val effectiveLimit = minOf(maxBytes.coerceAtLeast(1L), AnimatedWebpValidator.WHATSAPP_MAX_FILE_BYTES)
        if (!webpFile.isFile) {
            return StickerWebpEvaluation.Rejected(
                reason = AnimatedWebpRejectionReason.FILE_MISSING_OR_EMPTY,
                detail = "El archivo del sticker no existe.",
            )
        }
        val initialLength = webpFile.length()
        if (initialLength <= 0L) {
            return StickerWebpEvaluation.Rejected(
                reason = AnimatedWebpRejectionReason.FILE_MISSING_OR_EMPTY,
                detail = "El archivo del sticker está vacío.",
            )
        }
        if (initialLength > effectiveLimit) {
            return StickerWebpEvaluation.TooLarge(initialLength)
        }

        return when (val firstCheck = AnimatedWebpValidator.validate(webpFile, maxFileSizeBytes = effectiveLimit)) {
            is AnimatedWebpValidationResult.Valid -> {
                StickerWebpEvaluation.Valid(firstCheck.info)
            }

            is AnimatedWebpValidationResult.Invalid -> {
                when (firstCheck.reason) {
                    AnimatedWebpRejectionReason.FILE_TOO_LARGE -> {
                        StickerWebpEvaluation.TooLarge(firstCheck.fileSizeBytes)
                    }

                    AnimatedWebpRejectionReason.NOT_ANIMATED,
                    AnimatedWebpRejectionReason.MISSING_ANIM_CHUNK,
                    AnimatedWebpRejectionReason.TOO_FEW_FRAMES -> {
                        val rawBytes = runCatching { webpFile.readBytes() }.getOrNull()
                            ?: return StickerWebpEvaluation.Rejected(
                                reason = firstCheck.reason,
                                detail = firstCheck.message,
                            )
                        when (
                            val promoted = AnimatedWebpValidator.promoteSingleFrameToAnimatedWebp(
                                bytes = rawBytes,
                                maxOutputBytes = effectiveLimit,
                            )
                        ) {
                            is SingleFramePromotionResult.Promoted -> {
                                val written = runCatching {
                                    webpFile.writeBytes(promoted.bytes)
                                    true
                                }.getOrDefault(false)
                                if (!written) {
                                    return StickerWebpEvaluation.Rejected(
                                        reason = AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                                        detail = "No se pudo guardar el sticker animado convertido.",
                                    )
                                }
                                when (
                                    val recheck = AnimatedWebpValidator.validate(
                                        webpFile,
                                        maxFileSizeBytes = effectiveLimit,
                                    )
                                ) {
                                    is AnimatedWebpValidationResult.Valid -> {
                                        StickerWebpEvaluation.Valid(recheck.info)
                                    }

                                    is AnimatedWebpValidationResult.Invalid -> {
                                        StickerWebpEvaluation.Rejected(
                                            reason = recheck.reason,
                                            detail = recheck.message,
                                        )
                                    }
                                }
                            }

                            is SingleFramePromotionResult.TooLarge -> {
                                StickerWebpEvaluation.TooLarge(promoted.estimatedSizeBytes)
                            }

                            is SingleFramePromotionResult.Unsupported -> {
                                StickerWebpEvaluation.Rejected(
                                    reason = firstCheck.reason,
                                    detail = promoted.reason,
                                )
                            }
                        }
                    }

                    else -> {
                        StickerWebpEvaluation.Rejected(
                            reason = firstCheck.reason,
                            detail = firstCheck.message,
                        )
                    }
                }
            }
        }
    }

    suspend fun convertFromUri(
        context: Context,
        sourceUri: Uri,
        workDir: File,
        startSeconds: Float = 0f,
        requestedDurationSeconds: Float = MAX_DURATION_SECONDS.toFloat(),
        speedUpToFit: Boolean = false,
        isCancelled: () -> Boolean = { false },
        onLog: (String) -> Unit = {},
    ): Result<ConvertedStickerFiles> {
        ensureNotCancelled(isCancelled)
        if (!workDir.exists() && !workDir.mkdirs()) {
            return Result.failure(IOException("No se pudo crear la carpeta temporal de stickers."))
        }
        val tempInput = File(workDir, "src_${UUID.randomUUID()}.media")
        return try {
            copyUriToTempFile(context, sourceUri, tempInput, isCancelled).getOrElse { err ->
                return Result.failure(err)
            }
            ensureNotCancelled(isCancelled)
            convertFile(
                context = context,
                inputFile = tempInput,
                workDir = workDir,
                startSeconds = startSeconds,
                requestedDurationSeconds = requestedDurationSeconds,
                speedUpToFit = speedUpToFit,
                isCancelled = isCancelled,
                onLog = onLog,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("Operación cancelada.").apply { initCause(ie) }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { tempInput.delete() }
        }
    }

    suspend fun convertFile(
        context: Context,
        inputFile: File,
        workDir: File,
        startSeconds: Float = 0f,
        requestedDurationSeconds: Float = MAX_DURATION_SECONDS.toFloat(),
        speedUpToFit: Boolean = false,
        isCancelled: () -> Boolean = { false },
        onLog: (String) -> Unit = {},
    ): Result<ConvertedStickerFiles> {
        ensureNotCancelled(isCancelled)
        if (!inputFile.isFile || inputFile.length() == 0L) {
            return Result.failure(IOException("El archivo de origen no existe o está vacío."))
        }
        if (!workDir.exists() && !workDir.mkdirs()) {
            return Result.failure(IOException("No se pudo crear la carpeta temporal de stickers."))
        }

        val (ffmpegBin, extraLibDirs) = prepareFfmpegEnvironment(context).getOrElse { err ->
            return Result.failure(err)
        }
        ensureNotCancelled(isCancelled)

        val geometry = probeSourceVideoGeometry(inputFile)
        val safeStart = startSeconds.coerceAtLeast(0f)
        val startArg = if (safeStart > 0.05f) {
            String.format(Locale.US, "%.2f", safeStart)
        } else {
            null
        }
        val outWebp = File(workDir, "sticker_${UUID.randomUUID()}.webp")
        val candidateWebp = File(workDir, "sticker_probe_${UUID.randomUUID()}.webp")
        val bestTierWebp = File(workDir, "sticker_best_${UUID.randomUUID()}.webp")
        var outOpus: File? = null

        return try {
            var accepted: AcceptedStickerAttempt? = null
            var lastError = ""

            for ((tierIndex, preset) in presets.withIndex()) {
                ensureNotCancelled(isCancelled)
                runCatching { candidateWebp.delete() }
                runCatching { bestTierWebp.delete() }

                val effectiveDur = computeEffectiveDurationSeconds(
                    requestedDurationSeconds = if (speedUpToFit) {
                        MAX_EFFECTIVE_DURATION_SECONDS
                    } else {
                        requestedDurationSeconds
                    },
                    presetMaxDurationSeconds = preset.maxDurationSec,
                )
                val sourceWindowSec = if (speedUpToFit && requestedDurationSeconds > effectiveDur + 0.05f) {
                    requestedDurationSeconds.coerceIn(
                        effectiveDur,
                        MAX_SPEED_UP_SOURCE_DURATION_SECONDS,
                    )
                } else {
                    effectiveDur
                }
                val speedFactor = if (speedUpToFit) {
                    computeSpeedUpFactor(sourceWindowSec, effectiveDur)
                } else {
                    1.0f
                }
                val maxFrames = computeMaxVideoFrames(
                    effectiveDurationSeconds = effectiveDur,
                    fps = preset.fps,
                )
                val durArg = String.format(Locale.US, "%.2f", effectiveDur)
                val inputDurArg = if (speedFactor > 1.01f) {
                    String.format(Locale.US, "%.2f", sourceWindowSec)
                } else {
                    null
                }
                val vf = buildStickerVideoFilter(
                    internalSize = preset.internalSize,
                    fps = preset.fps,
                    isSquareOpaque = geometry.isSquareOpaque,
                    hasAlphaSource = geometry.hasAlphaSource,
                    applySoftDenoise = preset.applySoftDenoise,
                    speedFactor = speedFactor,
                )

                val speedSuffix = if (speedFactor > 1.01f) {
                    String.format(Locale.US, " · %.1fx", speedFactor)
                } else {
                    ""
                }
                onLog(
                    "Optimizando sticker (${tierIndex + 1}/${presets.size} · " +
                        "${preset.fps} fps, ${preset.internalSize}px, " +
                        "${String.format(Locale.US, "%.1f", effectiveDur)}s$speedSuffix)...",
                )

                val searchResult = searchBestQualityInTier(
                    minQuality = preset.minQuality,
                    maxQuality = preset.maxQuality,
                ) { quality ->
                    ensureNotCancelled(isCancelled)
                    runCatching { candidateWebp.delete() }
                    val args = buildStickerVideoArgs(
                        ffmpegPath = ffmpegBin.absolutePath,
                        inputPath = inputFile.absolutePath,
                        outputPath = candidateWebp.absolutePath,
                        startArg = startArg,
                        inputDurationArg = inputDurArg,
                        outputDurationArg = durArg,
                        maxFrames = maxFrames,
                        videoFilter = vf,
                        quality = quality,
                    )
                    val runResult = runFfmpeg(
                        command = args,
                        libraryDirs = extraLibDirs,
                        isCancelled = isCancelled,
                    )
                    if (runResult.timedOut) {
                        runCatching { candidateWebp.delete() }
                        return@searchBestQualityInTier QualityProbeOutcome.TimedOut(
                            CancellableProcessRunner.TIMEOUT_ERROR_MESSAGE,
                        )
                    }
                    ensureNotCancelled(isCancelled)
                    if (runResult.exitCode != 0 || !candidateWebp.isFile || candidateWebp.length() == 0L) {
                        runCatching { candidateWebp.delete() }
                        return@searchBestQualityInTier QualityProbeOutcome.Failed(
                            runResult.output.takeLast(400),
                        )
                    }
                    when (val evaluation = validateOrPromoteStickerWebp(candidateWebp, MAX_WEBP_BYTES)) {
                        is StickerWebpEvaluation.Valid -> {
                            runCatching { bestTierWebp.delete() }
                            if (!candidateWebp.renameTo(bestTierWebp)) {
                                candidateWebp.copyTo(bestTierWebp, overwrite = true)
                                runCatching { candidateWebp.delete() }
                            }
                            QualityProbeOutcome.Fits(evaluation.info)
                        }
                        is StickerWebpEvaluation.TooLarge -> {
                            runCatching { candidateWebp.delete() }
                            QualityProbeOutcome.TooLarge(evaluation.sizeBytes)
                        }
                        is StickerWebpEvaluation.Rejected -> {
                            runCatching { candidateWebp.delete() }
                            QualityProbeOutcome.Failed(evaluation.detail)
                        }
                    }
                }

                if (searchResult.timedOutMessage != null) {
                    runCatching { candidateWebp.delete() }
                    runCatching { bestTierWebp.delete() }
                    runCatching { outWebp.delete() }
                    return Result.failure(IOException(searchResult.timedOutMessage))
                }
                if (searchResult.lastError.isNotBlank()) {
                    lastError = searchResult.lastError
                }

                val bestQ = searchResult.bestQuality
                val bestInfo = searchResult.bestValue
                if (bestQ != null && bestInfo != null && bestTierWebp.isFile) {
                    runCatching { outWebp.delete() }
                    if (!bestTierWebp.renameTo(outWebp)) {
                        bestTierWebp.copyTo(outWebp, overwrite = true)
                        runCatching { bestTierWebp.delete() }
                    }
                    accepted = AcceptedStickerAttempt(
                        effectiveDurationSeconds = effectiveDur,
                        speedFactor = speedFactor,
                        sourceWindowSeconds = sourceWindowSec,
                        preset = preset,
                        chosenQuality = bestQ,
                        webpInfo = bestInfo,
                    )
                    onLog(
                        "Sticker optimizado: ${preset.fps} fps, ${preset.internalSize}px, q=$bestQ " +
                            "(${bestInfo.fileSizeBytes / 1024} KB · ${searchResult.probesExecuted} pruebas).",
                    )
                    break
                } else {
                    onLog(
                        "Nivel ${tierIndex + 1} superó ${MAX_WEBP_BYTES / 1024} KB, ajustando parámetros para WhatsApp...",
                    )
                }
            }

            runCatching { candidateWebp.delete() }
            runCatching { bestTierWebp.delete() }

            val finalAccepted = accepted ?: run {
                runCatching { outWebp.delete() }
                val message = if (lastError.isNotBlank()) {
                    "No se pudo generar un sticker animado válido para WhatsApp ($lastError)."
                } else {
                    "No se pudo comprimir el sticker por debajo de 500 KB para WhatsApp."
                }
                return Result.failure(IOException(message))
            }

            val validatedInfo = when (
                val finalValidation = AnimatedWebpValidator.validate(
                    file = outWebp,
                    maxFileSizeBytes = MAX_WEBP_BYTES,
                )
            ) {
                is AnimatedWebpValidationResult.Valid -> finalValidation.info
                is AnimatedWebpValidationResult.Invalid -> {
                    runCatching { outWebp.delete() }
                    return Result.failure(
                        IOException("No se pudo validar el sticker animado para WhatsApp: ${finalValidation.message}"),
                    )
                }
            }

            val chosenPreset = finalAccepted.preset
            val audioDuration = minOf(
                finalAccepted.effectiveDurationSeconds,
                (validatedInfo.totalDurationMs / 1000f).coerceAtLeast(MIN_EFFECTIVE_DURATION_SECONDS),
            )
            val audioInputDurArg = if (finalAccepted.speedFactor > 1.01f) {
                String.format(Locale.US, "%.2f", finalAccepted.sourceWindowSeconds)
            } else {
                null
            }
            val atempoFilter = buildAtempoFilterChain(finalAccepted.speedFactor)

            ensureNotCancelled(isCancelled)

            // Extract mono Ogg Opus audio matching the sticker window (optional if video has no sound).
            val opusTarget = File(workDir, "sound_${UUID.randomUUID()}.opus")
            outOpus = opusTarget
            val chosenDurArg = String.format(Locale.US, "%.2f", audioDuration)
            onLog("Extrayendo audio en formato Opus (${String.format(Locale.US, "%.1f", audioDuration)}s)...")
            val audioArgs = buildStickerAudioArgs(
                ffmpegPath = ffmpegBin.absolutePath,
                inputPath = inputFile.absolutePath,
                outputPath = opusTarget.absolutePath,
                startArg = startArg,
                inputDurationArg = audioInputDurArg,
                outputDurationArg = chosenDurArg,
                atempoFilter = atempoFilter,
            )
            val audioResult = runFfmpeg(
                command = audioArgs,
                libraryDirs = extraLibDirs,
                isCancelled = isCancelled,
            )
            if (audioResult.timedOut) {
                runCatching { outWebp.delete() }
                runCatching { opusTarget.delete() }
                return Result.failure(IOException(CancellableProcessRunner.TIMEOUT_ERROR_MESSAGE))
            }
            ensureNotCancelled(isCancelled)

            val validOpus = if (
                audioResult.exitCode == 0 &&
                opusTarget.isFile &&
                opusTarget.length() in 200L..MAX_AUDIO_BYTES
            ) {
                opusTarget
            } else {
                runCatching { opusTarget.delete() }
                null
            }

            Result.success(
                ConvertedStickerFiles(
                    webpFile = outWebp,
                    opusFile = validOpus,
                    durationSeconds = ceil(validatedInfo.totalDurationMs / 1000.0)
                        .toInt()
                        .coerceIn(1, MAX_DURATION_SECONDS),
                    fps = chosenPreset.fps,
                    internalSizePx = chosenPreset.internalSize,
                    webpQuality = finalAccepted.chosenQuality,
                ),
            )
        } catch (ce: CancellationException) {
            runCatching { candidateWebp.delete() }
            runCatching { bestTierWebp.delete() }
            runCatching { outWebp.delete() }
            runCatching { outOpus?.delete() }
            throw ce
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            runCatching { candidateWebp.delete() }
            runCatching { bestTierWebp.delete() }
            runCatching { outWebp.delete() }
            runCatching { outOpus?.delete() }
            throw CancellationException("Operación cancelada.").apply { initCause(ie) }
        } catch (e: Exception) {
            runCatching { candidateWebp.delete() }
            runCatching { bestTierWebp.delete() }
            runCatching { outWebp.delete() }
            runCatching { outOpus?.delete() }
            Result.failure(e)
        }
    }

    /**
     * Converts a short video (such as a Twitter/X `tweet_video` MP4) into a palette-optimized
     * looping GIF using the bundled cancellable FFmpeg runner.
     */
    suspend fun convertVideoToGif(
        context: Context,
        inputFile: File,
        outputFile: File,
        isCancelled: () -> Boolean = { false },
    ): Result<File> {
        ensureNotCancelled(isCancelled)
        if (!inputFile.isFile || inputFile.length() == 0L) {
            return Result.failure(IOException("El archivo de origen no existe o está vacío."))
        }
        val (ffmpegBin, extraLibDirs) = prepareFfmpegEnvironment(context).getOrElse { err ->
            return Result.failure(err)
        }
        val gifArgs = listOf(
            ffmpegBin.absolutePath,
            "-y",
            "-i", inputFile.absolutePath,
            "-vf", "split[s0][s1];[s0]palettegen[p];[s1][p]paletteuse",
            "-loop", "0",
            outputFile.absolutePath,
        )
        return try {
            val res = runFfmpeg(gifArgs, extraLibDirs, isCancelled = isCancelled)
            if (res.timedOut) {
                runCatching { outputFile.delete() }
                return Result.failure(IOException(CancellableProcessRunner.TIMEOUT_ERROR_MESSAGE))
            }
            ensureNotCancelled(isCancelled)
            if (res.exitCode != 0 || !outputFile.isFile || outputFile.length() == 0L) {
                runCatching { outputFile.delete() }
                return Result.failure(IOException("No se pudo convertir el video a GIF."))
            }
            Result.success(outputFile)
        } catch (ce: CancellationException) {
            runCatching { outputFile.delete() }
            throw ce
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            runCatching { outputFile.delete() }
            throw CancellationException("Operación cancelada.").apply { initCause(ie) }
        } catch (e: Exception) {
            runCatching { outputFile.delete() }
            Result.failure(e)
        }
    }

    /**
     * Trims a video or GIF from `sourceUri` to `[startSeconds, startSeconds + durationSeconds]`
     * and writes the trimmed file into `workDir`.
     */
    suspend fun trimVideoFromUri(
        context: Context,
        sourceUri: Uri,
        originalFileName: String,
        workDir: File,
        startSeconds: Float,
        durationSeconds: Float,
        customOutputName: String? = null,
        isCancelled: () -> Boolean = { false },
        onLog: (String) -> Unit = {},
    ): Result<File> {
        ensureNotCancelled(isCancelled)
        if (!workDir.exists() && !workDir.mkdirs()) {
            return Result.failure(IOException("No se pudo crear la carpeta temporal de recorte."))
        }
        val (ffmpegBin, extraLibDirs) = prepareFfmpegEnvironment(context).getOrElse { err ->
            return Result.failure(err)
        }

        val tempInput = try {
            resolveSafeWorkFile(workDir, "trim_src_${UUID.randomUUID()}.media")
        } catch (e: Exception) {
            return Result.failure(e)
        }
        var outFile: File? = null
        return try {
            copyUriToTempFile(context, sourceUri, tempInput, isCancelled).getOrElse { err ->
                return Result.failure(err)
            }
            ensureNotCancelled(isCancelled)

            val baseNameForExt = extractBaseName(originalFileName).trim()
            val extDotIdx = baseNameForExt.lastIndexOf('.')
            val rawInputExt = if (extDotIdx >= 0 && extDotIdx < baseNameForExt.length - 1) {
                baseNameForExt.substring(extDotIdx + 1)
            } else {
                null
            }
            val isGif = sanitizeExtension(rawInputExt, fallback = DEFAULT_EXTENSION_FALLBACK) == "gif"
            val cleanStem = sanitizeTrimOutputStem(originalFileName)
            val outExt = sanitizeExtension(if (isGif) "gif" else "mp4")
            val outFileName = resolveTrimmedOutputFileName(
                customOutputName = customOutputName,
                defaultStem = cleanStem,
                outExt = outExt,
            )
            val targetFile = resolveSafeWorkFile(workDir, outFileName)
            outFile = targetFile

            val startArg = String.format(Locale.US, "%.2f", startSeconds.coerceAtLeast(0f))
            val durArg = String.format(Locale.US, "%.2f", durationSeconds.coerceAtLeast(0.5f))

            onLog("Recortando tramo (${String.format(Locale.US, "%.1f", durationSeconds)}s)...")

            if (isGif) {
                val gifArgs = listOf(
                    ffmpegBin.absolutePath,
                    "-y",
                    "-ss", startArg,
                    "-i", tempInput.absolutePath,
                    "-t", durArg,
                    "-vf", "split[s0][s1];[s0]palettegen[p];[s1][p]paletteuse",
                    "-loop", "0",
                    targetFile.absolutePath,
                )
                val res = runFfmpeg(gifArgs, extraLibDirs, isCancelled = isCancelled)
                if (res.timedOut) {
                    runCatching { targetFile.delete() }
                    return Result.failure(IOException(CancellableProcessRunner.TIMEOUT_ERROR_MESSAGE))
                }
                if (res.exitCode != 0 || !targetFile.isFile || targetFile.length() == 0L) {
                    runCatching { targetFile.delete() }
                    return Result.failure(
                        IOException("No se pudo recortar el GIF."),
                    )
                }
                return Result.success(targetFile)
            }

            // Frame-accurate H.264/AAC MP4 trim for maximum compatibility across players & WhatsApp
            val encodeArgs = listOf(
                ffmpegBin.absolutePath,
                "-y",
                "-ss", startArg,
                "-i", tempInput.absolutePath,
                "-t", durArg,
                "-c:v", "libx264",
                "-preset", "veryfast",
                "-crf", "20",
                "-pix_fmt", "yuv420p",
                "-c:a", "aac",
                "-b:a", "128k",
                "-movflags", "+faststart",
                targetFile.absolutePath,
            )
            val encodeRes = runFfmpeg(encodeArgs, extraLibDirs, isCancelled = isCancelled)
            if (encodeRes.timedOut) {
                runCatching { targetFile.delete() }
                return Result.failure(IOException(CancellableProcessRunner.TIMEOUT_ERROR_MESSAGE))
            }
            if (encodeRes.exitCode == 0 && targetFile.isFile && targetFile.length() > 0L) {
                return Result.success(targetFile)
            }

            ensureNotCancelled(isCancelled)

            // Fallback to stream copy if re-encoding failed
            onLog("Reintentando recorte rápido...")
            val copyArgs = listOf(
                ffmpegBin.absolutePath,
                "-y",
                "-ss", startArg,
                "-i", tempInput.absolutePath,
                "-t", durArg,
                "-c", "copy",
                "-movflags", "+faststart",
                targetFile.absolutePath,
            )
            val copyRes = runFfmpeg(copyArgs, extraLibDirs, isCancelled = isCancelled)
            if (copyRes.timedOut) {
                runCatching { targetFile.delete() }
                return Result.failure(IOException(CancellableProcessRunner.TIMEOUT_ERROR_MESSAGE))
            }
            if (copyRes.exitCode == 0 && targetFile.isFile && targetFile.length() > 0L) {
                return Result.success(targetFile)
            }

            runCatching { targetFile.delete() }
            Result.failure(
                IOException("No se pudo recortar el video (${encodeRes.output.takeLast(200)})."),
            )
        } catch (ce: CancellationException) {
            runCatching { outFile?.delete() }
            throw ce
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            runCatching { outFile?.delete() }
            throw CancellationException("Operación cancelada.").apply { initCause(ie) }
        } catch (e: Exception) {
            runCatching { outFile?.delete() }
            Result.failure(e)
        } finally {
            runCatching { tempInput.delete() }
        }
    }

    private fun extractBaseName(raw: String): String {
        val lastSep = raw.lastIndexOfAny(charArrayOf('/', '\\'))
        return if (lastSep >= 0) raw.substring(lastSep + 1) else raw
    }

    private fun stripControlChars(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            if (ch == '\u0000' || Character.isISOControl(ch)) continue
            append(ch)
        }
    }

    private fun cleanStemOrNull(raw: String): String? {
        val filtered = buildString(raw.length) {
            for (ch in raw) {
                if (ch == '\u0000' || Character.isISOControl(ch) || ch in FORBIDDEN_FILENAME_CHARS) {
                    continue
                }
                append(ch)
            }
        }
        val collapsedDots = CONSECUTIVE_DOTS_REGEX.replace(filtered, ".")
        val trimmed = collapsedDots.trim { it == '.' || it.isWhitespace() }
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") {
            return null
        }
        var truncated = if (trimmed.length > MAX_TRIM_STEM_LENGTH) {
            trimmed.substring(0, MAX_TRIM_STEM_LENGTH)
        } else {
            trimmed
        }
        if (truncated.isNotEmpty() && Character.isHighSurrogate(truncated.last())) {
            truncated = truncated.dropLast(1)
        }
        val finalStem = truncated.trim { it == '.' || it.isWhitespace() }
        return if (finalStem.isEmpty() || finalStem == "." || finalStem == "..") {
            null
        } else {
            finalStem
        }
    }

    internal fun sanitizeTrimOutputStem(
        originalFileName: String?,
        fallback: String = DEFAULT_TRIM_STEM_FALLBACK,
    ): String {
        val safeFallback = cleanStemOrNull(extractBaseName(fallback)) ?: DEFAULT_TRIM_STEM_FALLBACK
        if (originalFileName.isNullOrBlank()) {
            return safeFallback
        }
        val baseName = stripControlChars(extractBaseName(originalFileName))
        if (baseName.isBlank()) {
            return safeFallback
        }
        val dotIdx = baseName.lastIndexOf('.')
        val stemWithoutExt = if (dotIdx >= 0) baseName.substring(0, dotIdx) else baseName
        return cleanStemOrNull(stemWithoutExt) ?: safeFallback
    }

    private fun cleanExtensionOrNull(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val withoutDot = if (trimmed.startsWith('.')) trimmed.substring(1) else trimmed
        val normalized = withoutDot.lowercase(Locale.ROOT)
        if (normalized.length !in 1..MAX_EXTENSION_LENGTH) return null
        if (!normalized.all { it in 'a'..'z' || it in '0'..'9' }) return null
        return normalized
    }

    internal fun sanitizeExtension(
        ext: String?,
        fallback: String = DEFAULT_EXTENSION_FALLBACK,
    ): String {
        val safeFallback = cleanExtensionOrNull(fallback) ?: DEFAULT_EXTENSION_FALLBACK
        return cleanExtensionOrNull(ext) ?: safeFallback
    }

    internal fun resolveSafeWorkFile(workDir: File, fileName: String): File {
        if (fileName.isBlank()) {
            throw IllegalArgumentException("El nombre de archivo no puede estar vacío.")
        }
        if (
            fileName.contains('/') ||
            fileName.contains('\\') ||
            fileName.contains('\u0000') ||
            fileName.any { Character.isISOControl(it) } ||
            fileName == "." ||
            fileName == ".."
        ) {
            throw IllegalArgumentException("Nombre de archivo inseguro.")
        }

        val canonicalWorkDir = try {
            resolveRealOrCanonicalFile(workDir)
        } catch (e: IOException) {
            throw IllegalArgumentException("No se pudo resolver la carpeta de trabajo.", e)
        }
        val workDirPath = canonicalWorkDir.path
        val expectedPrefix = if (workDirPath.endsWith(File.separator)) {
            workDirPath
        } else {
            workDirPath + File.separator
        }

        val candidate = File(canonicalWorkDir, fileName)
        if (isSymbolicLink(candidate)) {
            throw IllegalArgumentException(
                "La ruta resuelta escapa de la carpeta de trabajo permitida.",
            )
        }
        val candidateParent = try {
            candidate.parentFile?.let { resolveRealOrCanonicalFile(it) }
        } catch (e: IOException) {
            throw IllegalArgumentException("No se pudo resolver la ruta padre de salida.", e)
        }
        val canonicalCandidate = try {
            resolveRealOrCanonicalFile(candidate)
        } catch (e: IOException) {
            throw IllegalArgumentException("No se pudo resolver la ruta de salida.", e)
        }
        val canonicalParent = try {
            canonicalCandidate.parentFile?.let { resolveRealOrCanonicalFile(it) }
        } catch (e: IOException) {
            throw IllegalArgumentException("No se pudo resolver el directorio padre de salida.", e)
        }

        if (
            !canonicalCandidate.path.startsWith(expectedPrefix) ||
            candidateParent != canonicalWorkDir ||
            canonicalParent != canonicalWorkDir
        ) {
            throw IllegalArgumentException(
                "La ruta resuelta escapa de la carpeta de trabajo permitida.",
            )
        }
        return canonicalCandidate
    }

    @SuppressLint("NewApi")
    private fun resolveRealOrCanonicalFile(file: File): File {
        if ((Build.VERSION.SDK_INT == 0 || Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) && file.exists()) {
            return file.toPath().toRealPath().toFile()
        }
        return file.canonicalFile
    }

    @SuppressLint("NewApi")
    private fun isSymbolicLink(file: File): Boolean = runCatching {
        if (Build.VERSION.SDK_INT == 0 || Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Files.isSymbolicLink(file.toPath())
        } else {
            false
        }
    }.getOrDefault(false)

    internal fun resolveTrimmedOutputFileName(
        customOutputName: String?,
        defaultStem: String,
        outExt: String,
    ): String {
        val safeStem = cleanStemOrNull(extractBaseName(defaultStem)) ?: DEFAULT_TRIM_STEM_FALLBACK
        val safeExt = sanitizeExtension(outExt)
        val defaultName = "${safeStem}_recorte.$safeExt"

        val raw = customOutputName?.trim().orEmpty()
        if (raw.isEmpty()) {
            return defaultName
        }
        val sanitized = DownloadHistoryStore.sanitizeNewFileName(raw, "video.$safeExt")
            .getOrNull()
            ?: return defaultName

        val dotIdx = sanitized.lastIndexOf('.')
        if (dotIdx > 0 && dotIdx < sanitized.length - 1) {
            val ext = sanitized.substring(dotIdx + 1).lowercase(Locale.ROOT)
            if (ext == safeExt) {
                val customStem = cleanStemOrNull(sanitized.substring(0, dotIdx))
                    ?: return defaultName
                return "$customStem.$safeExt"
            }
            val knownMediaExts = setOf("mp4", "mkv", "webm", "mov", "m4v", "gif", "avi")
            return if (ext in knownMediaExts) {
                val customStem = cleanStemOrNull(sanitized.substring(0, dotIdx))
                    ?: safeStem
                "$customStem.$safeExt"
            } else {
                val customStem = cleanStemOrNull(sanitized)
                    ?: return defaultName
                "$customStem.$safeExt"
            }
        }
        val customStem = cleanStemOrNull(sanitized) ?: return defaultName
        return "$customStem.$safeExt"
    }

    private class AndroidManagedProcess(
        private val process: Process,
    ) : ManagedProcess {
        override val inputStream: InputStream
            get() = process.inputStream

        override fun pollExitCode(): Int? = try {
            process.exitValue()
        } catch (_: IllegalThreadStateException) {
            null
        }

        override fun destroyGracefully() {
            runCatching { process.destroy() }
        }

        override fun destroyForcibly() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { process.destroyForcibly() }
            } else {
                runCatching { process.destroy() }
            }
        }

        override fun closeStreams() {
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            runCatching { process.outputStream.close() }
        }
    }

    private fun startFfmpegProcess(
        command: List<String>,
        libraryDirs: List<String>,
    ): ManagedProcess {
        val pb = ProcessBuilder(command).redirectErrorStream(true)
        val env = pb.environment()
        val existingLd = env["LD_LIBRARY_PATH"].orEmpty()
        val libPaths = (libraryDirs + existingLd)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(":")
        env["LD_LIBRARY_PATH"] = libPaths
        return AndroidManagedProcess(pb.start())
    }

    private suspend fun runFfmpeg(
        command: List<String>,
        libraryDirs: List<String>,
        timeoutMs: Long = CancellableProcessRunner.DEFAULT_TIMEOUT_MS,
        isCancelled: () -> Boolean = { false },
    ): ProcessRunResult {
        ensureNotCancelled(isCancelled)
        val process = try {
            startFfmpegProcess(command, libraryDirs)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return ProcessRunResult(exitCode = -1, output = e.message.orEmpty())
        }
        return CancellableProcessRunner.runSuspend(
            process = process,
            timeoutMs = timeoutMs,
            isCancelled = isCancelled,
        )
    }
}
