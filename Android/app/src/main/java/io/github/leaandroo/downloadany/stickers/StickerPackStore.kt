package io.github.leaandroo.downloadany.stickers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import androidx.core.content.ContextCompat
import io.github.leaandroo.downloadany.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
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

    private val lock = Any()

    fun packDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, "whatsapp_stickers/$PACK_ID")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun ensureTrayIcon(context: Context): File {
        val trayFile = File(packDir(context), TRAY_ICON_FILE)
        if (trayFile.isFile && trayFile.length() in 100L..50_000L) {
            return trayFile
        }
        val drawable = ContextCompat.getDrawable(context, R.mipmap.ic_launcher)
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        if (drawable != null) {
            drawable.setBounds(0, 0, 96, 96)
            drawable.draw(canvas)
        }
        trayFile.outputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
        return trayFile
    }

    fun loadPack(context: Context): StickerPackState {
        synchronized(lock) {
            ensureTrayIcon(context)
            val dir = packDir(context)
            val metaFile = File(dir, META_FILE)
            if (!metaFile.isFile) {
                return StickerPackState()
            }
            val parsed = deserializePack(runCatching { metaFile.readText(Charsets.UTF_8) }.getOrDefault(""))
            val alive = parsed.stickers.filter { entry ->
                File(dir, entry.imageFileName).isFile
            }.map { entry ->
                val imgLen = File(dir, entry.imageFileName).length().coerceAtLeast(0L)
                val validSound = entry.soundFileName?.takeIf { File(dir, it).isFile }
                val soundLen = validSound?.let { File(dir, it).length().coerceAtLeast(0L) } ?: 0L
                entry.copy(
                    soundFileName = validSound,
                    imageSizeBytes = imgLen,
                    soundSizeBytes = soundLen,
                )
            }
            val state = parsed.copy(stickers = alive)
            if (alive.size != parsed.stickers.size) {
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
        if (packId != PACK_ID) return null
        if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) {
            return null
        }
        if (fileName == TRAY_ICON_FILE) {
            return ensureTrayIcon(context)
        }
        val file = File(packDir(context), fileName)
        return file.takeIf { it.isFile }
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

    private fun writePackMeta(dir: File, state: StickerPackState) {
        File(dir, META_FILE).writeText(serializePack(state), Charsets.UTF_8)
    }

    private fun notifyProviderChanged(context: Context) {
        runCatching {
            val uri = Uri.parse("content://${StickerContentProvider.AUTHORITY}/metadata")
            context.applicationContext.contentResolver.notifyChange(uri, null)
        }
    }
}
