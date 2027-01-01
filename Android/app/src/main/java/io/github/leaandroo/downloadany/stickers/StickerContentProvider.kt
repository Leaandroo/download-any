package io.github.leaandroo.downloadany.stickers

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.leaandroo.downloadany.BuildConfig
import java.io.FileNotFoundException
import java.util.Locale

/**
 * Implements the official WhatsApp/stickers Android ContentProvider contract,
 * including `animated_sticker_pack` and `sticker_sound_file_name` for stickers with audio.
 */
class StickerContentProvider : ContentProvider() {

    private lateinit var uriMatcher: UriMatcher

    override fun onCreate(): Boolean {
        uriMatcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, METADATA, METADATA_CODE)
            addURI(AUTHORITY, "$METADATA/*", METADATA_CODE_FOR_SINGLE_PACK)
            addURI(AUTHORITY, "$STICKERS/*", STICKERS_CODE)
            addURI(AUTHORITY, "$STICKERS_ASSET/*/*", STICKERS_ASSET_CODE)
        }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val ctx = context ?: throw IllegalStateException("Context not available")
        val pack = StickerPackStore.loadPack(ctx)

        return when (uriMatcher.match(uri)) {
            METADATA_CODE -> {
                val packs = if (pack.stickers.isNotEmpty()) listOf(pack) else emptyList()
                buildMetadataCursor(packs)
            }

            METADATA_CODE_FOR_SINGLE_PACK -> {
                val requestedId = uri.lastPathSegment
                val packs = if (requestedId == pack.identifier && pack.stickers.isNotEmpty()) {
                    listOf(pack)
                } else {
                    emptyList()
                }
                buildMetadataCursor(packs)
            }

            STICKERS_CODE -> {
                val requestedId = uri.lastPathSegment
                val stickers = if (requestedId == pack.identifier) pack.stickers else emptyList()
                buildStickersCursor(stickers)
            }

            else -> throw IllegalArgumentException("Unknown URI: $uri")
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        return openReadOnlyAssetPfd(uri, mode)
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
        val pfd = openReadOnlyAssetPfd(uri, mode)
        return AssetFileDescriptor(pfd, 0L, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    private fun openReadOnlyAssetPfd(uri: Uri, mode: String): ParcelFileDescriptor {
        if (!isReadOnlyOpenMode(mode)) {
            throw SecurityException("Write access is not allowed")
        }
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        if (uriMatcher.match(uri) != STICKERS_ASSET_CODE) {
            throw FileNotFoundException("Unsupported asset URI: $uri")
        }

        val segments = uri.pathSegments
        if (segments.size != 3 || segments[0] != STICKERS_ASSET) {
            throw FileNotFoundException("Invalid sticker asset path: $uri")
        }

        val packId = segments[1]
        val fileName = segments[2]
        val assetFile = StickerPackStore.resolveAssetFile(ctx, packId, fileName)
            ?: throw FileNotFoundException("Sticker asset not found")

        return ParcelFileDescriptor.open(assetFile, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? {
        return when (uriMatcher.match(uri)) {
            METADATA_CODE -> "vnd.android.cursor.dir/vnd.$AUTHORITY.$METADATA"
            METADATA_CODE_FOR_SINGLE_PACK -> "vnd.android.cursor.item/vnd.$AUTHORITY.$METADATA"
            STICKERS_CODE -> "vnd.android.cursor.dir/vnd.$AUTHORITY.$STICKERS"
            STICKERS_ASSET_CODE -> {
                val ctx = context ?: return null
                val segments = uri.pathSegments
                if (segments.size != 3 || segments[0] != STICKERS_ASSET) {
                    return null
                }
                val assetFile = StickerPackStore.resolveAssetFile(ctx, segments[1], segments[2])
                    ?: return null
                mimeTypeForAssetFileName(assetFile.name)
            }

            else -> throw IllegalArgumentException("Unknown URI: $uri")
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("Not supported")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Not supported")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("Not supported")

    private fun buildMetadataCursor(packs: List<StickerPackState>): Cursor {
        val cursor = MatrixCursor(
            arrayOf(
                STICKER_PACK_IDENTIFIER_IN_QUERY,
                STICKER_PACK_NAME_IN_QUERY,
                STICKER_PACK_PUBLISHER_IN_QUERY,
                STICKER_PACK_ICON_IN_QUERY,
                ANDROID_APP_DOWNLOAD_LINK_IN_QUERY,
                IOS_APP_DOWNLOAD_LINK_IN_QUERY,
                PUBLISHER_EMAIL,
                PUBLISHER_WEBSITE,
                PRIVACY_POLICY_WEBSITE,
                LICENSE_AGREEMENT_WEBSITE,
                IMAGE_DATA_VERSION,
                AVOID_CACHE,
                ANIMATED_STICKER_PACK,
            ),
        )
        for (pack in packs) {
            cursor.newRow()
                .add(pack.identifier)
                .add(pack.name)
                .add(pack.publisher)
                .add(pack.trayImageFile)
                .add("")
                .add("")
                .add("")
                .add("https://github.com/Leaandroo/download-any")
                .add("")
                .add("")
                .add(pack.imageDataVersion.toString())
                .add(0)
                .add(1)
        }
        return cursor
    }

    private fun buildStickersCursor(stickers: List<StickerEntry>): Cursor {
        val cursor = MatrixCursor(
            arrayOf(
                STICKER_FILE_NAME_IN_QUERY,
                STICKER_FILE_EMOJI_IN_QUERY,
                STICKER_SOUND_FILE_NAME_IN_QUERY,
            ),
        )
        for (sticker in stickers) {
            cursor.newRow()
                .add(sticker.imageFileName)
                .add(sticker.emojis.joinToString(","))
                .add(sticker.soundFileName)
        }
        return cursor
    }

    companion object {
        const val AUTHORITY = "${BuildConfig.APPLICATION_ID}.stickercontentprovider"

        const val METADATA = "metadata"
        const val STICKERS = "stickers"
        const val STICKERS_ASSET = "stickers_asset"

        private const val METADATA_CODE = 1
        private const val METADATA_CODE_FOR_SINGLE_PACK = 2
        private const val STICKERS_CODE = 3
        private const val STICKERS_ASSET_CODE = 4

        const val STICKER_PACK_IDENTIFIER_IN_QUERY = "sticker_pack_identifier"
        const val STICKER_PACK_NAME_IN_QUERY = "sticker_pack_name"
        const val STICKER_PACK_PUBLISHER_IN_QUERY = "sticker_pack_publisher"
        const val STICKER_PACK_ICON_IN_QUERY = "sticker_pack_icon"
        const val ANDROID_APP_DOWNLOAD_LINK_IN_QUERY = "android_play_store_link"
        const val IOS_APP_DOWNLOAD_LINK_IN_QUERY = "ios_app_download_link"
        const val PUBLISHER_EMAIL = "sticker_pack_publisher_email"
        const val PUBLISHER_WEBSITE = "sticker_pack_publisher_website"
        const val PRIVACY_POLICY_WEBSITE = "sticker_pack_privacy_policy_website"
        const val LICENSE_AGREEMENT_WEBSITE = "sticker_pack_license_agreement_website"
        const val IMAGE_DATA_VERSION = "image_data_version"
        const val AVOID_CACHE = "whatsapp_will_not_cache_stickers"
        const val ANIMATED_STICKER_PACK = "animated_sticker_pack"

        const val STICKER_FILE_NAME_IN_QUERY = "sticker_file_name"
        const val STICKER_FILE_EMOJI_IN_QUERY = "sticker_emoji"
        const val STICKER_SOUND_FILE_NAME_IN_QUERY = "sticker_sound_file_name"
    }
}

internal fun isReadOnlyOpenMode(mode: String?): Boolean {
    return mode == "r"
}

internal fun mimeTypeForAssetFileName(fileName: String): String? {
    if (fileName == StickerPackStore.TRAY_ICON_FILE) return "image/png"
    if (!StickerPackStore.isAllowedStickerAssetFileName(fileName)) return null
    val lower = fileName.lowercase(Locale.ROOT)
    return when {
        lower.endsWith(".webp") -> "image/webp"
        lower.endsWith(".opus") -> "audio/ogg"
        else -> null
    }
}
