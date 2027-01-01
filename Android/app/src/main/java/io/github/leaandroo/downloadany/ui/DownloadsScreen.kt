package io.github.leaandroo.downloadany.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.EmojiEmotions
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.leaandroo.downloadany.core.DownloadHistoryItem
import io.github.leaandroo.downloadany.core.DownloadHistoryStore
import io.github.leaandroo.downloadany.core.OpenTargetResult
import io.github.leaandroo.downloadany.ui.theme.BorderDark
import io.github.leaandroo.downloadany.ui.theme.CardDark
import io.github.leaandroo.downloadany.ui.theme.OnPillWhite
import io.github.leaandroo.downloadany.ui.theme.PillWhite
import io.github.leaandroo.downloadany.ui.theme.PureBlack
import io.github.leaandroo.downloadany.ui.theme.StatusGreen
import io.github.leaandroo.downloadany.ui.theme.StatusGreenBg
import io.github.leaandroo.downloadany.ui.theme.StatusGreenBorder
import io.github.leaandroo.downloadany.ui.theme.StatusRed
import io.github.leaandroo.downloadany.ui.theme.StatusRedBg
import io.github.leaandroo.downloadany.ui.theme.StatusRedBorder
import io.github.leaandroo.downloadany.ui.theme.SurfaceDark
import io.github.leaandroo.downloadany.ui.theme.TextMuted
import io.github.leaandroo.downloadany.ui.theme.TextPrimary
import io.github.leaandroo.downloadany.ui.theme.TextSecondary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

internal object ThumbnailCache {
    private val maxSizeKb: Int = ThumbnailCachePolicy.calculateCacheMaxSizeKb(
        Runtime.getRuntime().maxMemory(),
    )

    private val cache = object : LruCache<String, ImageBitmap>(maxSizeKb) {
        override fun sizeOf(key: String, value: ImageBitmap): Int {
            return ThumbnailCachePolicy.estimateImageBitmapSizeKb(value.width, value.height)
        }
    }

    fun get(key: String): ImageBitmap? = cache.get(key)

    fun put(key: String, bitmap: ImageBitmap) {
        cache.put(key, bitmap)
    }

    fun clear() {
        cache.evictAll()
    }

    fun onTrimMemory(level: Int) {
        when (ThumbnailCachePolicy.trimActionForMemoryLevel(level)) {
            ThumbnailCachePolicy.TrimAction.EVICT_ALL -> cache.evictAll()
            ThumbnailCachePolicy.TrimAction.TRIM_HALF -> cache.trimToSize(maxSizeKb / 2)
            ThumbnailCachePolicy.TrimAction.NONE -> Unit
        }
    }
}

internal fun scaleBitmapDownIfNeeded(
    bitmap: Bitmap,
    maxWidth: Int,
    maxHeight: Int,
): Bitmap {
    val (targetWidth, targetHeight) = ThumbnailCachePolicy.calculateScaledDimensions(
        srcWidth = bitmap.width,
        srcHeight = bitmap.height,
        maxWidth = maxWidth,
        maxHeight = maxHeight,
    )
    if (targetWidth <= 0 || targetHeight <= 0) return bitmap
    if (targetWidth >= bitmap.width && targetHeight >= bitmap.height) return bitmap
    val scaled = try {
        Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
    } catch (t: Throwable) {
        bitmap.recycle()
        throw t
    }
    if (scaled !== bitmap) {
        bitmap.recycle()
    }
    return scaled
}

private fun resolveScaledVideoTarget(
    retriever: MediaMetadataRetriever,
    maxWidth: Int,
    maxHeight: Int,
): Pair<Int, Int> {
    val rawWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
        ?.toIntOrNull()
        ?: 0
    val rawHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
        ?.toIntOrNull()
        ?: 0
    if (rawWidth <= 0 || rawHeight <= 0) {
        return maxWidth to maxHeight
    }
    val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
        ?.toIntOrNull()
        ?: 0
    val (orientedWidth, orientedHeight) = if (rotation == 90 || rotation == 270) {
        rawHeight to rawWidth
    } else {
        rawWidth to rawHeight
    }
    val scaled = ThumbnailCachePolicy.calculateScaledDimensions(
        srcWidth = orientedWidth,
        srcHeight = orientedHeight,
        maxWidth = maxWidth,
        maxHeight = maxHeight,
    )
    return if (scaled.first > 0 && scaled.second > 0) scaled else (maxWidth to maxHeight)
}

internal fun extractScaledVideoFrame(
    retriever: MediaMetadataRetriever,
    timeUs: Long,
    option: Int,
    maxWidth: Int,
    maxHeight: Int,
): Bitmap? {
    val (targetWidth, targetHeight) = resolveScaledVideoTarget(retriever, maxWidth, maxHeight)
    val rawFrame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
        retriever.getScaledFrameAtTime(timeUs, option, targetWidth, targetHeight)
    } else {
        retriever.getFrameAtTime(timeUs, option)
    } ?: return null
    return scaleBitmapDownIfNeeded(rawFrame, maxWidth, maxHeight)
}

private fun decodeSampledBitmapFromBytes(
    bytes: ByteArray,
    maxWidth: Int,
    maxHeight: Int,
): Bitmap? {
    if (bytes.isEmpty()) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val decodeOpts = BitmapFactory.Options().apply {
        inSampleSize = ThumbnailCachePolicy.calculateInSampleSize(
            srcWidth = bounds.outWidth,
            srcHeight = bounds.outHeight,
            reqWidth = maxWidth,
            reqHeight = maxHeight,
        )
    }
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
    return scaleBitmapDownIfNeeded(decoded, maxWidth, maxHeight)
}

internal fun decodeSampledImageFromUri(
    context: Context,
    uri: Uri,
    maxWidth: Int,
    maxHeight: Int,
): Bitmap? {
    if (uri.scheme == "file") {
        val path = uri.path?.takeIf { it.isNotBlank() } ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = ThumbnailCachePolicy.calculateInSampleSize(
                srcWidth = bounds.outWidth,
                srcHeight = bounds.outHeight,
                reqWidth = maxWidth,
                reqHeight = maxHeight,
            )
        }
        val decoded = BitmapFactory.decodeFile(path, decodeOpts) ?: return null
        return scaleBitmapDownIfNeeded(decoded, maxWidth, maxHeight)
    }

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    val openedForBounds = context.contentResolver.openInputStream(uri)?.use { stream ->
        BitmapFactory.decodeStream(stream, null, bounds)
        true
    } ?: false
    if (!openedForBounds) return null

    val decodeOpts = BitmapFactory.Options().apply {
        inSampleSize = ThumbnailCachePolicy.calculateInSampleSize(
            srcWidth = bounds.outWidth,
            srcHeight = bounds.outHeight,
            reqWidth = maxWidth,
            reqHeight = maxHeight,
        )
    }
    val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
        BitmapFactory.decodeStream(stream, null, decodeOpts)
    } ?: return null
    return scaleBitmapDownIfNeeded(decoded, maxWidth, maxHeight)
}

private suspend fun loadThumbnail(
    context: Context,
    uriString: String,
    mimeType: String,
): ImageBitmap? = withContext(Dispatchers.IO) {
    ThumbnailCache.get(uriString)?.let { return@withContext it }

    val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return@withContext null
    val isAudio = mimeType.startsWith("audio/", ignoreCase = true)
    val isImage = mimeType.startsWith("image/", ignoreCase = true)
    val maxWidth = ThumbnailCachePolicy.DOWNLOAD_THUMBNAIL_MAX_WIDTH
    val maxHeight = ThumbnailCachePolicy.DOWNLOAD_THUMBNAIL_MAX_HEIGHT
    var bitmap: Bitmap? = null

    if (uri.scheme == "content" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        bitmap = try {
            val loaded = context.contentResolver.loadThumbnail(
                uri,
                Size(maxWidth, maxHeight),
                null,
            )
            scaleBitmapDownIfNeeded(loaded, maxWidth, maxHeight)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    if (bitmap == null && isImage) {
        bitmap = try {
            decodeSampledImageFromUri(context, uri, maxWidth, maxHeight)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    if (bitmap == null && !isImage) {
        val retriever = MediaMetadataRetriever()
        try {
            when (uri.scheme) {
                "file" -> {
                    val path = uri.path
                    if (!path.isNullOrBlank()) {
                        retriever.setDataSource(path)
                    } else {
                        return@withContext null
                    }
                }
                else -> retriever.setDataSource(context, uri)
            }

            bitmap = if (isAudio) {
                retriever.embeddedPicture?.let { bytes ->
                    decodeSampledBitmapFromBytes(bytes, maxWidth, maxHeight)
                }
            } else {
                extractScaledVideoFrame(
                    retriever = retriever,
                    timeUs = 1_000_000L,
                    option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxWidth = maxWidth,
                    maxHeight = maxHeight,
                ) ?: extractScaledVideoFrame(
                    retriever = retriever,
                    timeUs = 0L,
                    option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxWidth = maxWidth,
                    maxHeight = maxHeight,
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            bitmap = null
        } finally {
            runCatching { retriever.release() }
        }
    }

    val imageBitmap = bitmap?.asImageBitmap()
    if (imageBitmap != null) {
        ThumbnailCache.put(uriString, imageBitmap)
    }
    imageBitmap
}

private fun openDownloadedItem(
    context: Context,
    item: DownloadHistoryItem,
): String? {
    val resolvedUri = when (
        val result = DownloadHistoryStore.resolveOpenUri(context, item.uriString)
    ) {
        is OpenTargetResult.Ready -> result.uri
        is OpenTargetResult.FileNotFound -> return result.message
        is OpenTargetResult.InvalidUri -> return result.message
        is OpenTargetResult.ProviderError -> return result.message
    }

    val mimeType = item.mimeType.trim().ifEmpty {
        DownloadHistoryStore.guessMimeFromName(item.fileName)
    }

    val viewIntent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(resolvedUri, mimeType)
        clipData = ClipData.newRawUri(item.fileName, resolvedUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    return try {
        context.startActivity(viewIntent)
        null
    } catch (_: ActivityNotFoundException) {
        "No hay ninguna app instalada para abrir este tipo de archivo."
    } catch (_: SecurityException) {
        "No tenés permiso para abrir este archivo."
    } catch (_: Exception) {
        "No se pudo abrir el archivo."
    }
}

@Composable
fun DownloadsScreen(
    downloads: List<DownloadHistoryItem>,
    feedback: Pair<Boolean, String>?,
    onRefresh: () -> Unit,
    onRename: (DownloadHistoryItem, String) -> Unit,
    onDelete: (DownloadHistoryItem) -> Unit,
    onCreateSticker: (DownloadHistoryItem) -> Unit,
    onTrimVideo: (DownloadHistoryItem) -> Unit,
    onDismissFeedback: () -> Unit,
    modifier: Modifier = Modifier,
    pendingRenameFallback: DownloadHistoryItem? = null,
    onConsumeRenameFallback: () -> Unit = {},
) {
    val context = LocalContext.current
    var renameTargetId by rememberSaveable { mutableStateOf<String?>(null) }
    var renameInput by rememberSaveable { mutableStateOf("") }
    var deleteTargetId by rememberSaveable { mutableStateOf<String?>(null) }
    var localFeedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var localFeedbackSeq by remember { mutableStateOf(0) }

    val renameTarget = remember(renameTargetId, downloads) {
        renameTargetId?.let { id -> downloads.firstOrNull { it.id == id } }
    }
    val deleteTarget = remember(deleteTargetId, downloads) {
        deleteTargetId?.let { id -> downloads.firstOrNull { it.id == id } }
    }

    LaunchedEffect(pendingRenameFallback) {
        if (pendingRenameFallback != null) {
            renameTargetId = pendingRenameFallback.id
            renameInput = pendingRenameFallback.fileName
            onConsumeRenameFallback()
        }
    }

    LaunchedEffect(feedback) {
        if (feedback != null) {
            localFeedback = null
            delay(4000L)
            onDismissFeedback()
        }
    }

    LaunchedEffect(localFeedback, localFeedbackSeq) {
        if (localFeedback != null) {
            delay(4000L)
            localFeedback = null
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PureBlack)
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Descargas",
                    color = TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = SurfaceDark,
                    border = BorderStroke(1.dp, BorderDark),
                ) {
                    Text(
                        text = downloads.size.toString(),
                        color = TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = SurfaceDark,
                border = BorderStroke(1.dp, BorderDark),
            ) {
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Actualizar lista",
                        tint = TextPrimary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        val activeFeedback = localFeedback ?: feedback
        if (activeFeedback != null) {
            FeedbackBanner(
                isSuccess = activeFeedback.first,
                message = activeFeedback.second,
                onDismiss = {
                    if (localFeedback != null) {
                        localFeedback = null
                    } else {
                        onDismissFeedback()
                    }
                },
            )
        }

        if (downloads.isEmpty()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = CardDark,
                border = BorderStroke(1.dp, BorderDark),
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Todavía no hay descargas registradas.",
                        color = TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Los archivos que descargues con Download Any van a aparecer acá.",
                        color = TextMuted,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 12.dp),
            ) {
                items(
                    items = downloads,
                    key = { it.id },
                ) { item ->
                    DownloadItemCard(
                        item = item,
                        onOpen = {
                            val errorMessage = openDownloadedItem(context, item)
                            if (errorMessage != null) {
                                if (feedback != null) {
                                    onDismissFeedback()
                                }
                                localFeedback = false to errorMessage
                                localFeedbackSeq += 1
                            }
                        },
                        onRenameClick = {
                            renameTargetId = item.id
                            renameInput = item.fileName
                        },
                        onDeleteClick = {
                            deleteTargetId = item.id
                        },
                        onStickerClick = {
                            onCreateSticker(item)
                        },
                        onTrimClick = {
                            onTrimVideo(item)
                        },
                    )
                }
            }
        }
    }

    val currentRenameTarget = renameTarget
    if (currentRenameTarget != null) {
        RenameTextDialog(
            title = "Renombrar archivo",
            value = renameInput,
            onValueChange = { renameInput = it },
            placeholder = "Nuevo nombre",
            helperText = "Si no escribís una extensión, se mantiene la original.",
            onConfirm = {
                onRename(currentRenameTarget, renameInput)
                renameTargetId = null
            },
            onDismiss = { renameTargetId = null },
        )
    }

    val currentDeleteTarget = deleteTarget
    if (currentDeleteTarget != null) {
        AlertDialog(
            onDismissRequest = { deleteTargetId = null },
            containerColor = SurfaceDark,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            title = {
                Text(
                    text = "¿Borrar archivo?",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
            },
            text = {
                Text(
                    text = "Se va a eliminar \"${currentDeleteTarget.fileName}\" del dispositivo. Esta acción no se puede deshacer.",
                    color = TextSecondary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
            },
            confirmButton = {
                Surface(
                    onClick = {
                        onDelete(currentDeleteTarget)
                        deleteTargetId = null
                    },
                    shape = RoundedCornerShape(10.dp),
                    color = StatusRedBg,
                    border = BorderStroke(1.dp, StatusRedBorder),
                ) {
                    Text(
                        text = "Borrar",
                        color = StatusRed,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTargetId = null }) {
                    Text(
                        text = "Cancelar",
                        color = TextMuted,
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            },
        )
    }
}

@Composable
private fun DownloadItemCard(
    item: DownloadHistoryItem,
    onOpen: () -> Unit,
    onRenameClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onStickerClick: () -> Unit,
    onTrimClick: () -> Unit,
) {
    val appContext = LocalContext.current.applicationContext
    val isAudio = item.mimeType.startsWith("audio/", ignoreCase = true)
    val thumbnail by produceState<ImageBitmap?>(
        initialValue = ThumbnailCache.get(item.uriString),
        key1 = item.uriString,
    ) {
        if (value == null) {
            value = loadThumbnail(appContext, item.uriString, item.mimeType)
        }
    }

    val extension = item.fileName
        .substringAfterLast('.', "")
        .uppercase(Locale.ROOT)
        .take(6)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpen() },
        shape = RoundedCornerShape(16.dp),
        color = CardDark,
        border = BorderStroke(1.dp, BorderDark),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    modifier = Modifier
                        .width(76.dp)
                        .height(48.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = SurfaceDark,
                    border = BorderStroke(1.dp, BorderDark),
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        val bmp = thumbnail
                        if (bmp != null) {
                            Image(
                                bitmap = bmp,
                                contentDescription = item.fileName,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Icon(
                                imageVector = if (isAudio) Icons.Rounded.MusicNote else Icons.Rounded.Movie,
                                contentDescription = if (isAudio) "Audio" else "Video",
                                tint = TextMuted,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = item.fileName,
                        color = TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = DownloadHistoryStore.formatFileSize(item.sizeBytes),
                            color = TextSecondary,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )

                        if (extension.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = SurfaceDark,
                                border = BorderStroke(1.dp, BorderDark),
                            ) {
                                Text(
                                    text = extension,
                                    color = TextMuted,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionPillButton(
                    label = "Editar",
                    icon = Icons.Rounded.Edit,
                    containerColor = SurfaceDark,
                    borderColor = BorderDark,
                    contentColor = TextPrimary,
                    onClick = {
                        if (isAudio) onRenameClick() else onTrimClick()
                    },
                    modifier = Modifier.weight(1f),
                )

                if (!isAudio) {
                    ActionPillButton(
                        label = "Sticker",
                        icon = Icons.Rounded.EmojiEmotions,
                        containerColor = StatusGreenBg,
                        borderColor = StatusGreenBorder,
                        contentColor = StatusGreen,
                        onClick = onStickerClick,
                        modifier = Modifier.weight(1f),
                    )
                }

                ActionPillButton(
                    label = "Borrar",
                    icon = Icons.Rounded.DeleteOutline,
                    containerColor = StatusRedBg,
                    borderColor = StatusRedBorder,
                    contentColor = StatusRed,
                    onClick = onDeleteClick,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ActionPillButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    containerColor: Color,
    borderColor: Color,
    contentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = contentColor,
                modifier = Modifier.size(15.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                color = contentColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}
