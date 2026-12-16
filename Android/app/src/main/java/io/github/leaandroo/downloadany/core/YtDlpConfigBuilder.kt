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
                    host.endsWith(".vxtwitter.com") ||
                    host == "twimg.com" ||
                    host.endsWith(".twimg.com") -> Twitter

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

    const val VIDEO_CODEC_SORT_ORDER = "res,fps,vcodec:av01,+size,+br"

    fun isDirectGifUrl(url: String): Boolean {
        val path = try {
            URI(url).path?.lowercase(Locale.ROOT)
        } catch (_: Exception) {
            null
        } ?: return false
        return path.endsWith(".gif")
    }

    fun isGifPageHost(url: String): Boolean {
        val host = try {
            URI(url).host?.lowercase(Locale.ROOT)
        } catch (_: Exception) {
            null
        } ?: return false
        return host == "tenor.com" ||
            host.endsWith(".tenor.com") ||
            host == "giphy.com" ||
            host.endsWith(".giphy.com")
    }

    fun extractGifUrlFromHtml(html: String): String? {
        val regex = Regex("""https://[^"'<>\s\\]+?\.gif(?:\?[^"'<>\s\\]*)?""", RegexOption.IGNORE_CASE)
        return regex.find(html)?.value
    }

    fun isTwitterGifUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains("twimg.com/tweet_video/") || lower.contains("/tweet_video/")
    }

    /**
     * Extracts `(baseStatusUrl, mediaIndex)` from a Twitter URL pointing to
     * `/status/<id>/video/<N>` or `/status/<id>/photo/<N>` (Twitter mobile copies
     * GIF links with `/photo/<N>`).
     */
    fun extractTwitterMediaIndex(url: String): Pair<String, Int>? {
        if (DetectedPlatform.detect(url) != DetectedPlatform.Twitter) return null
        val parsed = runCatching { URI(url) }.getOrNull() ?: return null
        val path = parsed.path ?: return null
        val segments = path.split('/').filter { it.isNotEmpty() }
        val statusIdx = segments.indexOfFirst {
            it.equals("status", ignoreCase = true) || it.equals("statuses", ignoreCase = true)
        }
        if (statusIdx < 0 || statusIdx + 3 >= segments.size) return null
        val statusId = segments[statusIdx + 1]
        if (!statusId.all { it.isDigit() }) return null
        val mediaKind = segments[statusIdx + 2]
        if (!mediaKind.equals("video", ignoreCase = true) && !mediaKind.equals("photo", ignoreCase = true)) {
            return null
        }
        val mediaNum = segments[statusIdx + 3].toIntOrNull() ?: return null
        if (mediaNum <= 0) return null
        val basePath = "/" + segments.subList(0, statusIdx + 2).joinToString("/")
        val baseUri = URI(parsed.scheme, parsed.authority, basePath, null, null).toString()
        return baseUri to mediaNum
    }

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

        val isTwitter = host == "x.com" ||
            host.endsWith(".x.com") ||
            host == "twitter.com" ||
            host.endsWith(".twitter.com") ||
            host == "fxtwitter.com" ||
            host == "www.fxtwitter.com" ||
            host == "vxtwitter.com" ||
            host == "www.vxtwitter.com"

        val targetHost = if (
            host == "fxtwitter.com" ||
            host == "www.fxtwitter.com" ||
            host == "vxtwitter.com" ||
            host == "www.vxtwitter.com"
        ) {
            "x.com"
        } else {
            parsed.host
        }

        val rawPath = parsed.path ?: ""
        val trimmedPath = rawPath.trimEnd('/')
        val targetPath = when {
            isTwitter && trimmedPath.endsWith("/video/1") && trimmedPath.contains("/status/") ->
                trimmedPath.removeSuffix("/video/1")
            isTwitter && trimmedPath.endsWith("/photo/1") && trimmedPath.contains("/status/") ->
                trimmedPath.removeSuffix("/photo/1")
            else -> parsed.path
        }

        val normalizedUri = if (targetHost != parsed.host || targetPath != parsed.path) {
            try {
                URI(
                    parsed.scheme,
                    parsed.userInfo,
                    targetHost,
                    parsed.port,
                    targetPath,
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
            -> config.videoContainer != VideoContainer.Webm &&
                config.videoContainer != VideoContainer.Gif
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
        cookiesFilePath: String? = null,
    ): List<Pair<String, String?>> {
        val options = mutableListOf<Pair<String, String?>>()

        options.add("-P" to workDirPath)
        val template = config.outputTemplate.trim()
        if (template.isNotEmpty()) {
            options.add("-o" to template)
        }

        val extraArgs = splitShellArgs(config.extraArgs)
        val hasCustomFormatSort = extraArgs.any {
            it == "-S" ||
                it.startsWith("-S=") ||
                it == "--format-sort" ||
                it.startsWith("--format-sort=")
        }

        when (config.mode) {
            DownloadMode.VideoAndAudio -> {
                val maxHeight = config.quality.maxHeight
                if (config.videoContainer == VideoContainer.Gif) {
                    val formatExpr = if (maxHeight != null) {
                        "bestvideo[height<=$maxHeight]/best[height<=$maxHeight]/best"
                    } else {
                        "bestvideo/best"
                    }
                    options.add("-f" to formatExpr)
                    options.add("--recode-video" to "gif")
                } else {
                    val preferMp4 =
                        config.videoContainer == VideoContainer.Mp4 ||
                            config.videoContainer == VideoContainer.Auto
                    val formatExpr = when {
                        maxHeight != null && preferMp4 ->
                            "bestvideo[height<=$maxHeight]+bestaudio[ext=m4a]/bestvideo[height<=$maxHeight]+bestaudio/best[height<=$maxHeight]/best"
                        maxHeight != null ->
                            "bestvideo[height<=$maxHeight]+bestaudio/best[height<=$maxHeight]/best"
                        preferMp4 ->
                            "bestvideo+bestaudio[ext=m4a]/bestvideo+bestaudio/best"
                        else ->
                            "bestvideo+bestaudio/best"
                    }
                    options.add("-f" to formatExpr)
                    if (!hasCustomFormatSort) {
                        options.add("-S" to VIDEO_CODEC_SORT_ORDER)
                    }
                    val targetExt = config.videoContainer.ext ?: "mp4"
                    options.add("--merge-output-format" to targetExt)
                }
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
                if (config.videoContainer == VideoContainer.Gif) {
                    options.add("--recode-video" to "gif")
                } else {
                    if (!hasCustomFormatSort) {
                        options.add("-S" to VIDEO_CODEC_SORT_ORDER)
                    }
                    val targetExt = config.videoContainer.ext ?: "mp4"
                    options.add("--remux-video" to targetExt)
                }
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
        } else {
            options.add("--no-quiet" to null)
            options.add("--progress" to null)
            options.add("--no-simulate" to null)
            options.add("--print" to "before_dl:ITEM_TITLE|%(title)s")
        }

        if (config.downloadSubtitles) {
            options.add("--write-subs" to null)
            options.add("--write-auto-subs" to null)
            val langs = config.subtitleLangs.trim()
            if (langs.isNotEmpty()) {
                options.add("--sub-langs" to langs)
            }
        }

        if (config.embedSubtitles &&
            config.mode != DownloadMode.AudioOnly &&
            config.videoContainer != VideoContainer.Gif
        ) {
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

        val hasCustomTrim = extraArgs.any {
            it == "--trim-filenames" || it.startsWith("--trim-filenames=")
        }
        if (!hasCustomTrim) {
            options.add("--trim-filenames" to "180")
        }

        val hasCustomCookies = extraArgs.any {
            it == "--cookies" || it.startsWith("--cookies=")
        }
        if (!cookiesFilePath.isNullOrBlank() && !hasCustomCookies) {
            options.add("--cookies" to cookiesFilePath)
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
        cookiesFilePath: String? = null,
    ): YoutubeDLRequest {
        val request = YoutubeDLRequest(url)
        for ((flag, value) in buildOptions(url, config, workDirPath, cookiesFilePath)) {
            if (value != null) {
                request.addOption(flag, value)
            } else {
                request.addOption(flag)
            }
        }
        return request
    }

    fun classifyDownloadError(logs: List<String>): String {
        val joined = logs.joinToString("\n").lowercase(Locale.ROOT)
        if (joined.isBlank()) {
            return "No se pudo completar la descarga. Abrí el registro para ver el detalle."
        }

        return when {
            containsAny(
                joined,
                "sign in",
                "login required",
                "requires login",
                "logged-in",
                "age-restricted",
                "confirm your age",
                "private video",
                "this video is private",
                "members-only",
                "nsfw",
                "sensitive",
                "not a bot",
                "protected tweets",
                "only available to followers",
                "http error 401",
                "authentication",
                "use --cookies",
                "cookies are needed",
                "iniciar sesión",
            ) -> "Este contenido requiere iniciar sesión (es privado, +18 o delicado). Iniciá sesión desde Ajustes → Sesión y red."

            containsAny(
                joined,
                "failed to resolve",
                "name or service not known",
                "temporary failure in name resolution",
                "nodename nor servname",
                "no address associated with hostname",
                "getaddrinfo failed",
                "could not resolve host",
                "timed out",
                "timeout",
                "connection reset",
                "connection refused",
                "connection aborted",
                "network is unreachable",
                "no route to host",
                "urlopen error",
            ) -> "Sin conexión a internet o el servidor no respondió. Revisá tu red e intentá de nuevo."

            containsAny(
                joined,
                "not available in your country",
                "not made this video available in your country",
                "not available in your region",
                "blocked it in your country",
                "geo-restricted",
                "geo restricted",
                "geoblock",
            ) -> "Este video no está disponible en tu país."

            containsAny(
                joined,
                "video unavailable",
                "this video is unavailable",
                "has been removed",
                "no longer available",
                "account associated with this video has been terminated",
                "tweet is unavailable",
                "post isn't available",
                "http error 404",
                "404: not found",
                "deleted",
            ) -> "El video no está disponible o fue eliminado."

            containsAny(
                joined,
                "unsupported url",
                "no video could be found",
                "no video formats found",
                "there is no video",
                "no media found",
                "does not contain a video",
                "is not a video",
            ) -> "No se encontró ningún video descargable en ese enlace."

            containsAny(
                joined,
                "no space left on device",
                "enospc",
                "permission denied",
                "eacces",
                "read-only file system",
                "unable to open for writing",
                "no se pudo guardar",
                "no se pudo crear",
                "no se pudo escribir",
            ) -> "No hay suficiente espacio libre o permisos para guardar el archivo."

            containsAny(
                joined,
                "http error 403",
                "403: forbidden",
                "nsig",
                "signature extraction failed",
                "unable to extract",
                "js challenge",
                "please report this issue",
                "cipher",
            ) -> "La plataforma bloqueó la descarga o cambió su formato. Probá tocar 'Actualizar' para actualizar el motor."

            else -> "No se pudo completar la descarga. Abrí el registro para ver el detalle."
        }
    }

    private fun containsAny(text: String, vararg needles: String): Boolean {
        return needles.any { text.contains(it) }
    }
}
