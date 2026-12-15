package io.github.leaandroo.downloadany.stickers

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import io.github.leaandroo.downloadany.core.DownloadHistoryStore
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID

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

    fun probeDurationMs(file: File): Long {
        if (!file.isFile) return 0L
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceAtLeast(0L)
                ?: 0L
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun probeDurationMs(context: Context, uri: Uri): Long {
        if (uri.scheme == "file") {
            val path = uri.path ?: return 0L
            return probeDurationMs(File(path))
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceAtLeast(0L)
                ?: 0L
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    private data class WebpPreset(
        val fps: Int,
        val internalSize: Int,
        val quality: Int,
        val maxDurationSec: Int,
    )

    private val presets = listOf(
        WebpPreset(fps = 24, internalSize = 512, quality = 65, maxDurationSec = 10),
        WebpPreset(fps = 24, internalSize = 360, quality = 55, maxDurationSec = 10),
        WebpPreset(fps = 20, internalSize = 300, quality = 45, maxDurationSec = 10),
        WebpPreset(fps = 18, internalSize = 256, quality = 35, maxDurationSec = 10),
        WebpPreset(fps = 15, internalSize = 240, quality = 25, maxDurationSec = 10),
        WebpPreset(fps = 12, internalSize = 224, quality = 20, maxDurationSec = 8),
        WebpPreset(fps = 10, internalSize = 192, quality = 15, maxDurationSec = 6),
    )

    fun convertFromUri(
        context: Context,
        sourceUri: Uri,
        workDir: File,
        startSeconds: Float = 0f,
        requestedDurationSeconds: Float = MAX_DURATION_SECONDS.toFloat(),
        onLog: (String) -> Unit = {},
    ): Result<ConvertedStickerFiles> {
        if (!workDir.exists() && !workDir.mkdirs()) {
            return Result.failure(IOException("No se pudo crear la carpeta temporal de stickers."))
        }
        val tempInput = File(workDir, "src_${UUID.randomUUID()}.media")
        return try {
            val copied = when (sourceUri.scheme) {
                "file" -> {
                    val srcFile = sourceUri.path?.let { File(it) }
                    if (srcFile != null && srcFile.isFile) {
                        srcFile.copyTo(tempInput, overwrite = true)
                        true
                    } else {
                        false
                    }
                }
                else -> {
                    context.contentResolver.openInputStream(sourceUri)?.use { input ->
                        tempInput.outputStream().use { output ->
                            input.copyTo(output)
                        }
                        true
                    } ?: false
                }
            }
            if (!copied || !tempInput.isFile || tempInput.length() == 0L) {
                return Result.failure(IOException("No se pudo leer el archivo seleccionado."))
            }
            convertFile(
                context = context,
                inputFile = tempInput,
                workDir = workDir,
                startSeconds = startSeconds,
                requestedDurationSeconds = requestedDurationSeconds,
                onLog = onLog,
            )
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { tempInput.delete() }
        }
    }

    fun convertFile(
        context: Context,
        inputFile: File,
        workDir: File,
        startSeconds: Float = 0f,
        requestedDurationSeconds: Float = MAX_DURATION_SECONDS.toFloat(),
        onLog: (String) -> Unit = {},
    ): Result<ConvertedStickerFiles> {
        if (!inputFile.isFile || inputFile.length() == 0L) {
            return Result.failure(IOException("El archivo de origen no existe o está vacío."))
        }
        if (!workDir.exists() && !workDir.mkdirs()) {
            return Result.failure(IOException("No se pudo crear la carpeta temporal de stickers."))
        }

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

        val safeStart = startSeconds.coerceAtLeast(0f)
        val startArg = if (safeStart > 0.05f) {
            String.format(Locale.US, "%.2f", safeStart)
        } else {
            null
        }
        val cappedDuration = requestedDurationSeconds.coerceIn(1f, MAX_DURATION_SECONDS.toFloat())

        val outWebp = File(workDir, "sticker_${UUID.randomUUID()}.webp")
        var winningDurationSec: Float? = null
        var winningPreset: WebpPreset? = null
        var lastError = ""

        for ((index, preset) in presets.withIndex()) {
            val effectiveDur = minOf(preset.maxDurationSec.toFloat(), cappedDuration)
            val durArg = String.format(Locale.US, "%.2f", effectiveDur)
            onLog(
                "Optimizando sticker (${index + 1}/${presets.size} · " +
                    "${preset.fps} fps, ${preset.internalSize}px, ${String.format(Locale.US, "%.1f", effectiveDur)}s)...",
            )
            val scaleChain = if (preset.internalSize < 512) {
                "scale=${preset.internalSize}:${preset.internalSize}:force_original_aspect_ratio=decrease," +
                    "scale=512:512:force_original_aspect_ratio=decrease:flags=bicubic"
            } else {
                "scale=512:512:force_original_aspect_ratio=decrease"
            }
            val vf = "format=rgba," +
                "$scaleChain," +
                "pad=512:512:(ow-iw)/2:(oh-ih)/2:color=0x00000000," +
                "fps=${preset.fps}"

            val args = buildList {
                add(ffmpegBin.absolutePath)
                add("-y")
                if (startArg != null) {
                    add("-ss")
                    add(startArg)
                }
                add("-i")
                add(inputFile.absolutePath)
                add("-t")
                add(durArg)
                add("-an")
                add("-vf")
                add(vf)
                add("-c:v")
                add("libwebp_anim")
                add("-loop")
                add("0")
                add("-vsync")
                add("0")
                add("-preset")
                add("default")
                add("-compression_level")
                add("4")
                add("-q:v")
                add(preset.quality.toString())
                add(outWebp.absolutePath)
            }

            val runResult = runFfmpeg(args, extraLibDirs)
            if (runResult.exitCode != 0 || !outWebp.isFile || outWebp.length() == 0L) {
                lastError = runResult.output.takeLast(400)
                continue
            }

            if (outWebp.length() <= MAX_WEBP_BYTES) {
                winningDurationSec = effectiveDur
                winningPreset = preset
                break
            } else {
                onLog(
                    "Sticker pesó ${outWebp.length() / 1024} KB (> 490 KB), recomprimiendo para WhatsApp...",
                )
            }
        }

        val chosenDuration = winningDurationSec
        val chosenPreset = winningPreset
        if (chosenDuration == null || chosenPreset == null || !outWebp.isFile || outWebp.length() > MAX_WEBP_BYTES) {
            runCatching { outWebp.delete() }
            val detail = if (lastError.isNotBlank()) " ($lastError)" else ""
            return Result.failure(
                IOException("No se pudo comprimir el sticker por debajo de 500 KB para WhatsApp.$detail"),
            )
        }

        // Extract mono Ogg Opus audio matching the sticker window (optional if video has no sound).
        val outOpus = File(workDir, "sound_${UUID.randomUUID()}.opus")
        val chosenDurArg = String.format(Locale.US, "%.2f", chosenDuration)
        onLog("Extrayendo audio en formato Opus (${String.format(Locale.US, "%.1f", chosenDuration)}s)...")
        val audioArgs = buildList {
            add(ffmpegBin.absolutePath)
            add("-y")
            if (startArg != null) {
                add("-ss")
                add(startArg)
            }
            add("-i")
            add(inputFile.absolutePath)
            add("-t")
            add(chosenDurArg)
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
            add(outOpus.absolutePath)
        }
        val audioResult = runFfmpeg(audioArgs, extraLibDirs)
        val validOpus = if (
            audioResult.exitCode == 0 &&
            outOpus.isFile &&
            outOpus.length() in 200L..MAX_AUDIO_BYTES
        ) {
            outOpus
        } else {
            runCatching { outOpus.delete() }
            null
        }

        return Result.success(
            ConvertedStickerFiles(
                webpFile = outWebp,
                opusFile = validOpus,
                durationSeconds = chosenDuration.toInt().coerceAtLeast(1),
                fps = chosenPreset.fps,
                internalSizePx = chosenPreset.internalSize,
                webpQuality = chosenPreset.quality,
            ),
        )
    }

    /**
     * Trims a video or GIF from `sourceUri` to `[startSeconds, startSeconds + durationSeconds]`
     * and writes the trimmed file into `workDir`.
     */
    fun trimVideoFromUri(
        context: Context,
        sourceUri: Uri,
        originalFileName: String,
        workDir: File,
        startSeconds: Float,
        durationSeconds: Float,
        customOutputName: String? = null,
        onLog: (String) -> Unit = {},
    ): Result<File> {
        if (!workDir.exists() && !workDir.mkdirs()) {
            return Result.failure(IOException("No se pudo crear la carpeta temporal de recorte."))
        }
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

        val tempInput = File(workDir, "trim_src_${UUID.randomUUID()}.media")
        return try {
            val copied = when (sourceUri.scheme) {
                "file" -> {
                    val srcFile = sourceUri.path?.let { File(it) }
                    if (srcFile != null && srcFile.isFile) {
                        srcFile.copyTo(tempInput, overwrite = true)
                        true
                    } else {
                        false
                    }
                }
                else -> {
                    appContext.contentResolver.openInputStream(sourceUri)?.use { input ->
                        tempInput.outputStream().use { output ->
                            input.copyTo(output)
                        }
                        true
                    } ?: false
                }
            }
            if (!copied || !tempInput.isFile || tempInput.length() == 0L) {
                return Result.failure(IOException("No se pudo leer el archivo seleccionado."))
            }

            val isGif = originalFileName.lowercase(Locale.ROOT).endsWith(".gif")
            val cleanStem = originalFileName
                .substringBeforeLast('.', originalFileName)
                .trim()
                .ifEmpty { "video" }
                .take(120)
            val outExt = if (isGif) "gif" else "mp4"
            val outFileName = resolveTrimmedOutputFileName(
                customOutputName = customOutputName,
                defaultStem = cleanStem,
                outExt = outExt,
            )
            val outFile = File(workDir, outFileName)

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
                    outFile.absolutePath,
                )
                val res = runFfmpeg(gifArgs, extraLibDirs)
                if (res.exitCode != 0 || !outFile.isFile || outFile.length() == 0L) {
                    runCatching { outFile.delete() }
                    return Result.failure(
                        IOException("No se pudo recortar el GIF."),
                    )
                }
                return Result.success(outFile)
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
                outFile.absolutePath,
            )
            val encodeRes = runFfmpeg(encodeArgs, extraLibDirs)
            if (encodeRes.exitCode == 0 && outFile.isFile && outFile.length() > 0L) {
                return Result.success(outFile)
            }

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
                outFile.absolutePath,
            )
            val copyRes = runFfmpeg(copyArgs, extraLibDirs)
            if (copyRes.exitCode == 0 && outFile.isFile && outFile.length() > 0L) {
                return Result.success(outFile)
            }

            runCatching { outFile.delete() }
            Result.failure(
                IOException("No se pudo recortar el video (${encodeRes.output.takeLast(200)})."),
            )
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { tempInput.delete() }
        }
    }

    internal fun resolveTrimmedOutputFileName(
        customOutputName: String?,
        defaultStem: String,
        outExt: String,
    ): String {
        val raw = customOutputName?.trim().orEmpty()
        if (raw.isEmpty()) {
            return "${defaultStem}_recorte.$outExt"
        }
        val sanitized = DownloadHistoryStore.sanitizeNewFileName(raw, "video.$outExt")
            .getOrNull()
            ?: return "${defaultStem}_recorte.$outExt"

        val normalizedExt = outExt.lowercase(Locale.ROOT)
        val dotIdx = sanitized.lastIndexOf('.')
        if (dotIdx > 0 && dotIdx < sanitized.length - 1) {
            val ext = sanitized.substring(dotIdx + 1).lowercase(Locale.ROOT)
            if (ext == normalizedExt) {
                return sanitized
            }
            val knownMediaExts = setOf("mp4", "mkv", "webm", "mov", "m4v", "gif", "avi")
            return if (ext in knownMediaExts) {
                val stem = sanitized.substring(0, dotIdx).trim().ifEmpty { defaultStem }
                "$stem.$normalizedExt"
            } else {
                "$sanitized.$normalizedExt"
            }
        }
        return "$sanitized.$normalizedExt"
    }

    private data class ProcessResult(
        val exitCode: Int,
        val output: String,
    )

    private fun runFfmpeg(
        command: List<String>,
        libraryDirs: List<String>,
    ): ProcessResult {
        return try {
            val pb = ProcessBuilder(command).redirectErrorStream(true)
            val env = pb.environment()
            val existingLd = env["LD_LIBRARY_PATH"].orEmpty()
            val libPaths = (libraryDirs + existingLd)
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString(":")
            env["LD_LIBRARY_PATH"] = libPaths

            val process = pb.start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val code = process.waitFor()
            ProcessResult(exitCode = code, output = output)
        } catch (e: Exception) {
            ProcessResult(exitCode = -1, output = e.message.orEmpty())
        }
    }
}
