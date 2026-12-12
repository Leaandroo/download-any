package io.github.leaandroo.downloadany.core

import com.yausername.youtubedl_android.YoutubeDLRequest
import java.net.URI
import java.util.Locale

enum class DetectedPlatform(val label: String) {
    YouTube("YouTube"),
    Twitter("Twitter"),
    Instagram("Instagram"),
    Other("Enlace válido"),
    Invalid("Enlace inválido");

    companion object {
        fun detect(rawUrl: String): DetectedPlatform {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return Invalid

            val normalized = if (
                trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "https://$trimmed"
            }

            val host = try {
                URI(normalized).host?.lowercase(Locale.ROOT)
            } catch (_: Exception) {
                null
            } ?: return Invalid

            return when {
                host == "youtu.be" ||
                    host == "youtube.com" ||
                    host.endsWith(".youtube.com") ||
                    host == "youtube-nocookie.com" ||
                    host.endsWith(".youtube-nocookie.com") -> YouTube

                host == "x.com" ||
                    host.endsWith(".x.com") ||
                    host == "twitter.com" ||
                    host.endsWith(".twitter.com") ||
                    host == "fxtwitter.com" ||
                    host.endsWith(".fxtwitter.com") ||
                    host == "vxtwitter.com" ||
                    host.endsWith(".vxtwitter.com") -> Twitter

                host == "instagram.com" ||
                    host.endsWith(".instagram.com") ||
                    host == "instagr.am" -> Instagram

                host.contains('.') -> Other
                else -> Invalid
            }
        }
    }
}

object YtDlpConfigBuilder {

    fun normalizeUrl(rawUrl: String): Result<String> {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(
                IllegalArgumentException(
                    "Pegá un enlace de YouTube, Twitter o Instagram para descargar.",
                ),
            )
        }

        val withScheme = if (
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }

        val parsed = try {
            URI(withScheme)
        } catch (e: Exception) {
            return Result.failure(
                IllegalArgumentException("La URL no es válida: $trimmed", e),
            )
        }

        val host = parsed.host?.lowercase(Locale.ROOT)
        if (host.isNullOrBlank() || !host.contains('.')) {
            return Result.failure(
                IllegalArgumentException("La URL no es válida: $trimmed"),
            )
        }

        val normalizedUri = if (
            host == "fxtwitter.com" ||
            host == "www.fxtwitter.com" ||
            host == "vxtwitter.com" ||
            host == "www.vxtwitter.com"
        ) {
            try {
                URI(
                    parsed.scheme,
                    parsed.userInfo,
                    "x.com",
                    parsed.port,
                    parsed.path,
                    parsed.query,
                    parsed.fragment,
                )
            } catch (_: Exception) {
                parsed
            }
        } else {
            parsed
        }

        return Result.success(normalizedUri.toString())
    }

    fun supportsThumbnailEmbedding(config: DownloadConfig): Boolean {
        return when (config.mode) {
            DownloadMode.AudioOnly -> config.audioFormat != AudioFormat.Wav
            DownloadMode.VideoAndAudio,
            DownloadMode.VideoOnly,
            -> config.videoContainer != VideoContainer.Webm
        }
    }

    fun splitShellArgs(input: String): List<String> {
        val out = mutableListOf<String>()
        val current = StringBuilder()
        var inSingle = false
        var inDouble = false

        for (ch in input) {
            when {
                ch == '\'' && !inDouble -> inSingle = !inSingle
                ch == '"' && !inSingle -> inDouble = !inDouble
                ch.isWhitespace() && !inSingle && !inDouble -> {
                    if (current.isNotEmpty()) {
                        out.add(current.toString())
                        current.clear()
                    }
                }
                else -> current.append(ch)
            }
        }
        if (current.isNotEmpty()) {
            out.add(current.toString())
        }
        return out
    }

    fun buildOptions(
        url: String,
        config: DownloadConfig,
        workDirPath: String,
    ): List<Pair<String, String?>> {
        val options = mutableListOf<Pair<String, String?>>()

        options.add("-P" to workDirPath)
        val template = config.outputTemplate.trim()
        if (template.isNotEmpty()) {
            options.add("-o" to template)
        }

        when (config.mode) {
            DownloadMode.VideoAndAudio -> {
                val maxHeight = config.quality.maxHeight
                val preferMp4 =
                    config.videoContainer == VideoContainer.Mp4 ||
                        config.videoContainer == VideoContainer.Auto
                val formatExpr = when {
                    maxHeight != null && preferMp4 ->
                        "bestvideo[height<=$maxHeight][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=$maxHeight]+bestaudio/best[height<=$maxHeight]/best"
                    maxHeight != null ->
                        "bestvideo[height<=$maxHeight]+bestaudio/best[height<=$maxHeight]/best"
                    preferMp4 ->
                        "bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best"
                    else ->
                        "bestvideo+bestaudio/best"
                }
                options.add("-f" to formatExpr)
                val targetExt = config.videoContainer.ext ?: "mp4"
                options.add("--merge-output-format" to targetExt)
            }

            DownloadMode.AudioOnly -> {
                options.add("-f" to "bestaudio/best")
                options.add("-x" to null)
                options.add("--audio-format" to config.audioFormat.ytdlpValue)
                options.add("--audio-quality" to "0")
            }

            DownloadMode.VideoOnly -> {
                val maxHeight = config.quality.maxHeight
                val formatExpr = if (maxHeight != null) {
                    "bestvideo[height<=$maxHeight]/bestvideo"
                } else {
                    "bestvideo"
                }
                options.add("-f" to formatExpr)
                val targetExt = config.videoContainer.ext ?: "mp4"
                options.add("--remux-video" to targetExt)
            }
        }

        // Download only 1 video by default (prevents Twitter quote-tweets / multi-video posts
        // and Instagram carousels from downloading extra items). Full playlists are only
        // enabled when the user explicitly toggles YouTube playlist downloads.
        val allowYoutubePlaylist =
            !config.noPlaylist && DetectedPlatform.detect(url) == DetectedPlatform.YouTube
        if (!allowYoutubePlaylist) {
            options.add("--no-playlist" to null)
            options.add("--playlist-items" to "1")
        }

        if (config.downloadSubtitles) {
            options.add("--write-subs" to null)
            options.add("--write-auto-subs" to null)
            val langs = config.subtitleLangs.trim()
            if (langs.isNotEmpty()) {
                options.add("--sub-langs" to langs)
            }
        }

        if (config.embedSubtitles && config.mode != DownloadMode.AudioOnly) {
            options.add("--embed-subs" to null)
        }

        if (config.embedThumbnail && supportsThumbnailEmbedding(config)) {
            options.add("--embed-thumbnail" to null)
        }

        if (config.embedMetadata) {
            options.add("--embed-metadata" to null)
        }

        if (config.sponsorblockRemove) {
            options.add("--sponsorblock-remove" to "sponsor")
        }

        val rate = config.rateLimit.trim()
        if (rate.isNotEmpty()) {
            options.add("--limit-rate" to rate)
        }

        val extraArgs = splitShellArgs(config.extraArgs)
        val hasCustomTrim = extraArgs.any {
            it == "--trim-filenames" || it.startsWith("--trim-filenames=")
        }
        if (!hasCustomTrim) {
            options.add("--trim-filenames" to "180")
        }

        var index = 0
        while (index < extraArgs.size) {
            val token = extraArgs[index]
            if (
                token.startsWith("-") &&
                !token.contains("=") &&
                index + 1 < extraArgs.size &&
                !extraArgs[index + 1].startsWith("-")
            ) {
                options.add(token to extraArgs[index + 1])
                index += 2
            } else {
                options.add(token to null)
                index += 1
            }
        }

        return options
    }

    fun buildYoutubeDLRequest(
        url: String,
        config: DownloadConfig,
        workDirPath: String,
    ): YoutubeDLRequest {
        val request = YoutubeDLRequest(url)
        for ((flag, value) in buildOptions(url, config, workDirPath)) {
            if (value != null) {
                request.addOption(flag, value)
            } else {
                request.addOption(flag)
            }
        }
        return request
    }
}
