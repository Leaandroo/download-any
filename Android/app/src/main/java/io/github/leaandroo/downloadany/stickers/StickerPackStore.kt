package io.github.leaandroo.downloadany.stickers

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import io.github.leaandroo.downloadany.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.Locale
import java.util.UUID

data class StickerEntry(
    val id: String,
    val imageFileName: String,
    val soundFileName: String?,
    val emojis: List<String>,
    val imageSizeBytes: Long,
    val soundSizeBytes: Long,
    val createdAtMillis: Long,
    val fps: Int = 0,
    val internalSizePx: Int = 0,
    val durationSeconds: Int = 0,
    val webpQuality: Int = 0,
)

data class StickerPackState(
    val identifier: String = StickerPackStore.PACK_ID,
    val name: String = StickerPackStore.DEFAULT_PACK_NAME,
    val publisher: String = StickerPackStore.DEFAULT_PUBLISHER,
    val imageDataVersion: Int = 1,
    val trayImageFile: String = StickerPackStore.TRAY_ICON_FILE,
    val stickers: List<StickerEntry> = emptyList(),
)

object StickerPackStore {

    const val PACK_ID = "download_any_pack"
    const val DEFAULT_PACK_NAME = "Download Any"
    const val DEFAULT_PUBLISHER = "Download Any"
    const val TRAY_ICON_FILE = "tray.png"
    const val MIN_STICKERS_FOR_WHATSAPP = 3
    const val MAX_STICKERS_PER_PACK = 30
    private const val META_FILE = "pack_meta.json"
    private val PACK_ID_REGEX = Regex("^[A-Za-z0-9_.-]{1,128}$")

    private val lock = Any()

    internal fun generateUniquePackId(): String =
        "da_${UUID.randomUUID().toString().replace("-", "").take(16)}"

    internal fun isValidPackId(identifier: String?): Boolean =
        !identifier.isNullOrBlank() && PACK_ID_REGEX.matches(identifier)

    /**
     * Resolves a unique per-installation WhatsApp pack identifier so packs exported by different
     * users never collide in WhatsApp's `authority + identifier` registry. Migrates missing,
     * invalid, or legacy fixed (`download_any_pack`) identifiers to a persisted UUID.
     */
    internal fun resolvePackIdentifier(storedIdentifier: String?): Pair<String, Boolean> {
        val trimmed = storedIdentifier?.trim().orEmpty()
        return if (trimmed.isEmpty() || trimmed == PACK_ID || !isValidPackId(trimmed)) {
            generateUniquePackId() to true
        } else {
            trimmed to false
        }
    }

    fun packDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, "whatsapp_stickers/$PACK_ID")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun ensureTrayIcon(context: Context): File {
        synchronized(lock) {
            val trayFile = File(packDir(context), TRAY_ICON_FILE)
            if (trayFile.isFile && trayFile.length() in 100L..50_000L) {
                return trayFile
            }
            val drawable = ContextCompat.getDrawable(context, R.mipmap.ic_launcher)
            val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            val pngBytes = try {
                val canvas = Canvas(bitmap)
                if (drawable != null) {
                    drawable.setBounds(0, 0, 96, 96)
                    drawable.draw(canvas)
                }
                ByteArrayOutputStream().use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        throw IOException("Could not encode tray icon PNG")
                    }
                    out.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
            writeBytesAtomically(trayFile, pngBytes)
            return trayFile
        }
    }

    fun loadPack(context: Context): StickerPackState {
        synchronized(lock) {
            ensureTrayIcon(context)
            val dir = packDir(context)
            val metaFile = File(dir, META_FILE)
            if (!metaFile.isFile) {
                val initial = StickerPackState(identifier = generateUniquePackId())
                writePackMeta(dir, initial)
                return initial
            }
            val parsed = deserializePack(runCatching { metaFile.readText(Charsets.UTF_8) }.getOrDefault(""))
            val (effectiveIdentifier, migratedIdentifier) = resolvePackIdentifier(parsed.identifier)
            val alive = parsed.stickers.filter { entry ->
                isAllowedStickerAssetFileName(entry.imageFileName) &&
                    resolveAllowedAssetFile(dir, setOf(entry.imageFileName), entry.imageFileName) != null
            }.map { entry ->
                val imgLen = File(dir, entry.imageFileName).length().coerceAtLeast(0L)
                val validSound = entry.soundFileName?.takeIf { snd ->
                    isAllowedStickerAssetFileName(snd) &&
                        resolveAllowedAssetFile(dir, setOf(snd), snd) != null
                }
                val soundLen = validSound?.let { File(dir, it).length().coerceAtLeast(0L) } ?: 0L
                entry.copy(
                    soundFileName = validSound,
                    imageSizeBytes = imgLen,
                    soundSizeBytes = soundLen,
                )
            }
            val state = parsed.copy(
                identifier = effectiveIdentifier,
                trayImageFile = TRAY_ICON_FILE,
                stickers = alive,
            )
            if (migratedIdentifier || alive.size != parsed.stickers.size) {
                writePackMeta(dir, state)
            }
            return state
        }
    }

    fun addSticker(
        context: Context,
        webpTempFile: File,
        opusTempFile: File?,
        emojis: List<String> = listOf("🎬", "🔊"),
        fps: Int = 0,
        internalSizePx: Int = 0,
        durationSeconds: Int = 0,
        webpQuality: Int = 0,
    ): Result<StickerEntry> {
        synchronized(lock) {
            ensureTrayIcon(context)
            val current = loadPack(context)
            if (current.stickers.size >= MAX_STICKERS_PER_PACK) {
                return Result.failure(
                    IllegalStateException(
                        "El paquete llegó al máximo de $MAX_STICKERS_PER_PACK stickers de WhatsApp. Borrá alguno para agregar más.",
                    ),
                )
            }
            if (!webpTempFile.isFile || webpTempFile.length() == 0L) {
                return Result.failure(IOException("El archivo del sticker no es válido."))
            }
            when (val validation = AnimatedWebpValidator.validate(webpTempFile)) {
                is AnimatedWebpValidationResult.Valid -> Unit
                is AnimatedWebpValidationResult.Invalid -> {
                    return Result.failure(
                        IOException("El sticker no cumple los requisitos de WhatsApp: ${validation.message}"),
                    )
                }
            }

            val dir = packDir(context)
            val id = UUID.randomUUID().toString().replace("-", "").take(12)
            val imageFileName = "st_$id.webp"
            val destWebp = File(dir, imageFileName)
            webpTempFile.copyTo(destWebp, overwrite = true)

            val soundFileName = if (opusTempFile != null && opusTempFile.isFile && opusTempFile.length() > 0L) {
                val name = "snd_$id.opus"
                val destOpus = File(dir, name)
                opusTempFile.copyTo(destOpus, overwrite = true)
                name
            } else {
                null
            }

            val entry = StickerEntry(
                id = id,
                imageFileName = imageFileName,
                soundFileName = soundFileName,
                emojis = emojis.take(3).ifEmpty { listOf("😀") },
                imageSizeBytes = destWebp.length().coerceAtLeast(0L),
                soundSizeBytes = soundFileName?.let { File(dir, it).length().coerceAtLeast(0L) } ?: 0L,
                createdAtMillis = System.currentTimeMillis(),
                fps = fps,
                internalSizePx = internalSizePx,
                durationSeconds = durationSeconds,
                webpQuality = webpQuality,
            )

            val updated = current.copy(
                imageDataVersion = current.imageDataVersion + 1,
                stickers = listOf(entry) + current.stickers,
            )
            writePackMeta(dir, updated)
            notifyProviderChanged(context)
            return Result.success(entry)
        }
    }

    fun removeSticker(context: Context, stickerId: String): StickerPackState {
        synchronized(lock) {
            val current = loadPack(context)
            val dir = packDir(context)
            val target = current.stickers.firstOrNull { it.id == stickerId }
            if (target != null) {
                runCatching { File(dir, target.imageFileName).delete() }
                target.soundFileName?.let { snd ->
                    runCatching { File(dir, snd).delete() }
                }
            }
            val updated = current.copy(
                imageDataVersion = current.imageDataVersion + 1,
                stickers = current.stickers.filterNot { it.id == stickerId },
            )
            writePackMeta(dir, updated)
            notifyProviderChanged(context)
            return updated
        }
    }

    fun renamePack(context: Context, newName: String): StickerPackState {
        synchronized(lock) {
            val cleanName = newName.trim().take(128).ifEmpty { DEFAULT_PACK_NAME }
            val current = loadPack(context)
            val updated = current.copy(
                name = cleanName,
                imageDataVersion = current.imageDataVersion + 1,
            )
            writePackMeta(packDir(context), updated)
            notifyProviderChanged(context)
            return updated
        }
    }

    fun resolveAssetFile(context: Context, packId: String, fileName: String): File? {
        if (!isValidPackId(packId)) return null
        if (!isSafeSingleFileName(fileName)) return null
        if (fileName != TRAY_ICON_FILE && !isAllowedStickerAssetFileName(fileName)) return null
        synchronized(lock) {
            val pack = loadPack(context)
            if (packId != pack.identifier) return null
            val dir = packDir(context)
            if (fileName == TRAY_ICON_FILE) {
                ensureTrayIcon(context)
                return resolveAllowedAssetFile(
                    packDir = dir,
                    allowedStickerFileNames = emptySet(),
                    requestedFileName = fileName,
                )
            }
            return resolveAllowedAssetFile(
                packDir = dir,
                allowedStickerFileNames = allowedStickerAssetFileNames(pack),
                requestedFileName = fileName,
            )
        }
    }

    internal fun isSafeSingleFileName(fileName: String): Boolean {
        if (fileName.isBlank()) return false
        if (fileName != fileName.trim()) return false
        if (fileName == "." || fileName == "..") return false
        if (fileName.indexOf('\u0000') >= 0) return false
        if (fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) {
            return false
        }
        return true
    }

    internal fun isAllowedStickerAssetFileName(fileName: String): Boolean {
        if (!isSafeSingleFileName(fileName)) return false
        val lower = fileName.lowercase(Locale.ROOT)
        if (lower == META_FILE) return false
        if (lower.endsWith(".tmp") || lower.endsWith(".bak")) return false
        return lower.endsWith(".webp") || lower.endsWith(".opus")
    }

    internal fun allowedStickerAssetFileNames(pack: StickerPackState): Set<String> {
        return buildSet {
            for (sticker in pack.stickers) {
                if (isAllowedStickerAssetFileName(sticker.imageFileName)) {
                    add(sticker.imageFileName)
                }
                sticker.soundFileName
                    ?.takeIf { isAllowedStickerAssetFileName(it) }
                    ?.let { add(it) }
            }
        }
    }

    @SuppressLint("NewApi")
    private fun resolveRealFile(file: File): File? = runCatching {
        if (Build.VERSION.SDK_INT == 0 || Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            file.toPath().toRealPath().toFile()
        } else {
            file.canonicalFile
        }
    }.getOrNull()

    @SuppressLint("NewApi")
    private fun isSymbolicLink(file: File): Boolean = runCatching {
        if (Build.VERSION.SDK_INT == 0 || Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Files.isSymbolicLink(file.toPath())
        } else {
            false
        }
    }.getOrDefault(false)

    internal fun resolveAllowedAssetFile(
        packDir: File,
        allowedStickerFileNames: Set<String>,
        requestedFileName: String,
    ): File? {
        if (!isSafeSingleFileName(requestedFileName)) return null
        val isAllowed = requestedFileName == TRAY_ICON_FILE ||
            (requestedFileName in allowedStickerFileNames && isAllowedStickerAssetFileName(requestedFileName))
        if (!isAllowed) return null

        val canonicalBase = resolveRealFile(packDir) ?: return null
        if (!canonicalBase.isDirectory) return null

        val candidate = File(canonicalBase, requestedFileName)
        if (isSymbolicLink(candidate)) return null
        val canonicalCandidate = resolveRealFile(candidate) ?: return null

        val basePath = canonicalBase.path
        val expectedPrefix = if (basePath.endsWith(File.separator)) basePath else basePath + File.separator
        val canonicalPath = canonicalCandidate.path
        if (!canonicalPath.startsWith(expectedPrefix) || canonicalPath != expectedPrefix + requestedFileName) {
            return null
        }

        return canonicalCandidate.takeIf { it.isFile }
    }

    fun serializePack(pack: StickerPackState): String {
        val obj = JSONObject().apply {
            put("identifier", pack.identifier)
            put("name", pack.name)
            put("publisher", pack.publisher)
            put("imageDataVersion", pack.imageDataVersion)
            put("trayImageFile", pack.trayImageFile)
            val arr = JSONArray()
            for (s in pack.stickers) {
                val item = JSONObject().apply {
                    put("id", s.id)
                    put("imageFileName", s.imageFileName)
                    if (s.soundFileName != null) {
                        put("soundFileName", s.soundFileName)
                    }
                    put("emojis", JSONArray(s.emojis))
                    put("imageSizeBytes", s.imageSizeBytes)
                    put("soundSizeBytes", s.soundSizeBytes)
                    put("createdAtMillis", s.createdAtMillis)
                    put("fps", s.fps)
                    put("internalSizePx", s.internalSizePx)
                    put("durationSeconds", s.durationSeconds)
                    put("webpQuality", s.webpQuality)
                }
                arr.put(item)
            }
            put("stickers", arr)
        }
        return obj.toString(2)
    }

    fun deserializePack(json: String): StickerPackState {
        if (json.isBlank()) return StickerPackState()
        return runCatching {
            val obj = JSONObject(json)
            val arr = obj.optJSONArray("stickers") ?: JSONArray()
            val stickers = buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val id = s.optString("id", "").trim()
                    val imageFileName = s.optString("imageFileName", "").trim()
                    if (id.isEmpty() || imageFileName.isEmpty()) continue
                    val soundFileName = s.optString("soundFileName", "").trim().takeIf { it.isNotEmpty() }
                    val emojisArr = s.optJSONArray("emojis")
                    val emojis = buildList {
                        if (emojisArr != null) {
                            for (e in 0 until emojisArr.length()) {
                                emojisArr.optString(e, "").trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                            }
                        }
                    }.ifEmpty { listOf("😀") }
                    add(
                        StickerEntry(
                            id = id,
                            imageFileName = imageFileName,
                            soundFileName = soundFileName,
                            emojis = emojis,
                            imageSizeBytes = s.optLong("imageSizeBytes", 0L).coerceAtLeast(0L),
                            soundSizeBytes = s.optLong("soundSizeBytes", 0L).coerceAtLeast(0L),
                            createdAtMillis = s.optLong("createdAtMillis", 0L),
                            fps = s.optInt("fps", 0).coerceAtLeast(0),
                            internalSizePx = s.optInt("internalSizePx", 0).coerceAtLeast(0),
                            durationSeconds = s.optInt("durationSeconds", 0).coerceAtLeast(0),
                            webpQuality = s.optInt("webpQuality", 0).coerceAtLeast(0),
                        ),
                    )
                }
            }
            StickerPackState(
                identifier = obj.optString("identifier", PACK_ID).ifBlank { PACK_ID },
                name = obj.optString("name", DEFAULT_PACK_NAME).ifBlank { DEFAULT_PACK_NAME },
                publisher = obj.optString("publisher", DEFAULT_PUBLISHER).ifBlank { DEFAULT_PUBLISHER },
                imageDataVersion = obj.optInt("imageDataVersion", 1).coerceAtLeast(1),
                trayImageFile = obj.optString("trayImageFile", TRAY_ICON_FILE).ifBlank { TRAY_ICON_FILE },
                stickers = stickers,
            )
        }.getOrElse { StickerPackState() }
    }

    internal fun writeBytesAtomically(target: File, bytes: ByteArray) {
        writeAtomically(target) { out ->
            out.write(bytes)
        }
    }

    internal fun writeAtomically(target: File, writer: (OutputStream) -> Unit) {
        val absoluteTarget = target.absoluteFile
        if (absoluteTarget.isDirectory) {
            throw IOException("Target path is a directory: ${absoluteTarget.absolutePath}")
        }
        val parent = absoluteTarget.parentFile
            ?: throw IOException("Missing parent directory for ${absoluteTarget.name}")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Could not create directory ${parent.absolutePath}")
        }

        val safePrefix = ".${absoluteTarget.name.ifEmpty { "file" }}."
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val tmpFile = File.createTempFile(safePrefix, ".tmp", parent)
        try {
            FileOutputStream(tmpFile).use { fos ->
                writer(fos)
                fos.flush()
                fos.fd.sync()
            }
            replaceFileAtomically(tmpFile, absoluteTarget, parent)
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        }
    }

    private fun replaceFileAtomically(tmpFile: File, target: File, parent: File) {
        if (tmpFile.renameTo(target)) {
            return
        }
        if (target.isDirectory) {
            throw IOException("Target path is a directory: ${target.absolutePath}")
        }
        if (!target.exists()) {
            throw IOException("Could not move temporary file into ${target.name}")
        }

        // Fallback for filesystems where `renameTo` refuses to overwrite an existing file (e.g. Windows):
        // move `target` to a sibling backup, move `tmpFile` into `target`, and roll back if the move fails.
        val backupFile = File(parent, ".${target.name}.${UUID.randomUUID()}.bak")
        if (!target.renameTo(backupFile)) {
            throw IOException("Could not replace ${target.name} atomically")
        }
        if (tmpFile.renameTo(target)) {
            runCatching { backupFile.delete() }
            return
        }

        // Rollback so the original destination is never lost.
        backupFile.renameTo(target)
        throw IOException("Could not replace ${target.name} atomically")
    }

    private fun writePackMeta(dir: File, state: StickerPackState) {
        writeBytesAtomically(
            File(dir, META_FILE),
            serializePack(state).toByteArray(Charsets.UTF_8),
        )
    }

    private fun notifyProviderChanged(context: Context) {
        runCatching {
            val uri = Uri.parse("content://${StickerContentProvider.AUTHORITY}/metadata")
            context.applicationContext.contentResolver.notifyChange(uri, null)
        }
    }
}
