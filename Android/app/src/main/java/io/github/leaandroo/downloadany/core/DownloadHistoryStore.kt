package io.github.leaandroo.downloadany.core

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
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.util.Locale

data class DownloadHistoryItem(
    val id: String,
    val uriString: String,
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val platform: String,
    val downloadedAtMillis: Long,
)

/**
 * Lists and manages media files directly from the user's selected downloads folder
 * (either the SAF folder chosen in Settings, or `Download/DownloadAny` by default)
 * without maintaining a separate local history registry.
 */
object DownloadHistoryStore {

    private const val MAX_ITEMS = 500
    private const val DOWNLOADS_SUBFOLDER = "DownloadAny"

    private val lock = Any()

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

    fun listDownloadsInFolder(
        context: Context,
        outputTreeUri: String,
    ): List<DownloadHistoryItem> {
        synchronized(lock) {
            val found = scanFolderForMedia(context.applicationContext, outputTreeUri)
            return found
                .sortedByDescending { it.downloadedAtMillis }
                .take(MAX_ITEMS)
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
            if (item.uriString.startsWith("file://")) {
                renameFileUri(item, finalName)
            } else {
                renameContentUri(context, item, finalName)
            }
        }
    }

    fun delete(context: Context, item: DownloadHistoryItem): Result<Unit> {
        return synchronized(lock) {
            if (item.uriString.startsWith("file://")) {
                deleteFileUri(item)
            } else {
                deleteContentUri(context, item)
            }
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

    fun cleanupExpired(
        context: Context,
        outputTreeUri: String,
        maxAgeMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): Int {
        val all = listDownloadsInFolder(context, outputTreeUri)
        val expired = filterExpiredItems(all, maxAgeMillis, nowMillis)
        var deletedCount = 0
        for (item in expired) {
            if (delete(context, item).isSuccess) {
                deletedCount += 1
            }
        }
        return deletedCount
    }

    private fun isSupportedMediaFileName(name: String, mimeType: String?): Boolean {
        if (name.isBlank() || name.startsWith(".")) return false
        val lower = name.lowercase(Locale.ROOT)
        if (
            lower == "error-log.txt" ||
            lower.endsWith(".part") ||
            lower.endsWith(".ytdl") ||
            lower.endsWith(".temp")
        ) {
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

    private fun guessMimeFromName(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: when (ext) {
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "gif" -> "image/gif"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "opus" -> "audio/opus"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            else -> "application/octet-stream"
        }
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
                            platform = "",
                            downloadedAtMillis = child.lastModified().takeIf { it > 0L }
                                ?: System.currentTimeMillis(),
                        ),
                    )
                }
            }
            return results
        }

        // 2. Default `Download/DownloadAny` folder on Android 10+ via MediaStore
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.RELATIVE_PATH,
            )
            val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf("%${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOADS_SUBFOLDER%")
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

                        while (cursor.moveToNext()) {
                            if (idIdx < 0 || nameIdx < 0) continue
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
                                    platform = "",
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

        // 3. Direct filesystem fallback (Android 7-9 or readable public `Download/DownloadAny` folder)
        runCatching {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                DOWNLOADS_SUBFOLDER,
            )
            val files = dir.listFiles() ?: return@runCatching
            for (file in files) {
                if (!file.isFile) continue
                val mime = guessMimeFromName(file.name)
                if (!isSupportedMediaFileName(file.name, mime)) continue
                val size = file.length().coerceAtLeast(0L)
                val sig = "${file.name.lowercase(Locale.ROOT)}|$size"
                if (!seenSignatures.add(sig)) continue
                val uriStr = Uri.fromFile(file).toString()
                results.add(
                    DownloadHistoryItem(
                        id = uriStr,
                        uriString = uriStr,
                        fileName = file.name,
                        sizeBytes = size,
                        mimeType = mime,
                        platform = "",
                        downloadedAtMillis = file.lastModified().takeIf { it > 0L }
                            ?: System.currentTimeMillis(),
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
        if (item.uriString.startsWith("file://")) {
            val path = Uri.parse(item.uriString).path ?: return null
            val file = File(path)
            if (!file.exists() || !file.isFile) return null
            return item.copy(
                fileName = file.name,
                sizeBytes = file.length().coerceAtLeast(0L),
            )
        }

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
        val path = Uri.parse(item.uriString).path
            ?: return Result.failure(IllegalStateException("Ruta de archivo inválida."))
        val source = File(path)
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
            val renamedUri = runCatching {
                DocumentsContract.renameDocument(context.contentResolver, uri, finalName)
            }.getOrNull()

            if (renamedUri != null) {
                val nextUri = renamedUri.toString()
                return Result.success(
                    item.copy(
                        id = nextUri,
                        uriString = nextUri,
                        fileName = finalName,
                    ),
                )
            }

            val doc = runCatching { DocumentFile.fromSingleUri(context, uri) }.getOrNull()
            if (doc != null && runCatching { doc.renameTo(finalName) }.getOrDefault(false)) {
                val nextUri = doc.uri.toString()
                return Result.success(
                    item.copy(
                        id = nextUri,
                        uriString = nextUri,
                        fileName = doc.name?.takeIf { it.isNotBlank() } ?: finalName,
                    ),
                )
            }

            return Result.failure(
                IllegalStateException("No se pudo renombrar el archivo en la carpeta seleccionada."),
            )
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, finalName)
        }
        val updatedRows = runCatching {
            context.contentResolver.update(uri, values, null, null)
        }.getOrElse { err ->
            return Result.failure(
                IllegalStateException(
                    err.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: "No se pudo renombrar el archivo.",
                ),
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
        val path = Uri.parse(item.uriString).path
            ?: return Result.failure(IllegalStateException("Ruta de archivo inválida."))
        val file = File(path)
        if (file.exists() && !file.delete()) {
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
            val deleted = runCatching {
                DocumentsContract.deleteDocument(context.contentResolver, uri)
            }.getOrDefault(false) || runCatching {
                DocumentFile.fromSingleUri(context, uri)?.delete() == true
            }.getOrDefault(false)

            if (!deleted && resolveLiveItem(context, item) != null) {
                return Result.failure(IllegalStateException("No se pudo borrar el archivo."))
            }
            return Result.success(Unit)
        }

        val deletedRows = runCatching {
            context.contentResolver.delete(uri, null, null)
        }.getOrElse { err ->
            return Result.failure(
                IllegalStateException(
                    err.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: "No se pudo borrar el archivo.",
                ),
            )
        }

        if (deletedRows <= 0 && resolveLiveItem(context, item) != null) {
            return Result.failure(IllegalStateException("No se pudo borrar el archivo."))
        }
        return Result.success(Unit)
    }
}
