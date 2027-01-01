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
        private fun hasExplicitScheme(raw: String): String? {
            val schemeEnd = raw.indexOf("://")
            if (schemeEnd <= 0) return null
            val scheme = raw.substring(0, schemeEnd)
            val first = scheme[0]
            if (first !in 'a'..'z' && first !in 'A'..'Z') return null
            val valid = scheme.all { ch ->
                ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '+' || ch == '-' || ch == '.'
            }
            return if (valid) scheme else null
        }

        internal fun parseUriWithDefaultScheme(rawUrl: String): URI? {
            if (rawUrl.any { it.isISOControl() }) return null
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("-")) return null
            val explicitScheme = hasExplicitScheme(trimmed)
            val normalized = if (explicitScheme != null) {
                if (
                    !explicitScheme.equals("http", ignoreCase = true) &&
                    !explicitScheme.equals("https", ignoreCase = true)
                ) {
                    return null
                }
                trimmed
            } else {
                "https://$trimmed"
            }
            val uri = try {
                URI(normalized)
            } catch (_: Exception) {
                null
            } ?: return null
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return null
            if (uri.host.isNullOrBlank()) return null
            return uri
        }

        internal fun isTwitterProxyHost(hostLower: String): Boolean {
            return hostLower == "fxtwitter.com" ||
                hostLower.endsWith(".fxtwitter.com") ||
                hostLower == "vxtwitter.com" ||
                hostLower.endsWith(".vxtwitter.com")
        }

        internal fun isTwitterHost(hostLower: String): Boolean {
            return hostLower == "x.com" ||
                hostLower.endsWith(".x.com") ||
                hostLower == "twitter.com" ||
                hostLower.endsWith(".twitter.com") ||
                isTwitterProxyHost(hostLower) ||
                hostLower == "twimg.com" ||
                hostLower.endsWith(".twimg.com")
        }

        fun detect(rawUrl: String): DetectedPlatform {
            val host = parseUriWithDefaultScheme(rawUrl)?.host?.lowercase(Locale.ROOT)
                ?: return Invalid

            return when {
                host == "youtu.be" ||
                    host == "youtube.com" ||
                    host.endsWith(".youtube.com") ||
                    host == "youtube-nocookie.com" ||
                    host.endsWith(".youtube-nocookie.com") -> YouTube

                isTwitterHost(host) -> Twitter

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

    /**
     * Preferred yt-dlp format sort order for video downloads:
     * preserve yt-dlp's video-first and original-language audio priority (`hasvid,ie_pref,lang`)
     * so YouTube auto-dubbed tracks never win over the original audio just for being smaller,
     * then keep the requested resolution/framerate, prioritize AV1 (`av01`), and fall back to
     * other codecs preferring the smallest file size / lowest bitrate.
     */
    const val VIDEO_CODEC_SORT_ORDER = "hasvid,ie_pref,lang,res,fps,vcodec:av01,+size,+br"
    const val HLS_FALLBACK_SORT_ORDER = "hasvid,ie_pref,lang,proto:m3u8,res,fps"
    const val MEDIA_URL_PRINT_PREFIX = "MEDIA_URL|"
    const val MAX_CLIPBOARD_SCAN_CHARS = 4096
    private const val CONFIG_REJECTED_PREFIX = "Configuración rechazada: "
    private val CLIPBOARD_URL_REGEX = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)

    /**
     * Extracts and normalizes a supported platform or GIF URL from clipboard text.
     * Ignores arbitrary non-media URLs so unrelated copied text does not spam suggestions.
     */
    fun extractSupportedClipboardUrl(rawText: CharSequence?): Pair<String, DetectedPlatform>? {
        val trimmed = rawText?.toString()?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val bounded = if (trimmed.length > MAX_CLIPBOARD_SCAN_CHARS) {
            trimmed.substring(0, MAX_CLIPBOARD_SCAN_CHARS)
        } else {
            trimmed
        }

        val candidate = CLIPBOARD_URL_REGEX.find(bounded)?.value
            ?.trimEnd('.', ',', ';', '!', ')', ']', '"', '\'')
            ?: if (bounded.none { it.isWhitespace() }) {
                bounded.trimEnd('.', ',', ';', '!', ')', ']', '"', '\'')
            } else {
                return null
            }

        val normalized = normalizeUrl(candidate).getOrNull() ?: return null
        val platform = DetectedPlatform.detect(normalized)
        val isSupported = platform == DetectedPlatform.YouTube ||
            platform == DetectedPlatform.Twitter ||
            platform == DetectedPlatform.Instagram ||
            isDirectGifUrl(normalized) ||
            isGifPageHost(normalized)
        return if (isSupported) normalized to platform else null
    }

    class ClipboardSuggestionTracker {
        private var pendingValue: Pair<String, DetectedPlatform>? = null
        private var lastHandledUrl: String? = null

        @Synchronized
        fun pending(): Pair<String, DetectedPlatform>? = pendingValue

        @Synchronized
        fun clearPending() {
            pendingValue = null
        }

        @Synchronized
        fun evaluate(
            clipboardText: CharSequence?,
            currentInputUrl: String,
        ): Pair<String, DetectedPlatform>? {
            val extracted = extractSupportedClipboardUrl(clipboardText) ?: return pendingValue
            val (normalized, _) = extracted
            val currentNorm = normalizeUrl(currentInputUrl).getOrNull()
            if (currentNorm == normalized || lastHandledUrl == normalized) {
                if (pendingValue?.first == normalized) {
                    pendingValue = null
                }
                return pendingValue
            }
            pendingValue = extracted
            return pendingValue
        }

        @Synchronized
        fun accept(): String? {
            val accepted = pendingValue ?: return null
            pendingValue = null
            lastHandledUrl = accepted.first
            return accepted.first
        }

        @Synchronized
        fun dismiss() {
            val current = pendingValue ?: return
            pendingValue = null
            lastHandledUrl = current.first
        }

        @Synchronized
        fun markHandledUrl(rawUrl: String) {
            val normalized = normalizeUrl(rawUrl).getOrNull() ?: return
            if (pendingValue?.first == normalized) {
                pendingValue = null
            }
            lastHandledUrl = normalized
        }
    }

    private val BLOCKED_EXTRA_LONG_FLAGS: List<Pair<String, String>> = listOf(
        "--exec" to "--exe",
        "--exec-before-download" to "--exec-b",
        "--config-locations" to "--conf",
        "--config-location" to "--conf",
        "--batch-file" to "--ba",
        "--ffmpeg-location" to "--ff",
        "--js-runtimes" to "--js",
        "--paths" to "--pat",
        "--output" to "--out",
        "--cookies" to "--cook",
        "--cookies-from-browser" to "--cookies-f",
        "--load-info-json" to "--load-i",
        "--write-info-json" to "--write-i",
        "--print-to-file" to "--print-t",
        "--alias" to "--ali",
        "--plugin-dirs" to "--plu",
        "--use-postprocessor" to "--use-p",
    )

    private val BLOCKED_EXTRA_SHORT_FLAGS = setOf('a', 'P', 'o')

    // Short options in yt-dlp that consume the remainder of the token as their argument value.
    private val VALUE_TAKING_SHORT_FLAGS = setOf('f', 'S', 'r', 'R', 'N', 'I', 'u', 'p', '2', 't')

    private val RATE_LIMIT_REGEX = Regex(
        """^(\d+(?:\.\d+)?)([bkmgt]|kb|mb|gb|tb|kib|mib|gib|tib)?$""",
        RegexOption.IGNORE_CASE,
    )

    private fun parseSafeHttpUri(url: String, httpsOnly: Boolean): URI? {
        if (url.isEmpty() || url.trim() != url || url.any { it.isISOControl() }) return null
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val schemeOk = if (httpsOnly) scheme == "https" else (scheme == "http" || scheme == "https")
        if (!schemeOk || uri.host.isNullOrBlank() || uri.userInfo != null) return null
        return uri
    }

    private fun isTrustedGifCdnHost(hostLower: String): Boolean {
        return hostLower == "tenor.com" ||
            hostLower.endsWith(".tenor.com") ||
            hostLower == "giphy.com" ||
            hostLower.endsWith(".giphy.com") ||
            hostLower == "twimg.com" ||
            hostLower.endsWith(".twimg.com")
    }

    fun isTrustedGifCdnUrl(candidate: String): Boolean {
        val uri = parseSafeHttpUri(candidate, httpsOnly = true) ?: return false
        if (uri.port != -1) return false
        val path = uri.path?.lowercase(Locale.ROOT) ?: return false
        if (!path.endsWith(".gif")) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return isTrustedGifCdnHost(host)
    }

    fun isDirectGifUrl(url: String): Boolean {
        val path = parseSafeHttpUri(url, httpsOnly = false)?.path?.lowercase(Locale.ROOT)
            ?: return false
        return path.endsWith(".gif")
    }

    fun isGifPageHost(url: String): Boolean {
        val host = parseSafeHttpUri(url, httpsOnly = false)?.host?.lowercase(Locale.ROOT)
            ?: return false
        return host == "tenor.com" ||
            host.endsWith(".tenor.com") ||
            host == "giphy.com" ||
            host.endsWith(".giphy.com")
    }

    fun extractGifUrlFromHtml(html: String): String? {
        val regex = Regex("""https://[^"'<>\s\\]+?\.gif(?:\?[^"'<>\s\\]*)?""", RegexOption.IGNORE_CASE)
        return regex.findAll(html)
            .map { it.value }
            .firstOrNull { isTrustedGifCdnUrl(it) }
    }

    fun isTwitterGifUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains("twimg.com/tweet_video/") || lower.contains("/tweet_video/")
    }

    /**
     * Parses a `--print before_dl:MEDIA_URL|%(url)s|%(requested_formats.0.url)s` output line and
     * returns whether the target entry's resolved media URL is a Twitter/X `tweet_video` GIF,
     * or `null` if the line is not a `MEDIA_URL|` marker. Avoids scanning raw JSON (which
     * false-positives on quoted tweets).
     */
    fun parseMediaUrlIsTwitterGif(line: String): Boolean? {
        val trimmed = line.trim()
        if (!trimmed.startsWith(MEDIA_URL_PRINT_PREFIX)) return null
        val payload = trimmed.removePrefix(MEDIA_URL_PRINT_PREFIX)
        return payload.split('|').any { candidate ->
            val part = candidate.trim()
            part.isNotEmpty() &&
                !part.equals("NA", ignoreCase = true) &&
                !part.equals("None", ignoreCase = true) &&
                isTwitterGifUrl(part)
        }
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

        val parsed = DetectedPlatform.parseUriWithDefaultScheme(trimmed)
            ?: return Result.failure(IllegalArgumentException("La URL no es válida: $trimmed"))

        val host = parsed.host?.lowercase(Locale.ROOT)
        if (host.isNullOrBlank() || !host.contains('.')) {
            return Result.failure(
                IllegalArgumentException("La URL no es válida: $trimmed"),
            )
        }

        val isTwitter = DetectedPlatform.isTwitterHost(host)
        val targetHost = if (DetectedPlatform.isTwitterProxyHost(host)) {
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

    private fun hasUnparenthesizedColon(text: String): Boolean {
        var depth = 0
        var i = 0
        while (i < text.length) {
            if (text[i] == '%' && i + 1 < text.length && text[i + 1] == '(') {
                depth += 1
                i += 2
                continue
            }
            when (text[i]) {
                '(' -> if (depth > 0) depth += 1
                ')' -> if (depth > 0) depth -= 1
                ':' -> if (depth == 0) return true
            }
            i += 1
        }
        return false
    }

    fun validateOutputTemplate(raw: String): String? {
        if (raw.any { it.isISOControl() }) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}la plantilla de nombre de archivo contiene caracteres de control no permitidos.",
            )
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed == "." || trimmed == ".." || trimmed.startsWith("-")) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}la plantilla de nombre de archivo no puede empezar con '-' ni ser una ruta especial.",
            )
        }
        if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains("..")) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}la plantilla de nombre de archivo no puede incluir subcarpetas ni '..'.",
            )
        }
        if (
            trimmed.length >= 2 &&
            (trimmed[0] in 'a'..'z' || trimmed[0] in 'A'..'Z') &&
            trimmed[1] == ':'
        ) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}la plantilla de nombre de archivo no puede ser una ruta absoluta.",
            )
        }
        if (hasUnparenthesizedColon(trimmed)) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}la plantilla de nombre de archivo no puede incluir ':' fuera de campos %(...)s.",
            )
        }
        return trimmed
    }

    fun validateRateLimit(raw: String): String? {
        if (raw.any { it.isISOControl() }) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}el límite de velocidad no tiene un formato válido (ej.: 500K o 4.2M).",
            )
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("-") || trimmed.any { it.isWhitespace() }) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}el límite de velocidad no tiene un formato válido (ej.: 500K o 4.2M).",
            )
        }
        val match = RATE_LIMIT_REGEX.matchEntire(trimmed)
            ?: throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}el límite de velocidad no tiene un formato válido (ej.: 500K o 4.2M).",
            )
        val numeric = match.groupValues[1].toDoubleOrNull()
        if (numeric == null || !numeric.isFinite() || numeric <= 0.0) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}el límite de velocidad no tiene un formato válido (ej.: 500K o 4.2M).",
            )
        }
        return trimmed
    }

    fun validateSubtitleLangs(raw: String): String? {
        if (raw.any { it.isISOControl() }) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}los idiomas de subtítulos no tienen un formato válido (ej.: es,en).",
            )
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("-") || trimmed.any { it.isWhitespace() }) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}los idiomas de subtítulos no tienen un formato válido (ej.: es,en).",
            )
        }
        val parts = trimmed.split(',')
        for (part in parts) {
            val valid = part.isNotEmpty() && part.all { ch ->
                ch in 'a'..'z' ||
                    ch in 'A'..'Z' ||
                    ch in '0'..'9' ||
                    ch == '_' ||
                    ch == '-' ||
                    ch == '.' ||
                    ch == '*'
            }
            if (!valid) {
                throw IllegalArgumentException(
                    "${CONFIG_REJECTED_PREFIX}los idiomas de subtítulos contienen caracteres no permitidos (ej.: es,en).",
                )
            }
        }
        return trimmed
    }

    fun validateCookiesFilePath(raw: String?): String? {
        if (raw == null) return null
        if (raw.any { it.isISOControl() }) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}la ruta del archivo de cookies no es válida.",
            )
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("-")) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}la ruta del archivo de cookies no es válida.",
            )
        }
        return trimmed
    }

    private fun findBlockedExtraArg(token: String): String? {
        if (token == "--") return "--"
        if (token == "-") return "-"
        if (token.startsWith("--")) {
            val flagName = token.substringBefore('=').lowercase(Locale.ROOT)
            for ((full, minPrefix) in BLOCKED_EXTRA_LONG_FLAGS) {
                if (flagName == full || (flagName.startsWith(minPrefix) && full.startsWith(flagName))) {
                    return full
                }
            }
            return null
        }
        if (token.startsWith("-")) {
            val shortBody = token.substring(1)
            for (ch in shortBody) {
                if (ch == '=') break
                if (ch in BLOCKED_EXTRA_SHORT_FLAGS) return "-$ch"
                if (ch in VALUE_TAKING_SHORT_FLAGS) break
            }
        }
        return null
    }

    fun validateExtraArgs(raw: String): List<String> {
        if (raw.any { it.isISOControl() && it != '\t' && it != ' ' }) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}los argumentos extra contienen caracteres de control no permitidos.",
            )
        }
        val tokens = splitShellArgs(raw)
        val first = tokens.firstOrNull()
        if (first != null && !first.startsWith("-")) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}los argumentos extra deben comenzar con una opción válida (ej.: --no-mtime).",
            )
        }
        for (token in tokens) {
            val blocked = findBlockedExtraArg(token)
            if (blocked != null) {
                throw IllegalArgumentException(
                    "${CONFIG_REJECTED_PREFIX}la opción '$blocked' no está permitida en los argumentos extra por seguridad.",
                )
            }
        }
        return tokens
    }

    private fun validateDownloadUrl(url: String) {
        val parsed = parseSafeHttpUri(url, httpsOnly = false)
            ?: throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}la URL de descarga no es válida.",
            )
        if (parsed.toString().startsWith("-")) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}la URL de descarga no es válida.",
            )
        }
    }

    private fun validateWorkDirPath(workDirPath: String): String {
        if (workDirPath.isBlank() || workDirPath.any { it.isISOControl() }) {
            throw IllegalArgumentException(
                "${CONFIG_REJECTED_PREFIX}la carpeta temporal de trabajo no es válida.",
            )
        }
        return workDirPath
    }

    fun buildOptions(
        url: String,
        config: DownloadConfig,
        workDirPath: String,
        cookiesFilePath: String? = null,
        overridePlaylistItem: Int? = null,
        preferHlsFallback: Boolean = false,
    ): List<Pair<String, String?>> {
        validateDownloadUrl(url)
        val safeWorkDir = validateWorkDirPath(workDirPath)
        val safeTemplate = validateOutputTemplate(config.outputTemplate)
        val extraArgs = validateExtraArgs(config.extraArgs)
        val safeSubtitleLangs = if (config.downloadSubtitles) {
            validateSubtitleLangs(config.subtitleLangs)
        } else {
            null
        }
        val safeRateLimit = validateRateLimit(config.rateLimit)
        val safeCookiesPath = validateCookiesFilePath(cookiesFilePath)

        val options = mutableListOf<Pair<String, String?>>()

        // Always use explicit `home:` prefix on `-P` so paths containing `:` or leading `-`
        // can never be misinterpreted by yt-dlp as a `-P TYPE:PATH` prefix or CLI flag.
        options.add("-P" to "home:$safeWorkDir")
        if (safeTemplate != null) {
            options.add("-o" to safeTemplate)
        }

        val hasCustomFormatSort = extraArgs.any {
            it == "-S" ||
                it.startsWith("-S=") ||
                it == "--format-sort" ||
                it.startsWith("--format-sort=")
        }

        val sortOrder = if (preferHlsFallback) HLS_FALLBACK_SORT_ORDER else VIDEO_CODEC_SORT_ORDER

        when (config.mode) {
            DownloadMode.VideoAndAudio -> {
                val maxHeight = config.quality.maxHeight
                if (config.videoContainer == VideoContainer.Gif) {
                    val formatExpr = if (preferHlsFallback) {
                        if (maxHeight != null) {
                            "bestvideo[height<=$maxHeight][protocol^=m3u8]/best[height<=$maxHeight][protocol^=m3u8]/bestvideo[height<=$maxHeight]/best[height<=$maxHeight]/best"
                        } else {
                            "bestvideo[protocol^=m3u8]/best[protocol^=m3u8]/bestvideo/best"
                        }
                    } else {
                        if (maxHeight != null) {
                            "bestvideo[height<=$maxHeight]/best[height<=$maxHeight]/best"
                        } else {
                            "bestvideo/best"
                        }
                    }
                    options.add("-f" to formatExpr)
                    options.add("--recode-video" to "gif")
                } else {
                    val preferMp4 =
                        config.videoContainer == VideoContainer.Mp4 ||
                            config.videoContainer == VideoContainer.Auto
                    val formatExpr = if (preferHlsFallback) {
                        if (maxHeight != null) {
                            "bestvideo[height<=$maxHeight][protocol^=m3u8]+bestaudio[protocol^=m3u8]/best[height<=$maxHeight][protocol^=m3u8]/bestvideo[height<=$maxHeight]+bestaudio/best[height<=$maxHeight]/best"
                        } else {
                            "bestvideo[protocol^=m3u8]+bestaudio[protocol^=m3u8]/best[protocol^=m3u8]/bestvideo+bestaudio/best"
                        }
                    } else {
                        when {
                            maxHeight != null && preferMp4 ->
                                "bestvideo[height<=$maxHeight]+bestaudio[ext=m4a]/bestvideo[height<=$maxHeight]+bestaudio/best[height<=$maxHeight]/best"
                            maxHeight != null ->
                                "bestvideo[height<=$maxHeight]+bestaudio/best[height<=$maxHeight]/best"
                            preferMp4 ->
                                "bestvideo+bestaudio[ext=m4a]/bestvideo+bestaudio/best"
                            else ->
                                "bestvideo+bestaudio/best"
                        }
                    }
                    options.add("-f" to formatExpr)
                    if (!hasCustomFormatSort) {
                        options.add("-S" to sortOrder)
                    }
                    val targetExt = config.videoContainer.ext ?: "mp4"
                    options.add("--merge-output-format" to targetExt)
                }
            }

            DownloadMode.AudioOnly -> {
                val formatExpr = if (preferHlsFallback) {
                    "bestaudio[protocol^=m3u8]/bestaudio/best"
                } else {
                    "bestaudio/best"
                }
                options.add("-f" to formatExpr)
                options.add("-x" to null)
                options.add("--audio-format" to config.audioFormat.ytdlpValue)
                options.add("--audio-quality" to "0")
            }

            DownloadMode.VideoOnly -> {
                val maxHeight = config.quality.maxHeight
                val formatExpr = if (preferHlsFallback) {
                    if (maxHeight != null) {
                        "bestvideo[height<=$maxHeight][protocol^=m3u8]/bestvideo[height<=$maxHeight]/bestvideo"
                    } else {
                        "bestvideo[protocol^=m3u8]/bestvideo"
                    }
                } else {
                    if (maxHeight != null) {
                        "bestvideo[height<=$maxHeight]/bestvideo"
                    } else {
                        "bestvideo"
                    }
                }
                options.add("-f" to formatExpr)
                if (config.videoContainer == VideoContainer.Gif) {
                    options.add("--recode-video" to "gif")
                } else {
                    if (!hasCustomFormatSort) {
                        options.add("-S" to sortOrder)
                    }
                    val targetExt = config.videoContainer.ext ?: "mp4"
                    options.add("--remux-video" to targetExt)
                }
            }
        }

        // Download only 1 video by default (prevents Twitter quote-tweets / multi-video posts
        // and Instagram carousels from downloading extra items). Full playlists are only
        // enabled when the user explicitly toggles YouTube playlist downloads.
        val detectedPlatform = DetectedPlatform.detect(url)
        val allowYoutubePlaylist =
            !config.noPlaylist && detectedPlatform == DetectedPlatform.YouTube
        val emitTwitterMediaUrlPrint =
            !allowYoutubePlaylist &&
                detectedPlatform == DetectedPlatform.Twitter &&
                config.mode != DownloadMode.AudioOnly &&
                config.videoContainer != VideoContainer.Gif
        if (overridePlaylistItem != null) {
            options.add("--playlist-items" to overridePlaylistItem.toString())
        } else if (!allowYoutubePlaylist) {
            options.add("--no-playlist" to null)
            options.add("--playlist-items" to "1")
        } else {
            options.add("--no-quiet" to null)
            options.add("--progress" to null)
            options.add("--no-simulate" to null)
            options.add("--print" to "before_dl:ITEM_TITLE|%(title)s")
        }
        if (emitTwitterMediaUrlPrint) {
            options.add("--no-quiet" to null)
            options.add("--progress" to null)
            options.add("--no-simulate" to null)
            options.add("--print" to "before_dl:${MEDIA_URL_PRINT_PREFIX}%(url)s|%(requested_formats.0.url)s")
        }

        if (config.downloadSubtitles) {
            options.add("--write-subs" to null)
            options.add("--write-auto-subs" to null)
            if (safeSubtitleLangs != null) {
                options.add("--sub-langs" to safeSubtitleLangs)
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

        if (safeRateLimit != null) {
            options.add("--limit-rate" to safeRateLimit)
        }

        val hasCustomTrim = extraArgs.any {
            it == "--trim-filenames" || it.startsWith("--trim-filenames=")
        }
        if (!hasCustomTrim) {
            options.add("--trim-filenames" to "180")
        }

        val hasCustomConcurrentFragments = extraArgs.any {
            it == "-N" ||
                it.startsWith("-N=") ||
                (it.startsWith("-N") && it.length > 2 && it[2].isDigit()) ||
                it == "--concurrent-fragments" ||
                it.startsWith("--concurrent-fragments=")
        }
        if (!hasCustomConcurrentFragments) {
            options.add("--concurrent-fragments" to "3")
        }

        val hasCustomSocketTimeout = extraArgs.any {
            it == "--socket-timeout" || it.startsWith("--socket-timeout=")
        }
        if (!hasCustomSocketTimeout) {
            options.add("--socket-timeout" to "20")
        }

        val hasCustomRetries = extraArgs.any {
            it == "-R" ||
                it.startsWith("-R=") ||
                it == "--retries" ||
                it.startsWith("--retries=")
        }
        if (!hasCustomRetries) {
            options.add("--retries" to "3")
        }

        val hasCustomFragmentRetries = extraArgs.any {
            it == "--fragment-retries" || it.startsWith("--fragment-retries=")
        }
        if (!hasCustomFragmentRetries) {
            options.add("--fragment-retries" to "3")
        }

        if (safeCookiesPath != null) {
            options.add("--cookies" to safeCookiesPath)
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
        overridePlaylistItem: Int? = null,
        preferHlsFallback: Boolean = false,
    ): YoutubeDLRequest {
        val builtOptions = buildOptions(
            url = url,
            config = config,
            workDirPath = workDirPath,
            cookiesFilePath = cookiesFilePath,
            overridePlaylistItem = overridePlaylistItem,
            preferHlsFallback = preferHlsFallback,
        )
        val request = YoutubeDLRequest(url)
        for ((flag, value) in builtOptions) {
            if (value != null) {
                request.addOption(flag, value)
            } else {
                request.addOption(flag)
            }
        }
        return request
    }

    data class PlaylistEntry(
        val url: String,
        val title: String?,
    )

    fun isDedicatedYoutubePlaylistUrl(rawUrl: String): Boolean {
        if (DetectedPlatform.detect(rawUrl) != DetectedPlatform.YouTube) return false
        val uri = DetectedPlatform.parseUriWithDefaultScheme(rawUrl) ?: return false
        val path = (uri.rawPath ?: "").trimEnd('/')
        if (path.equals("/playlist", ignoreCase = true)) {
            val params = parseQueryParams(uri.rawQuery)
            val hasList = params.any { (k, v) -> k.equals("list", ignoreCase = true) && v.isNotBlank() }
            val hasVideo = params.any { (k, v) -> k.equals("v", ignoreCase = true) && v.isNotBlank() }
            return hasList && !hasVideo
        }
        return path.startsWith("/browse/VL") || path.startsWith("/browse/OLAK")
    }

    fun hasYoutubePlaylistHint(rawUrl: String): Boolean {
        if (DetectedPlatform.detect(rawUrl) != DetectedPlatform.YouTube) return false
        if (isDedicatedYoutubePlaylistUrl(rawUrl)) return true
        val uri = DetectedPlatform.parseUriWithDefaultScheme(rawUrl) ?: return false
        val params = parseQueryParams(uri.rawQuery)
        if (params.any { (k, v) -> k.equals("list", ignoreCase = true) && v.isNotBlank() }) {
            return true
        }
        val path = uri.rawPath ?: ""
        return path.startsWith("/@") ||
            path.startsWith("/channel/") ||
            path.startsWith("/c/") ||
            path.startsWith("/user/") ||
            path.startsWith("/browse/")
    }

    fun shouldExpandPlaylistUrl(
        rawUrl: String,
        downloadYoutubePlaylist: Boolean,
        asWhatsAppSticker: Boolean = false,
    ): Boolean {
        if (asWhatsAppSticker) return false
        if (DetectedPlatform.detect(rawUrl) != DetectedPlatform.YouTube) return false
        return isDedicatedYoutubePlaylistUrl(rawUrl) ||
            (downloadYoutubePlaylist && hasYoutubePlaylistHint(rawUrl))
    }

    private fun parseQueryParams(rawQuery: String?): List<Pair<String, String>> {
        if (rawQuery.isNullOrBlank()) return emptyList()
        return rawQuery.split('&').mapNotNull { part ->
            if (part.isEmpty()) return@mapNotNull null
            val eq = part.indexOf('=')
            if (eq < 0) part to "" else part.substring(0, eq) to part.substring(eq + 1)
        }
    }

    private fun isMusicYoutubeUrl(rawUrl: String): Boolean {
        val host = DetectedPlatform.parseUriWithDefaultScheme(rawUrl)?.host ?: return false
        return host.equals("music.youtube.com", ignoreCase = true)
    }

    private fun isUnavailablePlaylistTitle(title: String): Boolean {
        return when (title.trim().lowercase(Locale.ROOT)) {
            "[private video]", "[deleted video]", "[unavailable video]" -> true
            else -> false
        }
    }

    /**
     * Pure-Kotlin extractor of top-level string fields from a flat JSON object line
     * (avoids Android `org.json.JSONObject` stub issues in local JVM unit tests).
     */
    private fun extractTopLevelJsonStrings(jsonLine: String): Map<String, String>? {
        val s = jsonLine.trim()
        if (s.length < 2 || s[0] != '{') return null
        val result = HashMap<String, String>()
        var i = 1
        val n = s.length

        fun skipWs() {
            while (i < n && s[i].isWhitespace()) i++
        }

        fun readJsonString(): String? {
            if (i >= n || s[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < n) {
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= n) return null
                        when (val esc = s[i++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > n) return null
                                val code = s.substring(i, i + 4).toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                i += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return null
        }

        fun skipJsonValue(): Boolean {
            skipWs()
            if (i >= n) return false
            when (s[i]) {
                '"' -> return readJsonString() != null
                '{', '[' -> {
                    var depth = 0
                    while (i < n) {
                        when (s[i]) {
                            '"' -> if (readJsonString() == null) return false
                            '{', '[' -> {
                                depth++
                                i++
                            }
                            '}', ']' -> {
                                depth--
                                i++
                                if (depth == 0) return true
                            }
                            else -> i++
                        }
                    }
                    return false
                }
                else -> {
                    while (i < n && s[i] !in charArrayOf(',', '}', ']')) i++
                    return true
                }
            }
        }

        while (i < n) {
            skipWs()
            if (i >= n) break
            if (s[i] == '}') return result
            val key = readJsonString() ?: return null
            skipWs()
            if (i >= n || s[i] != ':') return null
            i++
            skipWs()
            if (i >= n) return null
            if (s[i] == '"') {
                val value = readJsonString() ?: return null
                result[key] = value
            } else {
                if (!skipJsonValue()) return null
            }
            skipWs()
            if (i < n && s[i] == ',') {
                i++
            } else if (i < n && s[i] == '}') {
                return result
            }
        }
        return result
    }

    /**
     * Parses one NDJSON line emitted by `yt-dlp --flat-playlist --dump-json`.
     * Returns `PlaylistEntry to optionalPlaylistTitle` or `null` for unavailable/non-entry lines.
     */
    fun parseFlatPlaylistEntryJson(
        line: String,
        sourceUrl: String,
    ): Pair<PlaylistEntry, String?>? {
        val fields = extractTopLevelJsonStrings(line) ?: return null
        val title = fields["title"]?.trim()?.ifEmpty { null }
        if (title != null && isUnavailablePlaylistTitle(title)) {
            return null
        }

        val id = fields["id"]?.trim()?.ifEmpty { null }
        val httpCandidate = listOfNotNull(fields["webpage_url"], fields["url"])
            .map { it.trim() }
            .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }

        val musicSource = isMusicYoutubeUrl(sourceUrl)
        val rawEntryUrl = if (musicSource) {
            if (id != null) {
                val candidateIsYt = httpCandidate == null ||
                    DetectedPlatform.detect(httpCandidate) == DetectedPlatform.YouTube
                if (candidateIsYt) {
                    "https://music.youtube.com/watch?v=$id"
                } else {
                    httpCandidate
                }
            } else {
                httpCandidate ?: return null
            }
        } else {
            httpCandidate ?: id?.let { "https://www.youtube.com/watch?v=$it" } ?: return null
        }

        val normalizedEntryUrl = normalizeUrl(rawEntryUrl).getOrNull() ?: return null
        val playlistTitle = (fields["playlist_title"] ?: fields["playlist"])
            ?.trim()
            ?.ifEmpty { null }

        return PlaylistEntry(url = normalizedEntryUrl, title = title) to playlistTitle
    }

    fun buildPlaylistProbeOptions(
        url: String,
        cookiesFilePath: String? = null,
    ): List<Pair<String, String?>> {
        validateDownloadUrl(url)
        val safeCookiesPath = validateCookiesFilePath(cookiesFilePath)
        val options = mutableListOf<Pair<String, String?>>(
            "--flat-playlist" to null,
            "--dump-json" to null,
            "--yes-playlist" to null,
            "--no-warnings" to null,
            "--ignore-errors" to null,
            "--socket-timeout" to "20",
        )
        if (safeCookiesPath != null) {
            options.add("--cookies" to safeCookiesPath)
        }
        return options
    }

    fun buildPlaylistExpansionRequest(
        url: String,
        cookiesFilePath: String? = null,
    ): YoutubeDLRequest {
        val options = buildPlaylistProbeOptions(url, cookiesFilePath)
        val request = YoutubeDLRequest(url)
        for ((flag, value) in options) {
            if (value != null) {
                request.addOption(flag, value)
            } else {
                request.addOption(flag)
            }
        }
        return request
    }

    fun classifyDownloadError(logs: List<String>): String {
        val configError = logs.firstOrNull { it.trim().startsWith(CONFIG_REJECTED_PREFIX) }?.trim()
        if (configError != null) {
            return configError
        }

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
            ) -> "Algunos videos requieren cuenta. Iniciá sesión desde Ajustes → Sesión y red."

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
