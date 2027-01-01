package io.github.leaandroo.downloadany.stickers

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
import java.io.File
import java.io.IOException
import java.io.InputStream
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

    private inline fun probeDurationMsWith(configure: (MediaMetadataRetriever) -> Unit): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            configure(retriever)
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

    fun probeDurationMs(file: File): Long {
        if (!file.isFile) return 0L
        return probeDurationMsWith { it.setDataSource(file.absolutePath) }
    }

    fun probeDurationMs(context: Context, uri: Uri): Long {
        if (uri.scheme == "file") {
            val path = uri.path ?: return 0L
            return probeDurationMs(File(path))
        }
        return probeDurationMsWith { it.setDataSource(context, uri) }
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

    suspend fun convertFromUri(
        context: Context,
        sourceUri: Uri,
        workDir: File,
        startSeconds: Float = 0f,
        requestedDurationSeconds: Float = MAX_DURATION_SECONDS.toFloat(),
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

        val safeStart = startSeconds.coerceAtLeast(0f)
        val startArg = if (safeStart > 0.05f) {
            String.format(Locale.US, "%.2f", safeStart)
        } else {
            null
        }
        val cappedDuration = requestedDurationSeconds.coerceIn(1f, MAX_DURATION_SECONDS.toFloat())

        val outWebp = File(workDir, "sticker_${UUID.randomUUID()}.webp")
        var outOpus: File? = null

        return try {
            val attemptsResult = CancellableProcessRunner.runAttemptsSuspend(
                attempts = presets,
                timeoutMs = CancellableProcessRunner.DEFAULT_TIMEOUT_MS,
                isCancelled = isCancelled,
                onBeforeAttempt = { index, preset ->
                    val effectiveDur = minOf(preset.maxDurationSec.toFloat(), cappedDuration)
                    onLog(
                        "Optimizando sticker (${index + 1}/${presets.size} · " +
                            "${preset.fps} fps, ${preset.internalSize}px, ${String.format(Locale.US, "%.1f", effectiveDur)}s)...",
                    )
                },
                startProcess = { _, preset ->
                    val effectiveDur = minOf(preset.maxDurationSec.toFloat(), cappedDuration)
                    val durArg = String.format(Locale.US, "%.2f", effectiveDur)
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
                    startFfmpegProcess(args, extraLibDirs)
                },
                evaluate = { _, preset, runResult ->
                    val effectiveDur = minOf(preset.maxDurationSec.toFloat(), cappedDuration)
                    when {
                        runResult.exitCode != 0 || !outWebp.isFile || outWebp.length() == 0L -> {
                            AttemptOutcome.Retry(errorDetail = runResult.output.takeLast(400))
                        }

                        outWebp.length() <= MAX_WEBP_BYTES -> {
                            AttemptOutcome.Accepted(effectiveDur to preset)
                        }

                        else -> {
                            onLog(
                                "Sticker pesó ${outWebp.length() / 1024} KB (> 490 KB), recomprimiendo para WhatsApp...",
                            )
                            AttemptOutcome.Retry()
                        }
                    }
                },
                onAbortCleanup = {
                    runCatching { outWebp.delete() }
                },
            )

            val (chosenDuration, chosenPreset) = when (attemptsResult) {
                is ProcessAttemptsResult.TimedOut -> {
                    runCatching { outWebp.delete() }
                    return Result.failure(IOException(attemptsResult.message))
                }

                is ProcessAttemptsResult.Exhausted -> {
                    runCatching { outWebp.delete() }
                    val detail = if (attemptsResult.lastError.isNotBlank()) {
                        " (${attemptsResult.lastError})"
                    } else {
                        ""
                    }
                    return Result.failure(
                        IOException("No se pudo comprimir el sticker por debajo de 500 KB para WhatsApp.$detail"),
                    )
                }

                is ProcessAttemptsResult.Succeeded -> attemptsResult.value
            }

            if (!outWebp.isFile || outWebp.length() > MAX_WEBP_BYTES) {
                runCatching { outWebp.delete() }
                return Result.failure(
                    IOException("No se pudo comprimir el sticker por debajo de 500 KB para WhatsApp."),
                )
            }

            ensureNotCancelled(isCancelled)

            // Extract mono Ogg Opus audio matching the sticker window (optional if video has no sound).
            val opusTarget = File(workDir, "sound_${UUID.randomUUID()}.opus")
            outOpus = opusTarget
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
                add(opusTarget.absolutePath)
            }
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
                    durationSeconds = chosenDuration.toInt().coerceAtLeast(1),
                    fps = chosenPreset.fps,
                    internalSizePx = chosenPreset.internalSize,
                    webpQuality = chosenPreset.quality,
                ),
            )
        } catch (ce: CancellationException) {
            runCatching { outWebp.delete() }
            runCatching { outOpus?.delete() }
            throw ce
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            runCatching { outWebp.delete() }
            runCatching { outOpus?.delete() }
            throw CancellationException("Operación cancelada.").apply { initCause(ie) }
        } catch (e: Exception) {
            runCatching { outWebp.delete() }
            runCatching { outOpus?.delete() }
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

        val tempInput = File(workDir, "trim_src_${UUID.randomUUID()}.media")
        var outFile: File? = null
        return try {
            copyUriToTempFile(context, sourceUri, tempInput, isCancelled).getOrElse { err ->
                return Result.failure(err)
            }
            ensureNotCancelled(isCancelled)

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
            val targetFile = File(workDir, outFileName)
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
