package io.github.leaandroo.downloadany.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

data class DownloadHistoryItem(
    val id: String,
    val uriString: String,
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val platform: String,
    val downloadedAtMillis: Long,
)

object DownloadHistoryStore {

    private const val PREFS_NAME = "download_any_history"
    private const val KEY_ITEMS = "items"
    private const val MAX_ITEMS = 500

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

    fun serializeHistory(items: List<DownloadHistoryItem>): String {
        val array = JSONArray()
        for (item in items) {
            val obj = JSONObject().apply {
                put("id", item.id)
                put("uriString", item.uriString)
                put("fileName", item.fileName)
                put("sizeBytes", item.sizeBytes)
                put("mimeType", item.mimeType)
                put("platform", item.platform)
                put("downloadedAtMillis", item.downloadedAtMillis)
            }
            array.put(obj)
        }
        return array.toString()
    }

    fun deserializeHistory(json: String): List<DownloadHistoryItem> {
        if (json.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(json)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val uriString = obj.optString("uriString", "").trim()
                    val fileName = obj.optString("fileName", "").trim()
                    if (uriString.isEmpty() || fileName.isEmpty()) continue
                    add(
                        DownloadHistoryItem(
                            id = obj.optString("id", "").ifBlank { UUID.randomUUID().toString() },
                            uriString = uriString,
                            fileName = fileName,
                            sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                            mimeType = obj.optString("mimeType", "application/octet-stream")
                                .ifBlank { "application/octet-stream" },
                            platform = obj.optString("platform", ""),
                            downloadedAtMillis = obj.optLong("downloadedAtMillis", 0L),
                        ),
                    )
                }
            }
        }.getOrElse { emptyList() }
    }

    fun record(
        context: Context,
        uriString: String,
        fileName: String,
        sizeBytes: Long,
        mimeType: String,
        platform: String,
    ) {
        if (uriString.isBlank() || fileName.isBlank()) return
        synchronized(lock) {
            val existing = readRaw(context)
            val entry = DownloadHistoryItem(
                id = UUID.randomUUID().toString(),
                uriString = uriString,
                fileName = fileName,
                sizeBytes = sizeBytes.coerceAtLeast(0L),
                mimeType = mimeType.ifBlank { "application/octet-stream" },
                platform = platform,
                downloadedAtMillis = System.currentTimeMillis(),
            )
            val deduplicated = existing.filterNot { it.uriString == uriString }
            val updated = (listOf(entry) + deduplicated).take(MAX_ITEMS)
            writeRaw(context, updated)
        }
    }

    fun loadExisting(context: Context): List<DownloadHistoryItem> {
        synchronized(lock) {
            val stored = readRaw(context)
            if (stored.isEmpty()) return emptyList()

            val alive = ArrayList<DownloadHistoryItem>(stored.size)
            var changed = false

            for (item in stored) {
                val refreshed = resolveLiveItem(context, item)
                if (refreshed == null) {
                    changed = true
                } else {
                    if (refreshed != item) {
                        changed = true
                    }
                    alive.add(refreshed)
                }
            }

            if (changed) {
                writeRaw(context, alive)
            }
            return alive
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
            val updatedItem = if (item.uriString.startsWith("file://")) {
                renameFileUri(item, finalName)
            } else {
                renameContentUri(context, item, finalName)
            }.getOrElse { err ->
                return@synchronized Result.failure(err)
            }

            val current = readRaw(context)
            val next = current.map { existing ->
                if (existing.id == item.id || existing.uriString == item.uriString) {
                    updatedItem
                } else {
                    existing
                }
            }
            writeRaw(context, next)
            Result.success(updatedItem)
        }
    }

    fun delete(context: Context, item: DownloadHistoryItem): Result<Unit> {
        return synchronized(lock) {
            val deleteResult = if (item.uriString.startsWith("file://")) {
                deleteFileUri(item)
            } else {
                deleteContentUri(context, item)
            }

            deleteResult.getOrElse { err ->
                return@synchronized Result.failure(err)
            }

            val current = readRaw(context)
            val next = current.filterNot {
                it.id == item.id || it.uriString == item.uriString
            }
            writeRaw(context, next)
            Result.success(Unit)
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
        maxAgeMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): Int {
        val expired = synchronized(lock) {
            filterExpiredItems(readRaw(context), maxAgeMillis, nowMillis)
        }
        var deletedCount = 0
        for (item in expired) {
            if (delete(context, item).isSuccess) {
                deletedCount += 1
            }
        }
        return deletedCount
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

        return Result.success(
            item.copy(
                uriString = Uri.fromFile(dest).toString(),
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
                return Result.success(
                    item.copy(
                        uriString = renamedUri.toString(),
                        fileName = finalName,
                    ),
                )
            }

            val doc = runCatching { DocumentFile.fromSingleUri(context, uri) }.getOrNull()
            if (doc != null && runCatching { doc.renameTo(finalName) }.getOrDefault(false)) {
                return Result.success(
                    item.copy(
                        uriString = doc.uri.toString(),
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

    private fun readRaw(context: Context): List<DownloadHistoryItem> {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ITEMS, null).orEmpty()
        return deserializeHistory(raw)
    }

    private fun writeRaw(context: Context, items: List<DownloadHistoryItem>) {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_ITEMS, serializeHistory(items)).apply()
    }
}
