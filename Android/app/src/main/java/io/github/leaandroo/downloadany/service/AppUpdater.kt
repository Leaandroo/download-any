package io.github.leaandroo.downloadany.service

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

fun parseSemver(raw: String): Triple<Int, Int, Int>? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null

    val withoutPrefix = if (trimmed.startsWith('v', ignoreCase = true)) {
        trimmed.substring(1)
    } else {
        trimmed
    }

    val core = withoutPrefix
        .substringBefore('-')
        .substringBefore('+')
        .trim()
    if (core.isEmpty()) return null

    val parts = core.split('.')
    if (parts.size !in 2..3) return null

    val major = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
    val minor = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
    val patch = if (parts.size == 3) {
        parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
    } else {
        0
    }

    return Triple(major, minor, patch)
}

fun isNewerVersion(current: String, remote: String): Boolean {
    val currentSemver = parseSemver(current) ?: return false
    val remoteSemver = parseSemver(remote) ?: return false

    if (remoteSemver.first != currentSemver.first) {
        return remoteSemver.first > currentSemver.first
    }
    if (remoteSemver.second != currentSemver.second) {
        return remoteSemver.second > currentSemver.second
    }
    return remoteSemver.third > currentSemver.third
}

fun parseDotVersion(raw: String): List<Int>? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null

    val withoutPrefix = if (trimmed.startsWith('v', ignoreCase = true)) {
        trimmed.substring(1)
    } else {
        trimmed
    }

    val core = withoutPrefix
        .substringBefore('-')
        .substringBefore('+')
        .trim()
    if (core.isEmpty()) return null

    val parts = core.split('.')
    if (parts.size < 2) return null

    val parsed = ArrayList<Int>(parts.size)
    for (part in parts) {
        val number = part.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        parsed.add(number)
    }
    return parsed
}

fun isNewerYtDlpVersion(current: String, remote: String): Boolean {
    val currentParts = parseDotVersion(current) ?: return false
    val remoteParts = parseDotVersion(remote) ?: return false

    val maxLen = maxOf(currentParts.size, remoteParts.size)
    for (i in 0 until maxLen) {
        val cur = currentParts.getOrElse(i) { 0 }
        val rem = remoteParts.getOrElse(i) { 0 }
        if (rem != cur) {
            return rem > cur
        }
    }
    return false
}

fun parseSha256ForAsset(sumsText: String, assetName: String): String? {
    val target = assetName.trim()
    if (target.isEmpty()) return null

    for (rawLine in sumsText.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#")) continue

        val splitIndex = line.indexOfFirst { it.isWhitespace() }
        if (splitIndex <= 0) continue

        val hash = line.substring(0, splitIndex).trim()
        if (hash.length != 64 || !hash.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            continue
        }

        val fileToken = line.substring(splitIndex)
            .trim()
            .removePrefix("*")
            .removePrefix("./")

        if (fileToken == target || fileToken.substringAfterLast('/') == target) {
            return hash.lowercase(Locale.ROOT)
        }
    }

    return null
}

sealed class AppUpdateCheckResult {
    data class UpToDate(val currentVersion: String) : AppUpdateCheckResult()
    data class ApkDownloaded(val version: String, val apkPath: String) : AppUpdateCheckResult()
    data class ManualDownload(val version: String, val releaseUrl: String) : AppUpdateCheckResult()
}

object AppUpdater {

    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/Leaandroo/download-any/releases/latest"
    private const val FALLBACK_RELEASE_URL =
        "https://github.com/Leaandroo/download-any/releases/latest"
    private const val USER_AGENT = "download-any-android"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val CHECK_CONNECT_TIMEOUT_MS = 8_000
    private const val CHECK_READ_TIMEOUT_MS = 8_000

    private data class ReleaseAsset(
        val name: String,
        val downloadUrl: String,
    )

    suspend fun checkForAppUpdate(currentVersion: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val tagName = fetchLatestReleaseTag(LATEST_RELEASE_URL) ?: return@runCatching null
            if (isNewerVersion(currentVersion, tagName)) tagName else null
        }.getOrNull()
    }

    internal fun fetchLatestReleaseTag(urlString: String): String? {
        val responseText = fetchText(
            urlString = urlString,
            acceptHeader = "application/vnd.github+json",
            connectTimeoutMs = CHECK_CONNECT_TIMEOUT_MS,
            readTimeoutMs = CHECK_READ_TIMEOUT_MS,
        )
        val releaseJson = JSONObject(responseText)
        return releaseJson.optString("tag_name").trim().ifEmpty { null }
    }

    fun checkAndDownloadApk(
        context: Context,
        currentVersion: String,
        onLog: (String) -> Unit,
    ): AppUpdateCheckResult {
        onLog("Consultando última versión de la app en GitHub...")

        val responseText = fetchText(
            urlString = LATEST_RELEASE_URL,
            acceptHeader = "application/vnd.github+json",
        )
        val releaseJson = JSONObject(responseText)
        val tagName = releaseJson.optString("tag_name").trim()
        val htmlUrl = releaseJson.optString("html_url").trim().ifEmpty { FALLBACK_RELEASE_URL }

        if (tagName.isEmpty()) {
            throw IOException("GitHub no devolvió un número de versión válido.")
        }

        if (!isNewerVersion(currentVersion, tagName)) {
            onLog("La app ya está en la última versión (v$currentVersion).")
            return AppUpdateCheckResult.UpToDate(currentVersion)
        }

        val assets = mutableListOf<ReleaseAsset>()
        val assetsArray = releaseJson.optJSONArray("assets")
        if (assetsArray != null) {
            for (i in 0 until assetsArray.length()) {
                val item = assetsArray.optJSONObject(i) ?: continue
                val name = item.optString("name").trim()
                val downloadUrl = item.optString("browser_download_url").trim()
                if (name.isNotEmpty() && downloadUrl.isNotEmpty()) {
                    assets.add(ReleaseAsset(name = name, downloadUrl = downloadUrl))
                }
            }
        }

        val apkAssets = assets.filter { it.name.lowercase(Locale.ROOT).endsWith(".apk") }
        val chosenApk = apkAssets.firstOrNull {
            it.name.lowercase(Locale.ROOT).contains("android")
        } ?: apkAssets.firstOrNull()

        if (chosenApk == null) {
            onLog("Nueva versión $tagName disponible en GitHub (sin APK adjunto).")
            return AppUpdateCheckResult.ManualDownload(
                version = tagName,
                releaseUrl = htmlUrl,
            )
        }

        val updatesDir = File(context.cacheDir, "updates")
        if (!updatesDir.exists() && !updatesDir.mkdirs()) {
            throw IOException("No se pudo crear la carpeta temporal de actualizaciones.")
        }

        updatesDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".apk", ignoreCase = true) }
            ?.forEach { it.delete() }

        val safeTag = tagName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val apkFile = File(updatesDir, "download-any-$safeTag.apk")

        onLog("Descargando ${chosenApk.name}...")
        try {
            downloadToFile(chosenApk.downloadUrl, apkFile)

            val shaAsset = assets.firstOrNull {
                it.name.equals("SHA256SUMS.txt", ignoreCase = true)
            }
            if (shaAsset != null) {
                onLog("Verificando integridad SHA-256...")
                val sumsText = fetchText(
                    urlString = shaAsset.downloadUrl,
                    acceptHeader = "text/plain",
                )
                val expectedSha = parseSha256ForAsset(sumsText, chosenApk.name)
                if (expectedSha != null) {
                    val actualSha = computeSha256(apkFile)
                    if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                        apkFile.delete()
                        throw IOException(
                            "La verificación SHA-256 falló para ${chosenApk.name}.",
                        )
                    }
                    onLog("Integridad SHA-256 verificada correctamente.")
                }
            }
        } catch (e: Exception) {
            apkFile.delete()
            throw e
        }

        onLog("Actualización $tagName descargada y lista para instalar.")
        return AppUpdateCheckResult.ApkDownloaded(
            version = tagName,
            apkPath = apkFile.absolutePath,
        )
    }

    fun createInstallIntent(context: Context, apkPath: String): Intent {
        val apkFile = File(apkPath)
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun openConnection(
        urlString: String,
        acceptHeader: String?,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
    ): HttpURLConnection {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            if (acceptHeader != null) {
                setRequestProperty("Accept", acceptHeader)
            }
        }
        return conn
    }

    private fun fetchText(
        urlString: String,
        acceptHeader: String?,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
    ): String {
        val conn = openConnection(urlString, acceptHeader, connectTimeoutMs, readTimeoutMs)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("Error HTTP $code al consultar actualizaciones.")
            }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadToFile(urlString: String, destination: File) {
        val conn = openConnection(urlString, "application/octet-stream")
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("Error HTTP $code al descargar el APK.")
            }
            conn.inputStream.use { input ->
                destination.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
