package io.github.leaandroo.downloadany.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.yausername.youtubedl_android.YoutubeDL
import io.github.leaandroo.downloadany.BuildConfig
import io.github.leaandroo.downloadany.computeMissingRuntimePermissions
import io.github.leaandroo.downloadany.core.CookiesManager
import io.github.leaandroo.downloadany.core.DownloadConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.TreeSet

enum class DiagnosticSeverity(val tag: String, val uiLabel: String) {
    OK("OK", "OK"),
    WARNING("WARN", "AVISO"),
    ERROR("ERROR", "ERROR"),
}

data class DiagnosticCheck(
    val id: String,
    val title: String,
    val severity: DiagnosticSeverity,
    val summary: String,
    val detail: String? = null,
)

data class DiagnosticReport(
    val appVersion: String,
    val osInfo: String,
    val checks: List<DiagnosticCheck>,
)

object HealthDiagnostics {

    private const val STORAGE_ERROR_THRESHOLD_BYTES = 50L * 1024L * 1024L
    private const val STORAGE_WARN_THRESHOLD_BYTES = 250L * 1024L * 1024L
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 5_000
    private const val MAX_RECENT_LOGS = 15

    private val AUTH_HEADER_REGEX = Regex(
        """(?i)\b(authorization\s*:\s*)(bearer|basic)\s+\S+""",
    )
    private val COOKIE_HEADER_REGEX = Regex(
        """(?i)\b((?:set-)?cookie\s*:\s*)[^\r\n]+""",
    )
    private val URL_USERINFO_REGEX = Regex(
        """(?i)(https?://)([^/\s@]+)@""",
    )
    private val URL_QUERY_REGEX = Regex(
        """(?i)(https?://[^\s?#]+)\?([^\s#]+)""",
    )
    private val WINDOWS_USER_PATH_REGEX = Regex(
        """(?i)[a-z]:[\\/]users[\\/][^\\/\s"'()\[\]]+""",
    )
    private val UNIX_HOME_PATH_REGEX = Regex(
        """(?<![A-Za-z0-9_-])(?:/Users/|/home/)[^/\s"'()\[\]:]+""",
    )
    private val ANDROID_STORAGE_PATH_REGEX = Regex(
        """(?:/storage/emulated/\d+|/data/user/\d+)""",
    )

    suspend fun runDiagnostics(
        context: Context,
        config: DownloadConfig,
        engineState: DownloadEngineState,
    ): DiagnosticReport = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val checks = mutableListOf<DiagnosticCheck>()

        currentCoroutineContext().ensureActive()
        checks.add(checkYtDlpAndPython(appContext, engineState))

        currentCoroutineContext().ensureActive()
        checks.add(checkFfmpegAndFfprobe(appContext))

        currentCoroutineContext().ensureActive()
        checks.add(checkQuickJs(appContext))

        currentCoroutineContext().ensureActive()
        checks.add(checkStorageAndOutputFolder(appContext, config))

        currentCoroutineContext().ensureActive()
        checks.add(checkRuntimePermissions(appContext))

        currentCoroutineContext().ensureActive()
        checks.add(checkCookiesStatus(appContext))

        currentCoroutineContext().ensureActive()
        checks.add(
            checkHttpsEndpoint(
                id = "net_github",
                title = "Red · GitHub Releases",
                endpointUrl = "https://api.github.com/repos/Leaandroo/download-any/releases/latest",
                allowGithubRateLimit = true,
            ),
        )

        currentCoroutineContext().ensureActive()
        checks.add(
            checkHttpsEndpoint(
                id = "net_extractor",
                title = "Red · Extractor (YouTube)",
                endpointUrl = "https://www.youtube.com/generate_204",
                allowGithubRateLimit = false,
            ),
        )

        DiagnosticReport(
            appVersion = BuildConfig.VERSION_NAME,
            osInfo = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}",
            checks = checks,
        )
    }

    private fun checkYtDlpAndPython(
        appContext: Context,
        engineState: DownloadEngineState,
    ): DiagnosticCheck {
        val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
        val pythonSo = File(nativeDir, "libpython.so")
        val packagesRoot = File(appContext.noBackupFilesDir, "youtubedl-android/packages")
        val pythonPkg = File(packagesRoot, "python")

        return when (val rt = engineState.runtimeState) {
            is RuntimeState.Failed -> DiagnosticCheck(
                id = "ytdlp",
                title = "yt-dlp y Python",
                severity = DiagnosticSeverity.ERROR,
                summary = "Error al inicializar el motor.",
                detail = rt.message,
            )

            is RuntimeState.Preparing -> DiagnosticCheck(
                id = "ytdlp",
                title = "yt-dlp y Python",
                severity = DiagnosticSeverity.WARNING,
                summary = "El motor todavía se está preparando.",
                detail = null,
            )

            is RuntimeState.Ready -> {
                val version = runCatching { YoutubeDL.getInstance().version(appContext) }
                    .getOrNull()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                val pythonReady = pythonSo.isFile || pythonPkg.isDirectory
                if (version != null && pythonReady) {
                    DiagnosticCheck(
                        id = "ytdlp",
                        title = "yt-dlp y Python",
                        severity = DiagnosticSeverity.OK,
                        summary = "yt-dlp v$version · Python listo",
                        detail = null,
                    )
                } else if (version != null) {
                    DiagnosticCheck(
                        id = "ytdlp",
                        title = "yt-dlp y Python",
                        severity = DiagnosticSeverity.WARNING,
                        summary = "yt-dlp v$version (paquete Python incompleto).",
                        detail = null,
                    )
                } else {
                    DiagnosticCheck(
                        id = "ytdlp",
                        title = "yt-dlp y Python",
                        severity = DiagnosticSeverity.WARNING,
                        summary = "Motor listo, pero no se pudo leer la versión de yt-dlp.",
                        detail = null,
                    )
                }
            }
        }
    }

    private fun checkFfmpegAndFfprobe(appContext: Context): DiagnosticCheck {
        val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
        val ffmpegSo = File(nativeDir, "libffmpeg.so")
        val ffprobeSo = File(nativeDir, "libffprobe.so")
        val packagesRoot = File(appContext.noBackupFilesDir, "youtubedl-android/packages")
        val ffmpegLibDir = File(packagesRoot, "ffmpeg/usr/lib")

        if (!ffmpegSo.isFile) {
            return DiagnosticCheck(
                id = "ffmpeg",
                title = "FFmpeg y FFprobe",
                severity = DiagnosticSeverity.ERROR,
                summary = "Falta libffmpeg.so embebido.",
                detail = null,
            )
        }

        val versionLine = queryFfmpegVersionLine(appContext, ffmpegSo, packagesRoot)
        val ffprobeLabel = if (ffprobeSo.isFile) "FFprobe OK" else "FFprobe no encontrado"
        val severity = if (ffprobeSo.isFile && ffmpegLibDir.isDirectory) {
            DiagnosticSeverity.OK
        } else {
            DiagnosticSeverity.WARNING
        }
        val summary = if (versionLine != null) {
            "$versionLine · $ffprobeLabel"
        } else {
            "FFmpeg embebido disponible · $ffprobeLabel"
        }

        return DiagnosticCheck(
            id = "ffmpeg",
            title = "FFmpeg y FFprobe",
            severity = severity,
            summary = summary,
            detail = if (!ffmpegLibDir.isDirectory) {
                "Las librerías de FFmpeg se extraerán al iniciar la primera conversión."
            } else {
                null
            },
        )
    }

    private fun queryFfmpegVersionLine(
        appContext: Context,
        ffmpegBin: File,
        packagesRoot: File,
    ): String? {
        return runCatching {
            val libDirs = buildList {
                add(File(packagesRoot, "ffmpeg/usr/lib").absolutePath)
                add(File(packagesRoot, "python/usr/lib").absolutePath)
                add(appContext.applicationInfo.nativeLibraryDir)
            }.distinct().joinToString(":")

            val pb = ProcessBuilder(ffmpegBin.absolutePath, "-version").redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = libDirs
            val process = pb.start()
            val text = process.inputStream.bufferedReader().use { it.readLine() }
            runCatching { process.destroy() }
            text?.trim()?.let { line ->
                val idx = line.indexOf(" Copyright")
                if (idx > 0) line.substring(0, idx).trim() else line.take(64)
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun checkQuickJs(appContext: Context): DiagnosticCheck {
        val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
        val qjsSo = File(nativeDir, "libqjs.so")
        val packagesRoot = File(appContext.noBackupFilesDir, "youtubedl-android/packages")
        val qjsPkg = File(packagesRoot, "qjs")
        val available = qjsSo.isFile || qjsPkg.isDirectory

        return if (available) {
            DiagnosticCheck(
                id = "qjs",
                title = "QuickJS",
                severity = DiagnosticSeverity.OK,
                summary = "Intérprete JS embebido disponible.",
                detail = null,
            )
        } else {
            DiagnosticCheck(
                id = "qjs",
                title = "QuickJS",
                severity = DiagnosticSeverity.WARNING,
                summary = "No incluido en esta compilación de Android.",
                detail = "youtubedl-android utiliza el runtime embebido de Python/yt-dlp.",
            )
        }
    }

    private fun checkStorageAndOutputFolder(
        appContext: Context,
        config: DownloadConfig,
    ): DiagnosticCheck {
        val freeBytes = runCatching {
            val probeDir = Environment.getExternalStorageDirectory()
                ?.takeIf { it.exists() }
                ?: appContext.cacheDir
            StatFs(probeDir.absolutePath).availableBytes
        }.getOrNull()

        val (writable, folderDetail) = if (!config.outputTreeUri.isNullOrBlank()) {
            val canWrite = runCatching {
                DocumentFile.fromTreeUri(appContext, Uri.parse(config.outputTreeUri))?.canWrite() == true
            }.getOrDefault(false)
            val label = config.outputFolderLabel?.takeIf { it.isNotBlank() } ?: "Carpeta elegida"
            canWrite to "Destino SAF: $label"
        } else {
            val canWrite = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                true
            } else {
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ) == PackageManager.PERMISSION_GRANTED
            }
            canWrite to "Destino predeterminado: Descargas/Download-Any"
        }

        val (severity, summary) = classifyStorageBytes(writable, freeBytes)
        return DiagnosticCheck(
            id = "storage",
            title = "Carpeta y almacenamiento",
            severity = severity,
            summary = summary,
            detail = folderDetail,
        )
    }

    private fun checkRuntimePermissions(appContext: Context): DiagnosticCheck {
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
                add(Manifest.permission.READ_MEDIA_VIDEO)
                add(Manifest.permission.READ_MEDIA_AUDIO)
                add(Manifest.permission.READ_MEDIA_IMAGES)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            }
            add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val granted = candidates.filter { perm ->
            ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED
        }.toSet()

        val missing = computeMissingRuntimePermissions(
            sdkInt = Build.VERSION.SDK_INT,
            grantedPermissions = granted,
            includeMediaPermissions = true,
        )
        return if (missing.isEmpty()) {
            DiagnosticCheck(
                id = "permissions",
                title = "Permisos de Android",
                severity = DiagnosticSeverity.OK,
                summary = "Todos los permisos recomendados están concedidos.",
                detail = null,
            )
        } else {
            val labels = missing.map { humanizePermissionName(it) }.distinct()
            DiagnosticCheck(
                id = "permissions",
                title = "Permisos de Android",
                severity = DiagnosticSeverity.WARNING,
                summary = "Faltan permisos opcionales (${labels.size}).",
                detail = "Pendientes: ${labels.joinToString(", ")}.",
            )
        }
    }

    internal fun humanizePermissionName(permission: String): String = when (permission) {
        Manifest.permission.POST_NOTIFICATIONS -> "Notificaciones"
        Manifest.permission.READ_MEDIA_VIDEO -> "Videos"
        Manifest.permission.READ_MEDIA_AUDIO -> "Audio"
        Manifest.permission.READ_MEDIA_IMAGES -> "Imágenes"
        Manifest.permission.WRITE_EXTERNAL_STORAGE,
        Manifest.permission.READ_EXTERNAL_STORAGE -> "Almacenamiento"
        else -> permission.substringAfterLast('.')
    }

    private fun checkCookiesStatus(appContext: Context): DiagnosticCheck {
        val file = CookiesManager.cookiesFile(appContext)
        if (!file.isFile) {
            return DiagnosticCheck(
                id = "cookies",
                title = "Cookies y sesión",
                severity = DiagnosticSeverity.OK,
                summary = "Sin cookies guardadas (modo anónimo).",
                detail = "Podés iniciar sesión en Ajustes → Red si un video requiere cuenta.",
            )
        }
        val (count, domains) = inspectNetscapeCookiesFile(file)
        return if (count <= 0) {
            DiagnosticCheck(
                id = "cookies",
                title = "Cookies y sesión",
                severity = DiagnosticSeverity.WARNING,
                summary = "Archivo de cookies presente pero sin entradas válidas.",
                detail = null,
            )
        } else {
            val domainPreview = domains.take(4).joinToString(", ")
            DiagnosticCheck(
                id = "cookies",
                title = "Cookies y sesión",
                severity = DiagnosticSeverity.OK,
                summary = "Sesión activa ($count entradas).",
                detail = domainPreview.takeIf { it.isNotEmpty() }?.let { "Dominios: $it" },
            )
        }
    }

    private fun checkHttpsEndpoint(
        id: String,
        title: String,
        endpointUrl: String,
        allowGithubRateLimit: Boolean,
    ): DiagnosticCheck {
        val startedMs = SystemClock.elapsedRealtime()
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpointUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Download-Any/${BuildConfig.VERSION_NAME}")
            }
            val code = conn.responseCode
            val elapsedMs = (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(0L)
            when {
                code in 200..399 -> DiagnosticCheck(
                    id = id,
                    title = title,
                    severity = DiagnosticSeverity.OK,
                    summary = "HTTPS accesible (HTTP $code · ${elapsedMs} ms).",
                    detail = null,
                )

                allowGithubRateLimit && code == 403 -> DiagnosticCheck(
                    id = id,
                    title = title,
                    severity = DiagnosticSeverity.WARNING,
                    summary = "GitHub accesible con límite temporal (HTTP 403 · ${elapsedMs} ms).",
                    detail = null,
                )

                else -> DiagnosticCheck(
                    id = id,
                    title = title,
                    severity = DiagnosticSeverity.ERROR,
                    summary = "Respuesta inesperada HTTP $code (${elapsedMs} ms).",
                    detail = null,
                )
            }
        } catch (e: Exception) {
            val errMsg = e.message?.trim().orEmpty()
            DiagnosticCheck(
                id = id,
                title = title,
                severity = DiagnosticSeverity.ERROR,
                summary = "Sin conexión HTTPS o tiempo agotado.",
                detail = errMsg.takeIf { it.isNotEmpty() }?.let { redactSensitiveAndPersonalText(it) },
            )
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    internal fun classifyStorageBytes(
        writable: Boolean,
        freeBytes: Long?,
    ): Pair<DiagnosticSeverity, String> {
        if (!writable) {
            return DiagnosticSeverity.ERROR to "Sin permisos de escritura en la carpeta de descargas."
        }
        if (freeBytes == null) {
            return DiagnosticSeverity.OK to "Carpeta escribible (espacio libre no disponible)."
        }
        val human = formatBytesHuman(freeBytes)
        return when {
            freeBytes < STORAGE_ERROR_THRESHOLD_BYTES ->
                DiagnosticSeverity.ERROR to "Espacio crítico disponible: solo $human libres."

            freeBytes < STORAGE_WARN_THRESHOLD_BYTES ->
                DiagnosticSeverity.WARNING to "Carpeta escribible · espacio bajo ($human libres)."

            else ->
                DiagnosticSeverity.OK to "Carpeta escribible · $human libres."
        }
    }

    internal fun formatBytesHuman(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L).toDouble()
        val kib = 1024.0
        val mib = kib * 1024.0
        val gib = mib * 1024.0
        return when {
            safe >= gib -> String.format(Locale.US, "%.1f GB", safe / gib)
            safe >= mib -> String.format(Locale.US, "%.0f MB", safe / mib)
            safe >= kib -> String.format(Locale.US, "%.0f KB", safe / kib)
            else -> "${bytes.coerceAtLeast(0L)} B"
        }
    }

    /**
     * Counts Netscape cookie entries and collects unique root domains WITHOUT ever
     * inspecting or returning cookie names or secret values.
     */
    internal fun inspectNetscapeCookiesFile(file: File): Pair<Int, List<String>> {
        val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
        var count = 0
        val domains = TreeSet<String>()
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#')) continue
            val cols = line.split('\t')
            if (cols.size >= 7) {
                val rawDomain = cols[0].trim().trimStart('.').lowercase(Locale.ROOT)
                if (rawDomain.isNotEmpty()) {
                    count++
                    val parts = rawDomain.split('.').filter { it.isNotEmpty() }
                    val root = if (parts.size >= 2) {
                        "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
                    } else {
                        rawDomain
                    }
                    domains.add(root)
                }
            }
        }
        return count to domains.toList()
    }

    /**
     * Filters tokens, cookies, URL credentials, query parameters, and personal/user paths
     * before exporting a diagnostic report.
     */
    fun redactSensitiveAndPersonalText(input: String): String {
        var text = input
        text = AUTH_HEADER_REGEX.replace(text) { m -> "${m.groupValues[1]}${m.groupValues[2]} [REDACTED]" }
        text = COOKIE_HEADER_REGEX.replace(text) { m -> "${m.groupValues[1]}[REDACTED]" }
        text = URL_USERINFO_REGEX.replace(text) { m -> "${m.groupValues[1]}[REDACTED]@" }
        text = URL_QUERY_REGEX.replace(text) { m -> "${m.groupValues[1]}?[REDACTED]" }
        text = WINDOWS_USER_PATH_REGEX.replace(text, "<USER_DIR>")
        text = UNIX_HOME_PATH_REGEX.replace(text, "<USER_DIR>")
        text = ANDROID_STORAGE_PATH_REGEX.replace(text, "<USER_STORAGE>")
        return text
    }

    fun formatRedactedReport(
        report: DiagnosticReport,
        recentLogs: List<String>,
    ): String = buildString {
        appendLine("=== Download Any · Reporte de diagnóstico (v${report.appVersion}) ===")
        appendLine("Sistema: ${report.osInfo}")
        appendLine()
        appendLine("Chequeos:")
        for (check in report.checks) {
            appendLine(
                "- [${check.severity.tag}] ${check.title}: " +
                    redactSensitiveAndPersonalText(check.summary),
            )
            val detail = check.detail?.trim().orEmpty()
            if (detail.isNotEmpty()) {
                appendLine("    ${redactSensitiveAndPersonalText(detail)}")
            }
        }

        val tailLogs = recentLogs
            .asSequence()
            .filter { it.isNotBlank() }
            .toList()
            .takeLast(MAX_RECENT_LOGS)
            .map { redactSensitiveAndPersonalText(it) }

        appendLine()
        if (tailLogs.isEmpty()) {
            appendLine("Logs recientes: (sin registros en esta sesión)")
        } else {
            appendLine("Logs recientes (últimos ${tailLogs.size}):")
            for (entry in tailLogs) {
                appendLine("  $entry")
            }
        }
    }.trimEnd()
}
