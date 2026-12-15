package io.github.leaandroo.downloadany.ui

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
import io.github.leaandroo.downloadany.ui.theme.BorderDark
import io.github.leaandroo.downloadany.ui.theme.CardDark
import io.github.leaandroo.downloadany.ui.theme.InputDark
import io.github.leaandroo.downloadany.ui.theme.OnPillWhite
import io.github.leaandroo.downloadany.ui.theme.PillWhite
import io.github.leaandroo.downloadany.ui.theme.PlatformInstagram
import io.github.leaandroo.downloadany.ui.theme.PlatformTwitter
import io.github.leaandroo.downloadany.ui.theme.PlatformYouTube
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

private object ThumbnailCache {
    private val cache = LruCache<String, ImageBitmap>(40)

    fun get(key: String): ImageBitmap? = cache.get(key)

    fun put(key: String, bitmap: ImageBitmap) {
        cache.put(key, bitmap)
    }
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
    var bitmap: Bitmap? = null

    if (uri.scheme == "content" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        bitmap = runCatching {
            context.contentResolver.loadThumbnail(uri, Size(240, 150), null)
        }.getOrNull()
    }

    if (bitmap == null && isImage) {
        bitmap = runCatching {
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            when (uri.scheme) {
                "file" -> uri.path?.let { BitmapFactory.decodeFile(it, opts) }
                else -> context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts)
                }
            }
        }.getOrNull()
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
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
            } else {
                retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(0L)
            }
        } catch (_: Throwable) {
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
    var renameTarget by remember { mutableStateOf<DownloadHistoryItem?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<DownloadHistoryItem?>(null) }

    LaunchedEffect(pendingRenameFallback) {
        if (pendingRenameFallback != null) {
            renameTarget = pendingRenameFallback
            renameInput = pendingRenameFallback.fileName
            onConsumeRenameFallback()
        }
    }

    LaunchedEffect(feedback) {
        if (feedback != null) {
            delay(4000L)
            onDismissFeedback()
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
                    modifier = Modifier.size(36.dp),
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

        if (feedback != null) {
            val (isSuccess, message) = feedback
            val bgColor = if (isSuccess) StatusGreenBg else StatusRedBg
            val borderColor = if (isSuccess) StatusGreenBorder else StatusRedBorder
            val textColor = if (isSuccess) StatusGreen else StatusRed

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onDismissFeedback() },
                shape = RoundedCornerShape(12.dp),
                color = bgColor,
                border = BorderStroke(1.dp, borderColor),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = message,
                        color = textColor,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Cerrar aviso",
                        tint = textColor,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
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
                            runCatching {
                                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(Uri.parse(item.uriString), item.mimeType)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(viewIntent)
                            }
                        },
                        onRenameClick = {
                            renameTarget = item
                            renameInput = item.fileName
                        },
                        onDeleteClick = {
                            deleteTarget = item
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
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            containerColor = SurfaceDark,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            title = {
                Text(
                    text = "Renombrar archivo",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Si no escribís una extensión, se mantiene la original.",
                        color = TextMuted,
                        fontSize = 12.sp,
                    )
                    OutlinedTextField(
                        value = renameInput,
                        onValueChange = { renameInput = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = {
                            Text(
                                text = "Nuevo nombre",
                                color = TextMuted,
                            )
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = TextPrimary,
                            unfocusedTextColor = TextPrimary,
                            focusedContainerColor = InputDark,
                            unfocusedContainerColor = InputDark,
                            focusedBorderColor = PillWhite,
                            unfocusedBorderColor = BorderDark,
                            cursorColor = PillWhite,
                        ),
                        shape = RoundedCornerShape(12.dp),
                    )
                }
            },
            confirmButton = {
                Surface(
                    onClick = {
                        onRename(currentRenameTarget, renameInput)
                        renameTarget = null
                    },
                    shape = RoundedCornerShape(10.dp),
                    color = PillWhite,
                ) {
                    Text(
                        text = "Guardar",
                        color = OnPillWhite,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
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

    val currentDeleteTarget = deleteTarget
    if (currentDeleteTarget != null) {
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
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
                        deleteTarget = null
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
                TextButton(onClick = { deleteTarget = null }) {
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
    val context = LocalContext.current
    val isAudio = item.mimeType.startsWith("audio/", ignoreCase = true)
    val thumbnail by produceState<ImageBitmap?>(
        initialValue = ThumbnailCache.get(item.uriString),
        key1 = item.uriString,
    ) {
        if (value == null) {
            value = loadThumbnail(context, item.uriString, item.mimeType)
        }
    }

    val extension = item.fileName
        .substringAfterLast('.', "")
        .uppercase(Locale.ROOT)
        .take(6)

    val platformColor = when (item.platform) {
        "YouTube" -> PlatformYouTube
        "Twitter" -> PlatformTwitter
        "Instagram" -> PlatformInstagram
        else -> TextMuted
    }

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

                        if (item.platform.isNotBlank()) {
                            Text(
                                text = item.platform,
                                color = platformColor,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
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
