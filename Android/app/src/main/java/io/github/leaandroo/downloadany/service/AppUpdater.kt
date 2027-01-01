package io.github.leaandroo.downloadany.service

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

private const val DEFAULT_FALLBACK_RELEASE_URL =
    "https://github.com/Leaandroo/download-any/releases/latest"
private const val REPO_RELEASES_PATH_PREFIX = "/leaandroo/download-any/releases"

private fun isValidSha256Hex(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

private fun parseNumericVersionParts(raw: String): List<Int>? {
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

internal sealed class SemverPrereleaseId : Comparable<SemverPrereleaseId> {
    data class Numeric(val value: Long) : SemverPrereleaseId()
    data class AlphaNum(val value: String) : SemverPrereleaseId()

    override fun compareTo(other: SemverPrereleaseId): Int = when (this) {
        is Numeric -> when (other) {
            is Numeric -> value.compareTo(other.value)
            is AlphaNum -> -1
        }

        is AlphaNum -> when (other) {
            is Numeric -> 1
            is AlphaNum -> value.compareTo(other.value)
        }
    }
}

internal data class ParsedSemver(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val prerelease: List<SemverPrereleaseId> = emptyList(),
) : Comparable<ParsedSemver> {
    override fun compareTo(other: ParsedSemver): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)

        val selfEmpty = prerelease.isEmpty()
        val otherEmpty = other.prerelease.isEmpty()
        if (selfEmpty && otherEmpty) return 0
        if (selfEmpty) return 1
        if (otherEmpty) return -1

        val minSize = minOf(prerelease.size, other.prerelease.size)
        for (i in 0 until minSize) {
            val cmp = prerelease[i].compareTo(other.prerelease[i])
            if (cmp != 0) return cmp
        }
        return prerelease.size.compareTo(other.prerelease.size)
    }
}

internal fun parseSemverFull(raw: String): ParsedSemver? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null

    val withoutPrefix = if (trimmed.startsWith('v', ignoreCase = true)) {
        trimmed.substring(1)
    } else {
        trimmed
    }

    val withoutBuild = withoutPrefix.substringBefore('+').trim()
    if (withoutBuild.isEmpty()) return null

    val dashIdx = withoutBuild.indexOf('-')
    val core = if (dashIdx >= 0) withoutBuild.substring(0, dashIdx).trim() else withoutBuild
    val rawPrerelease = if (dashIdx >= 0) withoutBuild.substring(dashIdx + 1).trim() else null

    if (core.isEmpty()) return null
    val parts = core.split('.')
    if (parts.size !in 2..3) return null

    val numbers = ArrayList<Int>(3)
    for (part in parts) {
        val number = part.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        numbers.add(number)
    }

    val prereleaseIds = if (rawPrerelease != null) {
        if (rawPrerelease.isEmpty()) return null
        val segments = rawPrerelease.split('.')
        val parsedIds = ArrayList<SemverPrereleaseId>(segments.size)
        for (segment in segments) {
            if (segment.isEmpty()) return null
            if (!segment.all { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' || it == '-' }) {
                return null
            }
            val id = if (segment.all { it in '0'..'9' }) {
                segment.toLongOrNull()?.let { SemverPrereleaseId.Numeric(it) }
                    ?: SemverPrereleaseId.AlphaNum(segment)
            } else {
                SemverPrereleaseId.AlphaNum(segment)
            }
            parsedIds.add(id)
        }
        parsedIds
    } else {
        emptyList()
    }

    return ParsedSemver(
        major = numbers[0],
        minor = numbers[1],
        patch = numbers.getOrElse(2) { 0 },
        prerelease = prereleaseIds,
    )
}

fun parseSemver(raw: String): Triple<Int, Int, Int>? {
    val parts = parseNumericVersionParts(raw) ?: return null
    if (parts.size > 3) return null
    return Triple(parts[0], parts[1], parts.getOrElse(2) { 0 })
}

fun isNewerVersion(current: String, remote: String): Boolean {
    val currentSemver = parseSemverFull(current) ?: return false
    val remoteSemver = parseSemverFull(remote) ?: return false
    return remoteSemver > currentSemver
}

fun parseDotVersion(raw: String): List<Int>? = parseNumericVersionParts(raw)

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
        if (!isValidSha256Hex(hash)) {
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

internal fun requireHttpsUrl(urlString: String): URL {
    val trimmed = urlString.trim()
    if (trimmed.isEmpty() || trimmed != urlString || trimmed.any { it.code < 0x20 || it.code == 0x7F }) {
        throw IOException("URL de actualización inválida o vacía.")
    }
    val parsed = URL(trimmed)
    if (!parsed.protocol.equals("https", ignoreCase = true)) {
        throw IOException("Se rechazó una URL no HTTPS para actualización: $trimmed")
    }
    if (parsed.host.isNullOrBlank()) {
        throw IOException("La URL HTTPS de actualización no contiene un host válido: $trimmed")
    }
    if (!parsed.userInfo.isNullOrEmpty()) {
        throw IOException("Se rechazó una URL de actualización con credenciales incrustadas.")
    }
    return parsed
}

internal fun validateGitHubReleaseUrl(rawUrl: String?): Result<String> =
    AppUpdater.validateGitHubReleaseUrl(rawUrl)

internal fun isTrustedGitHubReleaseUrl(rawUrl: String?): Boolean =
    AppUpdater.isTrustedGitHubReleaseUrl(rawUrl)

internal fun validateInstallableApkFile(apkPath: String?): Result<File> =
    AppUpdater.validateInstallableApkFile(apkPath)

internal fun sanitizeGitHubReleaseUrl(
    rawUrl: String?,
    fallback: String = DEFAULT_FALLBACK_RELEASE_URL,
): String = AppUpdater.validateGitHubReleaseUrl(rawUrl).getOrDefault(fallback)

internal fun verifySha256FailClosed(
    sumsText: String?,
    assetName: String,
    actualSha256: String,
): Result<String> {
    if (sumsText.isNullOrBlank()) {
        return Result.failure(
            IOException("SHA256SUMS.txt está ausente o vacío. Actualización cancelada por seguridad."),
        )
    }
    val expectedSha = parseSha256ForAsset(sumsText, assetName)
        ?: return Result.failure(
            IOException("SHA256SUMS.txt no contiene el hash SHA-256 de $assetName. Actualización cancelada por seguridad."),
        )

    val normalizedActual = actualSha256.trim()
    if (!isValidSha256Hex(normalizedActual)) {
        return Result.failure(
            IOException("El hash SHA-256 calculado para $assetName no es válido."),
        )
    }

    val lowerActual = normalizedActual.lowercase(Locale.ROOT)
    if (lowerActual != expectedSha) {
        return Result.failure(
            IOException(
                "La verificación SHA-256 falló para $assetName (esperado $expectedSha, obtenido $lowerActual).",
            ),
        )
    }

    return Result.success(lowerActual)
}

internal data class ApkSigningIdentity(
    val packageName: String?,
    val currentSignerDigests: Set<String>,
    val historySignerDigests: Set<String> = currentSignerDigests,
    val hasMultipleSigners: Boolean = false,
)

internal fun verifyApkSigningIdentity(
    expectedPackageName: String,
    installed: ApkSigningIdentity,
    archive: ApkSigningIdentity,
): Result<Unit> {
    if (expectedPackageName.isBlank()) {
        return Result.failure(IOException("El nombre de paquete esperado no puede estar vacío."))
    }
    if (archive.packageName != expectedPackageName) {
        return Result.failure(
            IOException(
                "El APK descargado pertenece a un paquete distinto (${archive.packageName ?: "desconocido"}).",
            ),
        )
    }
    if (installed.currentSignerDigests.isEmpty() || archive.currentSignerDigests.isEmpty()) {
        return Result.failure(
            IOException("No se pudieron verificar los certificados de firma del APK."),
        )
    }
    if (installed.currentSignerDigests.any { !isValidSha256Hex(it.trim()) } ||
        archive.currentSignerDigests.any { !isValidSha256Hex(it.trim()) }
    ) {
        return Result.failure(
            IOException("Se detectó un certificado de firma con formato SHA-256 inválido."),
        )
    }

    val installedCurrent = installed.currentSignerDigests
        .map { it.trim().lowercase(Locale.ROOT) }
        .toSet()
    val archiveCurrent = archive.currentSignerDigests
        .map { it.trim().lowercase(Locale.ROOT) }
        .toSet()
    val archiveHistory = archive.historySignerDigests
        .mapNotNull { digest ->
            val trimmed = digest.trim()
            if (isValidSha256Hex(trimmed)) trimmed.lowercase(Locale.ROOT) else null
        }
        .toSet()

    val isMultiSigner = installed.hasMultipleSigners ||
        archive.hasMultipleSigners ||
        installedCurrent.size > 1 ||
        archiveCurrent.size > 1

    if (isMultiSigner) {
        return if (archiveCurrent == installedCurrent) {
            Result.success(Unit)
        } else {
            Result.failure(
                IOException("El conjunto de firmas digitales del APK descargado no coincide con la app instalada."),
            )
        }
    }

    if (archiveCurrent == installedCurrent || installedCurrent.single() in archiveHistory) {
        return Result.success(Unit)
    }

    return Result.failure(
        IOException("La firma digital del APK descargado no coincide con la app instalada."),
    )
}

sealed class AppUpdateCheckResult {
    data object UpToDate : AppUpdateCheckResult()
    data class ApkDownloaded(val version: String, val apkPath: String) : AppUpdateCheckResult()
    data class ManualDownload(val version: String, val releaseUrl: String) : AppUpdateCheckResult()
}

object AppUpdater {

    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/Leaandroo/download-any/releases/latest"
    private const val FALLBACK_RELEASE_URL = DEFAULT_FALLBACK_RELEASE_URL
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
        try {
            val tagName = fetchLatestReleaseTagCancellable(LATEST_RELEASE_URL)
                ?: return@withContext null
            if (isNewerVersion(currentVersion, tagName)) tagName else null
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    internal suspend fun fetchLatestReleaseTagCancellable(urlString: String): String? {
        val responseText = fetchTextCancellable(
            urlString = urlString,
            acceptHeader = "application/vnd.github+json",
            connectTimeoutMs = CHECK_CONNECT_TIMEOUT_MS,
            readTimeoutMs = CHECK_READ_TIMEOUT_MS,
        )
        val releaseJson = JSONObject(responseText)
        return releaseJson.optString("tag_name").trim().ifEmpty { null }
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

    suspend fun checkAndDownloadApk(
        context: Context,
        currentVersion: String,
        onLog: (String) -> Unit,
    ): AppUpdateCheckResult {
        onLog("Consultando última versión de la app en GitHub...")

        val responseText = fetchTextCancellable(
            urlString = LATEST_RELEASE_URL,
            acceptHeader = "application/vnd.github+json",
        )
        val releaseJson = JSONObject(responseText)
        val tagName = releaseJson.optString("tag_name").trim()
        val htmlUrl = sanitizeGitHubReleaseUrl(
            rawUrl = releaseJson.optString("html_url"),
            fallback = FALLBACK_RELEASE_URL,
        )

        if (tagName.isEmpty()) {
            throw IOException("GitHub no devolvió un número de versión válido.")
        }

        if (!isNewerVersion(currentVersion, tagName)) {
            onLog("La app ya está en la última versión (v$currentVersion).")
            return AppUpdateCheckResult.UpToDate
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

        val shaAsset = assets.firstOrNull {
            it.name.equals("SHA256SUMS.txt", ignoreCase = true)
        } ?: throw IOException(
            "La release $tagName no incluye SHA256SUMS.txt. Actualización cancelada por seguridad.",
        )

        requireHttpsUrl(shaAsset.downloadUrl)
        requireHttpsUrl(chosenApk.downloadUrl)

        onLog("Descargando SHA256SUMS.txt para verificar integridad...")
        val sumsText = fetchTextCancellable(
            urlString = shaAsset.downloadUrl,
            acceptHeader = "text/plain",
        )
        if (parseSha256ForAsset(sumsText, chosenApk.name) == null) {
            throw IOException(
                "SHA256SUMS.txt no contiene el hash SHA-256 de ${chosenApk.name}. Actualización cancelada por seguridad.",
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
            downloadToFileCancellable(chosenApk.downloadUrl, apkFile)

            onLog("Verificando integridad SHA-256...")
            val actualSha = computeSha256(apkFile)
            verifySha256FailClosed(sumsText, chosenApk.name, actualSha).getOrThrow()
            onLog("Integridad SHA-256 verificada correctamente.")

            onLog("Verificando firma digital del APK...")
            verifyDownloadedApkSignature(context, apkFile)
            onLog("Firma digital del APK verificada correctamente.")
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

    private fun verifyDownloadedApkSignature(context: Context, apkFile: File) {
        val packageManager = context.packageManager
        val expectedPackage = context.packageName
        val installedInfo = getPackageSigningInfo(packageManager, expectedPackage)
        val archiveInfo = getArchiveSigningInfo(packageManager, apkFile.absolutePath)
            ?: run {
                apkFile.delete()
                throw IOException(
                    "El APK descargado no coincide con el paquete o la firma digital oficial de Download Any.",
                )
            }

        val verification = verifyApkSigningIdentity(
            expectedPackageName = expectedPackage,
            installed = extractSigningIdentity(installedInfo),
            archive = extractSigningIdentity(archiveInfo),
        )
        if (verification.isFailure) {
            apkFile.delete()
            throw IOException(
                "El APK descargado no coincide con el paquete o la firma digital oficial de Download Any.",
                verification.exceptionOrNull(),
            )
        }
    }

    private fun getPackageSigningInfo(
        packageManager: PackageManager,
        packageName: String,
    ): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
        }

    private fun getArchiveSigningInfo(
        packageManager: PackageManager,
        apkPath: String,
    ): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageArchiveInfo(
                apkPath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNATURES)
        }

    private fun extractSigningIdentity(packageInfo: PackageInfo): ApkSigningIdentity {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = packageInfo.signingInfo
            if (signingInfo != null) {
                if (signingInfo.hasMultipleSigners()) {
                    val current = signingInfo.apkContentsSigners
                        .orEmpty()
                        .map(::sha256SignatureDigest)
                        .toSet()
                    return ApkSigningIdentity(
                        packageName = packageInfo.packageName,
                        currentSignerDigests = current,
                        historySignerDigests = current,
                        hasMultipleSigners = true,
                    )
                } else {
                    val current = signingInfo.apkContentsSigners
                        .orEmpty()
                        .map(::sha256SignatureDigest)
                        .toSet()
                    val history = signingInfo.signingCertificateHistory
                        .orEmpty()
                        .map(::sha256SignatureDigest)
                        .toSet()
                        .ifEmpty { current }
                    return ApkSigningIdentity(
                        packageName = packageInfo.packageName,
                        currentSignerDigests = current,
                        historySignerDigests = history,
                        hasMultipleSigners = false,
                    )
                }
            }
            return ApkSigningIdentity(
                packageName = packageInfo.packageName,
                currentSignerDigests = emptySet(),
                historySignerDigests = emptySet(),
                hasMultipleSigners = false,
            )
        }

        @Suppress("DEPRECATION")
        val legacyDigests = packageInfo.signatures
            .orEmpty()
            .map(::sha256SignatureDigest)
            .toSet()
        return ApkSigningIdentity(
            packageName = packageInfo.packageName,
            currentSignerDigests = legacyDigests,
            historySignerDigests = legacyDigests,
            hasMultipleSigners = legacyDigests.size > 1,
        )
    }

    private fun sha256SignatureDigest(signature: Signature): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
        return digest.joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    fun validateGitHubReleaseUrl(rawUrl: String?): Result<String> {
        if (rawUrl.isNullOrEmpty() ||
            rawUrl.trim() != rawUrl ||
            rawUrl.any { it.code < 0x20 || it.code == 0x7F || it.isWhitespace() || Character.isISOControl(it) }
        ) {
            return Result.failure(
                IllegalArgumentException("La URL de actualización está vacía o contiene caracteres inválidos."),
            )
        }

        if (rawUrl.contains('\\')) {
            return Result.failure(
                IllegalArgumentException("La URL de actualización contiene barras invertidas no permitidas."),
            )
        }

        if (!rawUrl.startsWith("https://", ignoreCase = true)) {
            return Result.failure(
                IllegalArgumentException("Solo se permiten URLs HTTPS oficiales de GitHub."),
            )
        }

        val afterScheme = rawUrl.substring(8)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val rawAuthority = if (authorityEnd == -1) afterScheme else afterScheme.substring(0, authorityEnd)
        if (rawAuthority.isEmpty() || rawAuthority.contains('@')) {
            return Result.failure(
                IllegalArgumentException("La URL de actualización contiene una autoridad inválida o credenciales incrustadas."),
            )
        }
        if (!rawAuthority.equals("github.com", ignoreCase = true) &&
            !rawAuthority.equals("github.com:443", ignoreCase = true)
        ) {
            return Result.failure(
                IllegalArgumentException("La URL de actualización debe apuntar exactamente a github.com (puerto estándar HTTPS)."),
            )
        }

        val uri = try {
            URI(rawUrl)
        } catch (e: URISyntaxException) {
            return Result.failure(
                IllegalArgumentException("La URL de actualización tiene un formato inválido.", e),
            )
        }

        if (!uri.scheme.equals("https", ignoreCase = true)) {
            return Result.failure(
                IllegalArgumentException("Solo se permiten URLs HTTPS oficiales de GitHub."),
            )
        }
        if (uri.rawUserInfo != null || uri.userInfo != null) {
            return Result.failure(
                IllegalArgumentException("Se rechazó una URL de actualización con credenciales incrustadas."),
            )
        }
        if (!uri.host.equals("github.com", ignoreCase = true)) {
            return Result.failure(
                IllegalArgumentException("La URL de actualización no corresponde a github.com."),
            )
        }
        if (uri.port != -1 && uri.port != 443) {
            return Result.failure(
                IllegalArgumentException("La URL de actualización utiliza un puerto no estándar."),
            )
        }

        val rawPath = uri.rawPath.orEmpty()
        val lowerRawPath = rawPath.lowercase(Locale.ROOT)
        if (lowerRawPath.contains("%2f") ||
            lowerRawPath.contains("%5c") ||
            lowerRawPath.contains("%2e")
        ) {
            return Result.failure(
                IllegalArgumentException("La ruta de la URL de actualización contiene secuencias codificadas no permitidas."),
            )
        }
        if (rawPath.split('/').any { it == "." || it == ".." }) {
            return Result.failure(
                IllegalArgumentException("La ruta de la URL de actualización no puede contener segmentos relativos."),
            )
        }

        val normalizedPath = uri.normalize().rawPath.orEmpty().lowercase(Locale.ROOT)
        val isRepoReleasesPath = normalizedPath == REPO_RELEASES_PATH_PREFIX ||
            normalizedPath.startsWith("$REPO_RELEASES_PATH_PREFIX/")
        if (!isRepoReleasesPath) {
            return Result.failure(
                IllegalArgumentException(
                    "La URL de actualización no pertenece a las releases oficiales de Download Any en GitHub.",
                ),
            )
        }

        return Result.success(rawUrl)
    }

    fun isTrustedGitHubReleaseUrl(rawUrl: String?): Boolean =
        validateGitHubReleaseUrl(rawUrl).isSuccess

    fun validateInstallableApkFile(apkPath: String?): Result<File> {
        val trimmed = apkPath?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return Result.failure(
                IOException("No se encontró el archivo APK de actualización. Volvé a descargar la actualización."),
            )
        }
        val apkFile = File(trimmed)
        if (!apkFile.isFile) {
            return Result.failure(
                IOException("El archivo de actualización ya no existe en la caché. Volvé a buscar actualizaciones para descargarlo de nuevo."),
            )
        }
        return Result.success(apkFile)
    }

    fun createInstallIntent(context: Context, apkPath: String): Intent {
        val apkFile = validateInstallableApkFile(apkPath).getOrThrow()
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
        val validatedUrl = requireHttpsUrl(urlString)
        val conn = (validatedUrl.openConnection() as HttpURLConnection).apply {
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

    private suspend fun fetchTextCancellable(
        urlString: String,
        acceptHeader: String?,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
    ): String {
        val conn = openConnection(urlString, acceptHeader, connectTimeoutMs, readTimeoutMs)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching { conn.disconnect() }
            }
        }
        try {
            val code = conn.responseCode
            if (!conn.url.protocol.equals("https", ignoreCase = true)) {
                throw IOException("Se rechazó una redirección no HTTPS al consultar actualizaciones.")
            }
            if (code !in 200..299) {
                throw IOException("Error HTTP $code al consultar actualizaciones.")
            }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            cancelHandle?.dispose()
            conn.disconnect()
        }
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
            if (!conn.url.protocol.equals("https", ignoreCase = true)) {
                throw IOException("Se rechazó una redirección no HTTPS al consultar actualizaciones.")
            }
            if (code !in 200..299) {
                throw IOException("Error HTTP $code al consultar actualizaciones.")
            }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun downloadToFileCancellable(urlString: String, destination: File) {
        val conn = openConnection(urlString, "application/octet-stream")
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching { conn.disconnect() }
            }
        }
        try {
            val code = conn.responseCode
            if (!conn.url.protocol.equals("https", ignoreCase = true)) {
                throw IOException("Se rechazó una redirección no HTTPS al descargar el APK.")
            }
            if (code !in 200..299) {
                throw IOException("Error HTTP $code al descargar el APK.")
            }
            conn.inputStream.use { input ->
                destination.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        } finally {
            cancelHandle?.dispose()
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
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }
}
