package io.github.leaandroo.downloadany.core

import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.Locale
import java.util.UUID

data class DownloadHistoryItem(
    val id: String,
    val uriString: String,
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val downloadedAtMillis: Long,
)

sealed class OpenTargetResult<out T> {
    data class Ready<T>(val uri: T) : OpenTargetResult<T>()
    data class FileNotFound(val message: String) : OpenTargetResult<Nothing>()
    data class InvalidUri(val message: String) : OpenTargetResult<Nothing>()
    data class ProviderError(val message: String, val cause: Throwable? = null) : OpenTargetResult<Nothing>()
}

/**
 * Lists and manages media files from the user's selected downloads folder
 * (either the SAF folder chosen in Settings, or `Download/DownloadAny` by default),
 * while maintaining a persistent, fail-closed manifest (`managed_downloads.json`)
 * of app-owned files so auto-delete never removes pre-existing personal files.
 */
object DownloadHistoryStore {

    internal const val MAX_ITEMS = 500
    internal const val DOWNLOADS_SUBFOLDER = "DownloadAny"
    internal const val DEFAULT_DOWNLOADS_DIRECTORY = "Download"
    internal const val MEDIA_STORE_RELATIVE_PATH_COLUMN = "relative_path"
    internal const val SCOPED_STORAGE_MIN_SDK = 29 // Build.VERSION_CODES.Q
    internal const val FILE_PROVIDER_SUFFIX = ".fileprovider"
    private const val MANAGED_MANIFEST_FILE_NAME = "managed_downloads.json"
    private const val MANIFEST_VERSION = 1
    private val PART_FRAG_REGEX = Regex("""\.part-frag\d*(?:\.|$)""")

    private val lock = Any()

    @RequiresApi(Build.VERSION_CODES.Q)
    private object Api29SecurityHelper {
        fun isRecoverable(err: Throwable): Boolean = err is RecoverableSecurityException
    }

    internal enum class StorageMutationOperation {
        DELETE,
        RENAME,
    }

    internal fun shouldUseFileSystemFallback(sdkInt: Int): Boolean {
        return sdkInt < SCOPED_STORAGE_MIN_SDK
    }

    private fun normalizeManagedRelativeBasePath(
        folderName: String,
        downloadsDirectory: String,
    ): String {
        val cleanDownloads = downloadsDirectory.trim().replace('\\', '/').trim('/')
        val cleanFolder = folderName.trim().replace('\\', '/').trim('/')
        return when {
            cleanDownloads.isEmpty() -> cleanFolder
            cleanFolder.isEmpty() -> cleanDownloads
            else -> "$cleanDownloads/$cleanFolder"
        }
    }

    internal fun buildMediaStoreRelativePathSelection(
        folderName: String = DOWNLOADS_SUBFOLDER,
        downloadsDirectory: String = DEFAULT_DOWNLOADS_DIRECTORY,
    ): Pair<String, Array<String>> {
        val basePath = normalizeManagedRelativeBasePath(folderName, downloadsDirectory)
        val selection =
            "($MEDIA_STORE_RELATIVE_PATH_COLUMN = ? OR $MEDIA_STORE_RELATIVE_PATH_COLUMN = ? OR $MEDIA_STORE_RELATIVE_PATH_COLUMN LIKE ?)"
        val selectionArgs = arrayOf(
            "$basePath/",
            basePath,
            "$basePath/%",
        )
        return selection to selectionArgs
    }

    internal fun matchesManagedRelativePath(
        relativePath: String?,
        folderName: String = DOWNLOADS_SUBFOLDER,
        downloadsDirectory: String = DEFAULT_DOWNLOADS_DIRECTORY,
    ): Boolean {
        if (relativePath.isNullOrBlank()) return false
        val basePath = normalizeManagedRelativeBasePath(folderName, downloadsDirectory)
        if (basePath.isEmpty()) return false

        val normalized = relativePath
            .trim()
            .replace('\\', '/')
            .trimStart('/')
        if (normalized.isEmpty()) return false

        val segments = normalized.split('/')
        if (segments.any { it == ".." }) return false

        val normalizedLower = normalized.lowercase(Locale.ROOT)
        val baseLower = basePath.lowercase(Locale.ROOT)
        return normalizedLower == baseLower ||
            normalizedLower == "$baseLower/" ||
            normalizedLower.startsWith("$baseLower/")
    }

    internal fun formatStorageMutationError(
        operation: StorageMutationOperation,
        isRecoverableSecurity: Boolean,
        isSecurityException: Boolean,
        fallbackDetail: String? = null,
    ): String {
        return when {
            isRecoverableSecurity -> when (operation) {
                StorageMutationOperation.DELETE ->
                    "Android requiere permiso adicional para borrar este archivo porque no pertenece a esta instalación de la app. Borralo desde el gestor de archivos."
                StorageMutationOperation.RENAME ->
                    "Android requiere permiso adicional para renombrar este archivo porque no pertenece a esta instalación de la app. Renombralo desde el gestor de archivos."
            }

            isSecurityException -> when (operation) {
                StorageMutationOperation.DELETE ->
                    "Sin permiso para borrar este archivo desde la app."
                StorageMutationOperation.RENAME ->
                    "Sin permiso para renombrar este archivo desde la app."
            }

            else -> fallbackDetail?.takeIf { it.isNotBlank() } ?: when (operation) {
                StorageMutationOperation.DELETE -> "No se pudo borrar el archivo."
                StorageMutationOperation.RENAME -> "No se pudo renombrar el archivo."
            }
        }
    }

    private fun isRecoverableSecurityError(err: Throwable): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            Api29SecurityHelper.isRecoverable(err)
    }

    private fun mapStorageMutationException(
        err: Throwable,
        operation: StorageMutationOperation,
    ): IllegalStateException {
        val isRecoverable = isRecoverableSecurityError(err)
        val isSecurity = isRecoverable || err is SecurityException
        val message = formatStorageMutationError(
            operation = operation,
            isRecoverableSecurity = isRecoverable,
            isSecurityException = isSecurity,
            fallbackDetail = err.localizedMessage,
        )
        return IllegalStateException(message, err)
    }

    internal data class ManagedDownloadEntry(
        val key: String,
        val uriString: String,
        val recordedAtMillis: Long,
    )

    private sealed class ManifestLoadResult {
        data class Loaded(val entries: LinkedHashMap<String, ManagedDownloadEntry>) : ManifestLoadResult()
        data object Missing : ManifestLoadResult()
        data object Corrupt : ManifestLoadResult()
    }

    private object JsonNull

    private class SimpleJsonParser(private val input: String) {
        private var pos = 0

        fun parseRoot(): Any? {
            val value = parseValue() ?: return null
            skipWhitespace()
            return if (pos == input.length) value else null
        }

        private fun skipWhitespace() {
            while (pos < input.length) {
                when (input[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= input.length) return null
            return when (input[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                '-', in '0'..'9' -> parseNumber()
                't' -> if (input.startsWith("true", pos)) {
                    pos += 4
                    true
                } else {
                    null
                }
                'f' -> if (input.startsWith("false", pos)) {
                    pos += 5
                    false
                } else {
                    null
                }
                'n' -> if (input.startsWith("null", pos)) {
                    pos += 4
                    JsonNull
                } else {
                    null
                }
                else -> null
            }
        }

        private fun parseObject(): Map<String, Any>? {
            if (pos >= input.length || input[pos] != '{') return null
            pos++
            skipWhitespace()
            val map = LinkedHashMap<String, Any>()
            if (pos < input.length && input[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseString() ?: return null
                skipWhitespace()
                if (pos >= input.length || input[pos] != ':') return null
                pos++
                val value = parseValue() ?: return null
                map[key] = value
                skipWhitespace()
                if (pos >= input.length) return null
                when (input[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> return null
                }
            }
        }

        private fun parseArray(): List<Any>? {
            if (pos >= input.length || input[pos] != '[') return null
            pos++
            skipWhitespace()
            val list = ArrayList<Any>()
            if (pos < input.length && input[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                val value = parseValue() ?: return null
                list.add(value)
                skipWhitespace()
                if (pos >= input.length) return null
                when (input[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> return null
                }
            }
        }

        private fun parseString(): String? {
            if (pos >= input.length || input[pos] != '"') return null
            pos++
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch.code < 0x20 -> return null
                    ch == '\\' -> {
                        if (pos >= input.length) return null
                        when (input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) return null
                                val hex = input.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: return null
                                pos += 4
                                sb.append(code.toChar())
                            }
                            else -> return null
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            return null
        }

        private fun parseNumber(): Number? {
            val start = pos
            if (pos < input.length && input[pos] == '-') pos++
            if (pos >= input.length) return null
            if (input[pos] == '0') {
                pos++
            } else if (input[pos] in '1'..'9') {
                while (pos < input.length && input[pos] in '0'..'9') pos++
            } else {
                return null
            }

            var isFloat = false
            if (pos < input.length && input[pos] == '.') {
                isFloat = true
                pos++
                val fracStart = pos
                while (pos < input.length && input[pos] in '0'..'9') pos++
                if (pos == fracStart) return null
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                val expStart = pos
                while (pos < input.length && input[pos] in '0'..'9') pos++
                if (pos == expStart) return null
            }

            val raw = input.substring(start, pos)
            return if (isFloat) raw.toDoubleOrNull() else raw.toLongOrNull()
        }
    }

    private fun escapeJsonString(value: String): String = buildString(value.length + 8) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    private fun serializeManifestJson(entries: Map<String, ManagedDownloadEntry>): String {
        val sorted = entries.values.sortedBy { it.key }
        return buildString {
            append("{\n  \"version\": ")
            append(MANIFEST_VERSION)
            append(",\n  \"entries\": [")
            sorted.forEachIndexed { index, entry ->
                if (index > 0) append(',')
                append("\n    {\"key\":")
                append(escapeJsonString(entry.key))
                append(",\"uri\":")
                append(escapeJsonString(entry.uriString))
                append(",\"recordedAtMillis\":")
                append(entry.recordedAtMillis)
                append('}')
            }
            if (sorted.isNotEmpty()) append('\n')
            append("  ]\n}\n")
        }
    }

    private fun parseManifestJson(raw: String): LinkedHashMap<String, ManagedDownloadEntry>? {
        val root = SimpleJsonParser(raw).parseRoot() as? Map<*, *> ?: return null
        val version = root["version"] as? Long ?: return null
        if (version != MANIFEST_VERSION.toLong()) return null
        val rawEntries = root["entries"] as? List<*> ?: return null

        val result = LinkedHashMap<String, ManagedDownloadEntry>(rawEntries.size)
        for (item in rawEntries) {
            val map = item as? Map<*, *> ?: return null
            val key = (map["key"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val uri = map["uri"] as? String ?: return null
            val recordedAtMillis = (map["recordedAtMillis"] as? Long)
                ?.takeIf { it >= 0L }
                ?: return null
            result[key] = ManagedDownloadEntry(
                key = key,
                uriString = uri,
                recordedAtMillis = recordedAtMillis,
            )
        }
        return result
    }

    /**
     * Pure-Kotlin canonical key for matching an app-exported URI against a folder scan URI:
     * - MediaStore URIs (`content://media/.../<id>`) normalize to `"media:<id>"` so inserts
     *   under `MediaStore.Downloads` match later queries under `MediaStore.Video.Media` / Audio / Images.
     * - `file://` URIs normalize via canonical path to `"file:<canonicalPath>"`.
     * - SAF and other `content://` URIs normalize to `"uri:<trimmedUri>"`.
     */
    internal fun canonicalManagedKey(uriString: String): String? {
        val trimmed = uriString.trim()
        if (trimmed.isEmpty()) return null

        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.startsWith("content://media/")) {
            val withoutQuery = trimmed.substringBefore('#').substringBefore('?').trimEnd('/')
            val lastSegment = withoutQuery.substringAfterLast('/')
            if (lastSegment.isNotEmpty() && lastSegment.all { it in '0'..'9' }) {
                return "media:$lastSegment"
            }
            return "uri:$trimmed"
        }

        if (lower.startsWith("file:")) {
            val file = runCatching { File(URI(trimmed)) }.getOrNull()
                ?: runCatching { URI(trimmed).path }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let(::File)
                ?: run {
                    val prefixLen = if (lower.startsWith("file://")) 7 else 5
                    val rawPath = trimmed.substring(prefixLen)
                        .substringBefore('#')
                        .substringBefore('?')
                    if (rawPath.isBlank()) null else File(rawPath)
                }
                ?: return null
            val canonicalPath = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
            return "file:$canonicalPath"
        }

        return "uri:$trimmed"
    }

    private fun manifestFile(context: Context): File {
        return File(context.applicationContext.filesDir, MANAGED_MANIFEST_FILE_NAME)
    }

    private fun loadManifestLocked(manifestFile: File): ManifestLoadResult {
        if (!manifestFile.exists()) {
            return ManifestLoadResult.Missing
        }
        val raw = runCatching { manifestFile.readText(Charsets.UTF_8) }
            .getOrElse { return ManifestLoadResult.Corrupt }
        val entries = parseManifestJson(raw) ?: return ManifestLoadResult.Corrupt
        return ManifestLoadResult.Loaded(entries)
    }

    private fun writeManifestAtomicallyLocked(
        manifestFile: File,
        entries: Map<String, ManagedDownloadEntry>,
    ): Boolean {
        val parent = manifestFile.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) {
            return false
        }
        val payload = serializeManifestJson(entries).toByteArray(Charsets.UTF_8)
        val tmpFile = File(parent, ".${manifestFile.name}.tmp.${UUID.randomUUID()}")
        return try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(payload)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (tmpFile.renameTo(manifestFile)) {
                true
            } else {
                // Windows JVM fallback when destination already exists; Linux/Android replaces atomically above.
                val backupFile = File(parent, ".${manifestFile.name}.bak.${UUID.randomUUID()}")
                val movedOld = !manifestFile.exists() || manifestFile.renameTo(backupFile)
                if (movedOld && tmpFile.renameTo(manifestFile)) {
                    if (backupFile.exists()) {
                        backupFile.delete()
                    }
                    true
                } else {
                    if (backupFile.exists() && !manifestFile.exists()) {
                        backupFile.renameTo(manifestFile)
                    }
                    tmpFile.delete()
                    false
                }
            }
        } catch (_: Exception) {
            tmpFile.delete()
            false
        }
    }

    internal fun loadManagedKeysFromFile(manifestFile: File): Set<String> {
        return synchronized(lock) {
            when (val loaded = loadManifestLocked(manifestFile)) {
                is ManifestLoadResult.Loaded -> loaded.entries.keys.toSet()
                ManifestLoadResult.Missing,
                ManifestLoadResult.Corrupt,
                -> emptySet()
            }
        }
    }

    internal fun registerManagedDownloadsInFile(
        manifestFile: File,
        uriStrings: Collection<String>,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        val pairs = uriStrings.mapNotNull { uri ->
            val key = canonicalManagedKey(uri) ?: return@mapNotNull null
            key to uri.trim()
        }
        if (pairs.isEmpty()) return

        synchronized(lock) {
            val entries = when (val loaded = loadManifestLocked(manifestFile)) {
                is ManifestLoadResult.Loaded -> loaded.entries
                ManifestLoadResult.Missing -> LinkedHashMap()
                ManifestLoadResult.Corrupt -> {
                    manifestFile.parentFile?.let { parent ->
                        val backup = File(parent, "${manifestFile.name}.corrupt.$nowMillis")
                        runCatching { manifestFile.renameTo(backup) }
                    }
                    LinkedHashMap()
                }
            }
            for ((key, uri) in pairs) {
                entries[key] = ManagedDownloadEntry(
                    key = key,
                    uriString = uri,
                    recordedAtMillis = nowMillis.coerceAtLeast(0L),
                )
            }
            writeManifestAtomicallyLocked(manifestFile, entries)
        }
    }

    internal fun registerManagedDownloadInFile(
        manifestFile: File,
        uriString: String,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        registerManagedDownloadsInFile(manifestFile, listOf(uriString), nowMillis)
    }

    internal fun renameManagedDownloadInFile(
        manifestFile: File,
        oldUriString: String,
        newUriString: String,
    ) {
        val oldKey = canonicalManagedKey(oldUriString) ?: return
        renameManagedDownloadKeyInFile(manifestFile, oldKey, newUriString)
    }

    private fun renameManagedDownloadKeyInFile(
        manifestFile: File,
        oldKey: String?,
        newUriString: String,
    ) {
        if (oldKey.isNullOrEmpty()) return
        val newKey = canonicalManagedKey(newUriString) ?: return

        synchronized(lock) {
            val loaded = loadManifestLocked(manifestFile) as? ManifestLoadResult.Loaded ?: return
            val existing = loaded.entries.remove(oldKey) ?: return
            loaded.entries[newKey] = existing.copy(
                key = newKey,
                uriString = newUriString.trim(),
            )
            writeManifestAtomicallyLocked(manifestFile, loaded.entries)
        }
    }

    internal fun removeManagedDownloadsInFile(
        manifestFile: File,
        uriStrings: Collection<String>,
    ) {
        val keys = uriStrings.mapNotNull(::canonicalManagedKey)
        removeManagedKeysInFile(manifestFile, keys)
    }

    internal fun removeManagedDownloadInFile(
        manifestFile: File,
        uriString: String,
    ) {
        removeManagedDownloadsInFile(manifestFile, listOf(uriString))
    }

    private fun removeManagedKeysInFile(
        manifestFile: File,
        keys: Collection<String>,
    ) {
        if (keys.isEmpty()) return

        synchronized(lock) {
            val loaded = loadManifestLocked(manifestFile) as? ManifestLoadResult.Loaded ?: return
            var changed = false
            for (key in keys) {
                if (loaded.entries.remove(key) != null) {
                    changed = true
                }
            }
            if (changed) {
                writeManifestAtomicallyLocked(manifestFile, loaded.entries)
            }
        }
    }

    fun registerManagedDownload(context: Context, uriString: String) {
        registerManagedDownloadInFile(manifestFile(context), uriString)
    }

    fun registerManagedDownloads(context: Context, uriStrings: Collection<String>) {
        registerManagedDownloadsInFile(manifestFile(context), uriStrings)
    }

    internal fun fileProviderAuthority(packageName: String): String =
        "$packageName$FILE_PROVIDER_SUFFIX"

    private fun extractUriScheme(uriString: String): String? {
        val colonIdx = uriString.indexOf(':')
        if (colonIdx <= 0) return null
        val scheme = uriString.substring(0, colonIdx)
        val first = scheme[0]
        if (first !in 'a'..'z' && first !in 'A'..'Z') return null
        for (i in 1 until scheme.length) {
            val ch = scheme[i]
            val valid = (ch in 'a'..'z') ||
                (ch in 'A'..'Z') ||
                (ch in '0'..'9') ||
                ch == '+' || ch == '-' || ch == '.'
            if (!valid) return null
        }
        return scheme
    }

    private fun decodePercentUtf8(raw: String): String {
        if (!raw.contains('%')) return raw
        val out = ByteArrayOutputStream(raw.length)
        var i = 0
        var literalStart = 0
        while (i < raw.length) {
            if (raw[i] == '%' && i + 2 < raw.length) {
                val hi = Character.digit(raw[i + 1], 16)
                val lo = Character.digit(raw[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    if (i > literalStart) {
                        out.write(raw.substring(literalStart, i).toByteArray(Charsets.UTF_8))
                    }
                    out.write((hi shl 4) or lo)
                    i += 3
                    literalStart = i
                    continue
                }
            }
            i++
        }
        if (literalStart < raw.length) {
            out.write(raw.substring(literalStart).toByteArray(Charsets.UTF_8))
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun normalizeWindowsDrivePath(path: String): String {
        return if (
            File.separatorChar == '\\' &&
            path.length >= 3 &&
            path[0] == '/' &&
            path[1].isLetter() &&
            path[2] == ':'
        ) {
            path.substring(1)
        } else {
            path
        }
    }

    internal fun resolveFileFromFileUri(uriString: String): File? {
        val trimmed = uriString.trim()
        if (!trimmed.startsWith("file:", ignoreCase = true)) return null

        val parsedUri = runCatching { URI(trimmed) }.getOrNull()
        if (parsedUri != null && parsedUri.scheme.equals("file", ignoreCase = true)) {
            if (!parsedUri.rawAuthority.isNullOrEmpty()) return null
            val fromStdUri = runCatching { File(parsedUri) }.getOrNull()
            if (fromStdUri != null) {
                return fromStdUri.takeUnless { it.path.contains('\u0000') }
            }
            val path = parsedUri.path
            if (!path.isNullOrBlank() && !path.contains('\u0000')) {
                return File(normalizeWindowsDrivePath(path))
            }
            return null
        }

        val rawRest = trimmed.substring(5)
        val rawPath = when {
            rawRest.startsWith("///") -> rawRest.substring(2)
            rawRest.startsWith("//") -> return null
            rawRest.startsWith("/") -> rawRest
            else -> return null
        }
        val decoded = decodePercentUtf8(rawPath)
        if (decoded.isBlank() || decoded.contains('\u0000')) return null
        return File(normalizeWindowsDrivePath(decoded))
    }

    internal fun <T> resolveOpenTarget(
        uriString: String,
        parseDirectUri: (String) -> T?,
        provideFileUri: (File) -> T,
    ): OpenTargetResult<T> {
        val trimmed = uriString.trim()
        if (trimmed.isEmpty()) {
            return OpenTargetResult.InvalidUri(
                "No se pudo abrir el archivo: la ubicación es inválida.",
            )
        }

        val scheme = extractUriScheme(trimmed)
            ?: return OpenTargetResult.InvalidUri(
                "No se pudo abrir el archivo: la ubicación es inválida.",
            )

        if (scheme.equals("file", ignoreCase = true)) {
            val file = resolveFileFromFileUri(trimmed)
                ?: return OpenTargetResult.InvalidUri(
                    "No se pudo abrir el archivo: la ruta del archivo es inválida.",
                )

            if (!file.exists() || !file.isFile) {
                return OpenTargetResult.FileNotFound(
                    "El archivo ya no existe en el dispositivo.",
                )
            }

            return try {
                OpenTargetResult.Ready(provideFileUri(file))
            } catch (e: Exception) {
                OpenTargetResult.ProviderError(
                    message = "No se pudo abrir el archivo desde esta ubicación.",
                    cause = e,
                )
            }
        }

        if (!scheme.equals("content", ignoreCase = true)) {
            return OpenTargetResult.InvalidUri(
                "No se pudo abrir este tipo de ubicación de archivo.",
            )
        }

        if (
            !trimmed.startsWith("content://", ignoreCase = true) ||
            trimmed.length <= "content://".length
        ) {
            return OpenTargetResult.InvalidUri(
                "No se pudo abrir el archivo: la ubicación es inválida.",
            )
        }

        val parsed = runCatching { parseDirectUri(trimmed) }.getOrNull()
            ?: return OpenTargetResult.InvalidUri(
                "No se pudo abrir el archivo: la ubicación es inválida.",
            )

        return OpenTargetResult.Ready(parsed)
    }

    fun resolveOpenUri(context: Context, uriString: String): OpenTargetResult<Uri> {
        val appContext = context.applicationContext ?: context
        val authority = fileProviderAuthority(appContext.packageName)
        return resolveOpenTarget(
            uriString = uriString,
            parseDirectUri = { raw ->
                runCatching { Uri.parse(raw) }.getOrNull()
            },
            provideFileUri = { file ->
                FileProvider.getUriForFile(appContext, authority, file)
            },
        )
    }

    fun formatFileSize(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            safe < 1024L * 1024L * 1024L -> {
                String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            }
            else -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
        }
    }

    fun sanitizeNewFileName(rawInput: String, currentFileName: String): Result<String> {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(
                IllegalArgumentException("Ingresá un nombre para el archivo."),
            )
        }

        if (
            trimmed.contains('/') ||
            trimmed.contains('\\') ||
            trimmed.contains("..") ||
            trimmed.contains('\u0000')
        ) {
            return Result.failure(
                IllegalArgumentException("El nombre no puede contener barras ni \"..\"."),
            )
        }

        if (trimmed == ".") {
            return Result.failure(
                IllegalArgumentException("El nombre del archivo no es válido."),
            )
        }

        val currentDot = currentFileName.lastIndexOf('.')
        val originalExt = if (currentDot > 0 && currentDot < currentFileName.length - 1) {
            currentFileName.substring(currentDot + 1)
        } else {
            ""
        }

        val inputDot = trimmed.lastIndexOf('.')
        val hasInputExt = inputDot > 0 && inputDot < trimmed.length - 1

        val finalName = if (!hasInputExt && originalExt.isNotEmpty()) {
            val stem = trimmed.trimEnd('.')
            if (stem.isEmpty()) {
                return Result.failure(
                    IllegalArgumentException("El nombre del archivo no es válido."),
                )
            }
            "$stem.$originalExt"
        } else {
            trimmed
        }

        return Result.success(finalName)
    }

    internal fun orderAndLimitDownloads(
        items: List<DownloadHistoryItem>,
        maxItems: Int? = MAX_ITEMS,
    ): List<DownloadHistoryItem> {
        val sorted = items.sortedByDescending { it.downloadedAtMillis }
        return when {
            maxItems == null -> sorted
            maxItems <= 0 -> emptyList()
            else -> sorted.take(maxItems)
        }
    }

    fun listDownloadsInFolder(
        context: Context,
        outputTreeUri: String,
        maxItems: Int? = MAX_ITEMS,
    ): List<DownloadHistoryItem> {
        synchronized(lock) {
            val found = scanFolderForMedia(context.applicationContext, outputTreeUri)
            return orderAndLimitDownloads(found, maxItems)
        }
    }

    fun rename(
        context: Context,
        item: DownloadHistoryItem,
        newNameRaw: String,
    ): Result<DownloadHistoryItem> {
        val finalName = sanitizeNewFileName(newNameRaw, item.fileName).getOrElse { err ->
            return Result.failure(err)
        }

        if (finalName == item.fileName) {
            return Result.success(item)
        }

        return synchronized(lock) {
            val oldKey = canonicalManagedKey(item.uriString)
            val result = if (item.uriString.startsWith("file://")) {
                renameFileUri(item, finalName)
            } else {
                renameContentUri(context, item, finalName)
            }
            result.onSuccess { renamed ->
                renameManagedDownloadKeyInFile(
                    manifestFile = manifestFile(context),
                    oldKey = oldKey,
                    newUriString = renamed.uriString,
                )
            }
        }
    }

    fun delete(context: Context, item: DownloadHistoryItem): Result<Unit> {
        return synchronized(lock) {
            val key = canonicalManagedKey(item.uriString)
            val result = deleteItemWithoutManifestUpdate(context, item)
            result.onSuccess {
                if (key != null) {
                    removeManagedKeysInFile(manifestFile(context), listOf(key))
                }
            }
        }
    }

    private fun deleteItemWithoutManifestUpdate(
        context: Context,
        item: DownloadHistoryItem,
    ): Result<Unit> {
        return if (item.uriString.startsWith("file://")) {
            deleteFileUri(item)
        } else {
            deleteContentUri(context, item)
        }
    }

    fun filterExpiredItems(
        items: List<DownloadHistoryItem>,
        maxAgeMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): List<DownloadHistoryItem> {
        if (maxAgeMillis <= 0L) return emptyList()
        return items.filter { item ->
            item.downloadedAtMillis > 0L && (nowMillis - item.downloadedAtMillis) >= maxAgeMillis
        }
    }

    internal fun filterExpiredManagedItems(
        items: List<DownloadHistoryItem>,
        managedKeys: Set<String>,
        maxAgeMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): List<DownloadHistoryItem> {
        if (maxAgeMillis <= 0L || managedKeys.isEmpty()) return emptyList()
        return filterExpiredItems(items, maxAgeMillis, nowMillis).filter { item ->
            val key = canonicalManagedKey(item.uriString)
            key != null && key in managedKeys
        }
    }

    internal fun countExpiredManagedWithScanner(
        manifestFile: File,
        maxAgeMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
        listAllDownloads: () -> List<DownloadHistoryItem>,
    ): Int {
        if (maxAgeMillis <= 0L) return 0
        val managedKeys = loadManagedKeysFromFile(manifestFile)
        if (managedKeys.isEmpty()) return 0
        val all = listAllDownloads()
        return filterExpiredManagedItems(all, managedKeys, maxAgeMillis, nowMillis).size
    }

    internal fun cleanupExpiredWithScanner(
        manifestFile: File,
        maxAgeMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
        listAllDownloads: () -> List<DownloadHistoryItem>,
        deleteItem: (DownloadHistoryItem) -> Result<Unit>,
    ): Int {
        if (maxAgeMillis <= 0L) return 0
        val managedKeys = loadManagedKeysFromFile(manifestFile)
        if (managedKeys.isEmpty()) return 0

        val all = listAllDownloads()
        val expired = filterExpiredManagedItems(all, managedKeys, maxAgeMillis, nowMillis)
        var deletedCount = 0
        val deletedKeys = ArrayList<String>()
        for (item in expired) {
            val key = canonicalManagedKey(item.uriString)
            val deleted = deleteItem(item)
            if (deleted.isSuccess) {
                deletedCount += 1
                if (key != null) {
                    deletedKeys.add(key)
                }
            }
        }
        if (deletedKeys.isNotEmpty()) {
            removeManagedKeysInFile(manifestFile, deletedKeys)
        }
        return deletedCount
    }

    private fun deleteResolvedFileUri(item: DownloadHistoryItem): Result<Unit> {
        val file = resolveFileFromFileUri(item.uriString)
            ?: return Result.failure(IllegalStateException("Ruta de archivo inválida."))
        if (file.exists() && !file.delete()) {
            return Result.failure(IllegalStateException("No se pudo borrar el archivo."))
        }
        return Result.success(Unit)
    }

    internal fun countExpiredManagedInDirectory(
        dir: File,
        manifestFile: File,
        maxAgeMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): Int {
        return countExpiredManagedWithScanner(
            manifestFile = manifestFile,
            maxAgeMillis = maxAgeMillis,
            nowMillis = nowMillis,
            listAllDownloads = {
                listDownloadsInDirectory(
                    dir = dir,
                    maxItems = null,
                    nowMillis = nowMillis,
                )
            },
        )
    }

    internal fun cleanupExpiredInDirectory(
        dir: File,
        manifestFile: File,
        maxAgeMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): Int {
        return cleanupExpiredWithScanner(
            manifestFile = manifestFile,
            maxAgeMillis = maxAgeMillis,
            nowMillis = nowMillis,
            listAllDownloads = {
                listDownloadsInDirectory(
                    dir = dir,
                    maxItems = null,
                    nowMillis = nowMillis,
                )
            },
            deleteItem = { item ->
                synchronized(lock) {
                    deleteResolvedFileUri(item)
                }
            },
        )
    }

    fun countExpiredManaged(
        context: Context,
        outputTreeUri: String,
        maxAgeMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): Int {
        val appContext = context.applicationContext
        return countExpiredManagedWithScanner(
            manifestFile = manifestFile(appContext),
            maxAgeMillis = maxAgeMillis,
            nowMillis = nowMillis,
            listAllDownloads = {
                listDownloadsInFolder(
                    context = appContext,
                    outputTreeUri = outputTreeUri,
                    maxItems = null,
                )
            },
        )
    }

    fun cleanupExpired(
        context: Context,
        outputTreeUri: String,
        maxAgeMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): Int {
        val appContext = context.applicationContext
        return cleanupExpiredWithScanner(
            manifestFile = manifestFile(appContext),
            maxAgeMillis = maxAgeMillis,
            nowMillis = nowMillis,
            listAllDownloads = {
                listDownloadsInFolder(
                    context = appContext,
                    outputTreeUri = outputTreeUri,
                    maxItems = null,
                )
            },
            deleteItem = { item ->
                synchronized(lock) {
                    deleteItemWithoutManifestUpdate(appContext, item)
                }
            },
        )
    }

    internal fun isTempDownloadArtifact(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".part") ||
            PART_FRAG_REGEX.containsMatchIn(lower) ||
            lower.endsWith(".ytdl") ||
            lower.endsWith(".temp") ||
            lower.contains(".temp.")
    }

    private fun isSupportedMediaFileName(name: String, mimeType: String?): Boolean {
        if (name.isBlank() || name.startsWith(".")) return false
        val lower = name.lowercase(Locale.ROOT)
        if (lower == "error-log.txt" || isTempDownloadArtifact(lower)) {
            return false
        }
        val mime = mimeType?.lowercase(Locale.ROOT).orEmpty()
        if (mime.startsWith("video/") || mime.startsWith("audio/") || mime == "image/gif") {
            return true
        }
        val ext = lower.substringAfterLast('.', "")
        return ext in setOf(
            "mp4", "mkv", "webm", "mov", "m4v", "gif",
            "mp3", "m4a", "opus", "flac", "wav",
        )
    }

    internal fun guessMimeFromName(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isEmpty()) return "application/octet-stream"
        val systemMime = runCatching {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        }.getOrNull()
        return systemMime ?: when (ext) {
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "gif" -> "image/gif"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "opus" -> "audio/opus"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "vtt" -> "text/vtt"
            "srt" -> "application/x-subrip"
            else -> "application/octet-stream"
        }
    }

    internal fun scanDirectoryForMedia(
        dir: File,
        seenSignatures: MutableSet<String> = HashSet(),
        fileUriBuilder: (File) -> String = { it.toURI().toString() },
        nowMillis: Long = System.currentTimeMillis(),
    ): List<DownloadHistoryItem> {
        val files = dir.listFiles() ?: return emptyList()
        val results = mutableListOf<DownloadHistoryItem>()
        for (file in files) {
            if (!file.isFile) continue
            val mime = guessMimeFromName(file.name)
            if (!isSupportedMediaFileName(file.name, mime)) continue
            val size = file.length().coerceAtLeast(0L)
            val sig = "${file.name.lowercase(Locale.ROOT)}|$size"
            if (!seenSignatures.add(sig)) continue
            val uriStr = fileUriBuilder(file)
            results.add(
                DownloadHistoryItem(
                    id = uriStr,
                    uriString = uriStr,
                    fileName = file.name,
                    sizeBytes = size,
                    mimeType = mime,
                    downloadedAtMillis = file.lastModified().takeIf { it > 0L }
                        ?: nowMillis,
                ),
            )
        }
        return results
    }

    internal fun listDownloadsInDirectory(
        dir: File,
        maxItems: Int? = MAX_ITEMS,
        fileUriBuilder: (File) -> String = { it.toURI().toString() },
        nowMillis: Long = System.currentTimeMillis(),
    ): List<DownloadHistoryItem> {
        val found = scanDirectoryForMedia(
            dir = dir,
            fileUriBuilder = fileUriBuilder,
            nowMillis = nowMillis,
        )
        return orderAndLimitDownloads(found, maxItems)
    }

    private fun scanFolderForMedia(
        context: Context,
        outputTreeUri: String,
    ): List<DownloadHistoryItem> {
        val results = mutableListOf<DownloadHistoryItem>()
        val seenSignatures = HashSet<String>()
        val treeRaw = outputTreeUri.trim()

        // 1. User-selected SAF folder
        if (treeRaw.isNotEmpty()) {
            runCatching {
                val rootDoc = DocumentFile.fromTreeUri(context, Uri.parse(treeRaw))
                    ?: return@runCatching
                for (child in rootDoc.listFiles()) {
                    if (!child.isFile) continue
                    val name = child.name ?: continue
                    val mime = child.type?.takeIf { it.isNotBlank() } ?: guessMimeFromName(name)
                    if (!isSupportedMediaFileName(name, mime)) continue
                    val size = child.length().coerceAtLeast(0L)
                    val uriStr = child.uri.toString()
                    results.add(
                        DownloadHistoryItem(
                            id = uriStr,
                            uriString = uriStr,
                            fileName = name,
                            sizeBytes = size,
                            mimeType = mime,
                            downloadedAtMillis = child.lastModified().takeIf { it > 0L }
                                ?: System.currentTimeMillis(),
                        ),
                    )
                }
            }
            return results
        }

        // 2. Default `Download/DownloadAny` folder on Android 10+ via MediaStore (Scoped Storage is authoritative)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val downloadsDirName = Environment.DIRECTORY_DOWNLOADS
                ?.takeIf { it.isNotBlank() }
                ?: DEFAULT_DOWNLOADS_DIRECTORY
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.IS_PENDING,
            )
            val (selection, selectionArgs) = buildMediaStoreRelativePathSelection(
                folderName = DOWNLOADS_SUBFOLDER,
                downloadsDirectory = downloadsDirName,
            )
            val sortOrder = "${MediaStore.MediaColumns.DATE_ADDED} DESC"

            val tables = listOf(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            )

            for (tableUri in tables) {
                runCatching {
                    resolver.query(
                        tableUri,
                        projection,
                        selection,
                        selectionArgs,
                        sortOrder,
                    )?.use { cursor ->
                        val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                        val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                        val mimeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                        val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                        val addIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                        val relPathIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                        val pendingIdx = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)

                        while (cursor.moveToNext()) {
                            if (idIdx < 0 || nameIdx < 0) continue
                            if (pendingIdx >= 0 && !cursor.isNull(pendingIdx) && cursor.getInt(pendingIdx) != 0) {
                                continue
                            }
                            if (relPathIdx >= 0) {
                                val rawRelPath = if (!cursor.isNull(relPathIdx)) {
                                    cursor.getString(relPathIdx)
                                } else {
                                    null
                                }
                                if (!matchesManagedRelativePath(rawRelPath, DOWNLOADS_SUBFOLDER, downloadsDirName)) {
                                    continue
                                }
                            }
                            val id = cursor.getLong(idIdx)
                            val name = cursor.getString(nameIdx)?.takeIf { it.isNotBlank() } ?: continue
                            val rawMime = if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) {
                                cursor.getString(mimeIdx)
                            } else {
                                null
                            }
                            val mime = rawMime?.takeIf { it.isNotBlank() } ?: guessMimeFromName(name)
                            if (!isSupportedMediaFileName(name, mime)) continue
                            val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                                cursor.getLong(sizeIdx).coerceAtLeast(0L)
                            } else {
                                0L
                            }
                            val sig = "${name.lowercase(Locale.ROOT)}|$size"
                            if (!seenSignatures.add(sig)) continue

                            val modSec = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                            val addSec = if (addIdx >= 0 && !cursor.isNull(addIdx)) cursor.getLong(addIdx) else 0L
                            val tsSec = if (modSec > 0L) modSec else addSec
                            val uriStr = ContentUris.withAppendedId(tableUri, id).toString()

                            results.add(
                                DownloadHistoryItem(
                                    id = uriStr,
                                    uriString = uriStr,
                                    fileName = name,
                                    sizeBytes = size,
                                    mimeType = mime,
                                    downloadedAtMillis = if (tsSec > 0L) {
                                        tsSec * 1000L
                                    } else {
                                        System.currentTimeMillis()
                                    },
                                ),
                            )
                        }
                    }
                }
            }
        }

        // 3. Direct filesystem fallback restricted strictly to Android 7-9 (API < 29)
        if (shouldUseFileSystemFallback(Build.VERSION.SDK_INT)) {
            runCatching {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    DOWNLOADS_SUBFOLDER,
                )
                results.addAll(
                    scanDirectoryForMedia(
                        dir = dir,
                        seenSignatures = seenSignatures,
                        fileUriBuilder = { Uri.fromFile(it).toString() },
                    ),
                )
            }
        }

        return results
    }

    private fun resolveLiveItem(
        context: Context,
        item: DownloadHistoryItem,
    ): DownloadHistoryItem? {
        val uri = runCatching { Uri.parse(item.uriString) }.getOrNull() ?: return null
        val queried = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                val liveName = if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                    cursor.getString(nameIndex)?.takeIf { it.isNotBlank() }
                } else {
                    null
                } ?: item.fileName
                val liveSize = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    cursor.getLong(sizeIndex).takeIf { it >= 0L }
                } else {
                    null
                } ?: item.sizeBytes
                item.copy(fileName = liveName, sizeBytes = liveSize)
            }
        }.getOrNull()

        if (queried != null) return queried

        val doc = runCatching { DocumentFile.fromSingleUri(context, uri) }.getOrNull()
        if (doc != null && doc.exists()) {
            return item.copy(
                fileName = doc.name?.takeIf { it.isNotBlank() } ?: item.fileName,
                sizeBytes = doc.length().takeIf { it >= 0L } ?: item.sizeBytes,
            )
        }

        return null
    }

    private fun renameFileUri(
        item: DownloadHistoryItem,
        finalName: String,
    ): Result<DownloadHistoryItem> {
        val source = resolveFileFromFileUri(item.uriString)
            ?: return Result.failure(IllegalStateException("Ruta de archivo inválida."))
        if (!source.exists()) {
            return Result.failure(IllegalStateException("El archivo ya no existe."))
        }

        val dest = File(source.parentFile, finalName)
        if (dest.exists()) {
            return Result.failure(IllegalStateException("Ya existe un archivo con ese nombre."))
        }

        if (!source.renameTo(dest)) {
            return Result.failure(IllegalStateException("No se pudo renombrar el archivo."))
        }

        val newUriStr = Uri.fromFile(dest).toString()
        return Result.success(
            item.copy(
                id = newUriStr,
                uriString = newUriStr,
                fileName = dest.name,
                sizeBytes = dest.length().coerceAtLeast(0L),
            ),
        )
    }

    private fun renameContentUri(
        context: Context,
        item: DownloadHistoryItem,
        finalName: String,
    ): Result<DownloadHistoryItem> {
        val uri = runCatching { Uri.parse(item.uriString) }.getOrNull()
            ?: return Result.failure(IllegalStateException("URI de archivo inválida."))

        if (DocumentsContract.isDocumentUri(context, uri)) {
            var securityFailure: SecurityException? = null
            val renamedUri = try {
                DocumentsContract.renameDocument(context.contentResolver, uri, finalName)
            } catch (err: SecurityException) {
                securityFailure = err
                null
            } catch (_: Exception) {
                null
            }

            if (renamedUri != null) {
                val nextUri = renamedUri.toString()
                val renamedItem = item.copy(
                    id = nextUri,
                    uriString = nextUri,
                    fileName = finalName,
                )
                return Result.success(resolveLiveItem(context, renamedItem) ?: renamedItem)
            }

            val doc = runCatching { DocumentFile.fromSingleUri(context, uri) }.getOrNull()
            if (doc != null) {
                val docRenamed = try {
                    doc.renameTo(finalName)
                } catch (err: SecurityException) {
                    securityFailure = err
                    false
                } catch (_: Exception) {
                    false
                }
                if (docRenamed) {
                    val nextUri = doc.uri.toString()
                    return Result.success(
                        item.copy(
                            id = nextUri,
                            uriString = nextUri,
                            fileName = doc.name?.takeIf { it.isNotBlank() } ?: finalName,
                        ),
                    )
                }
            }

            if (securityFailure != null) {
                return Result.failure(
                    mapStorageMutationException(securityFailure, StorageMutationOperation.RENAME),
                )
            }

            return Result.failure(
                IllegalStateException("No se pudo renombrar el archivo en la carpeta seleccionada."),
            )
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, finalName)
        }
        val updatedRows = try {
            context.contentResolver.update(uri, values, null, null)
        } catch (err: Exception) {
            return Result.failure(
                mapStorageMutationException(err, StorageMutationOperation.RENAME),
            )
        }

        if (updatedRows <= 0) {
            return Result.failure(IllegalStateException("No se pudo renombrar el archivo."))
        }

        val refreshed = resolveLiveItem(context, item.copy(fileName = finalName))
            ?: item.copy(fileName = finalName)
        return Result.success(refreshed)
    }

    private fun deleteFileUri(item: DownloadHistoryItem): Result<Unit> {
        val file = resolveFileFromFileUri(item.uriString)
            ?: return Result.failure(IllegalStateException("Ruta de archivo inválida."))
        if (!file.exists()) {
            return Result.failure(IllegalStateException("El archivo ya no existe."))
        }
        if (!file.delete()) {
            return Result.failure(IllegalStateException("No se pudo borrar el archivo."))
        }
        return Result.success(Unit)
    }

    private fun deleteContentUri(
        context: Context,
        item: DownloadHistoryItem,
    ): Result<Unit> {
        val uri = runCatching { Uri.parse(item.uriString) }.getOrNull()
            ?: return Result.failure(IllegalStateException("URI de archivo inválida."))

        if (DocumentsContract.isDocumentUri(context, uri)) {
            val deleted = try {
                DocumentsContract.deleteDocument(context.contentResolver, uri)
            } catch (err: SecurityException) {
                return Result.failure(
                    mapStorageMutationException(err, StorageMutationOperation.DELETE),
                )
            } catch (_: Exception) {
                false
            } || try {
                DocumentFile.fromSingleUri(context, uri)?.delete() == true
            } catch (err: SecurityException) {
                return Result.failure(
                    mapStorageMutationException(err, StorageMutationOperation.DELETE),
                )
            } catch (_: Exception) {
                false
            }

            if (!deleted) {
                return Result.failure(IllegalStateException("No se pudo borrar el archivo."))
            }
            return Result.success(Unit)
        }

        val deletedRows = try {
            context.contentResolver.delete(uri, null, null)
        } catch (err: Exception) {
            return Result.failure(
                mapStorageMutationException(err, StorageMutationOperation.DELETE),
            )
        }

        if (deletedRows <= 0) {
            return Result.failure(IllegalStateException("No se pudo borrar el archivo."))
        }
        return Result.success(Unit)
    }
}
