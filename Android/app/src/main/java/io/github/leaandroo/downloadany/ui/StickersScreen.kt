package io.github.leaandroo.downloadany.ui

import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.EmojiEmotions
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.leaandroo.downloadany.core.DownloadHistoryStore
import io.github.leaandroo.downloadany.stickers.StickerEntry
import io.github.leaandroo.downloadany.stickers.StickerPackState
import io.github.leaandroo.downloadany.stickers.StickerPackStore
import io.github.leaandroo.downloadany.ui.theme.BorderDark
import io.github.leaandroo.downloadany.ui.theme.CardDark
import io.github.leaandroo.downloadany.ui.theme.InputDark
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun StickersScreen(
    pack: StickerPackState,
    feedback: Pair<Boolean, String>?,
    onAddToWhatsApp: (StickerPackState) -> Unit,
    onRemoveSticker: (String) -> Unit,
    onRenamePack: (String) -> Unit,
    onDismissFeedback: () -> Unit,
    onGoToDownload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameInput by remember { mutableStateOf(pack.name) }
    var detailsTarget by remember { mutableStateOf<StickerEntry?>(null) }
    var playingStickerId by remember { mutableStateOf<String?>(null) }
    val mediaPlayerHolder = remember { arrayOfNulls<MediaPlayer>(1) }

    fun stopAudio() {
        runCatching {
            mediaPlayerHolder[0]?.stop()
            mediaPlayerHolder[0]?.release()
        }
        mediaPlayerHolder[0] = null
        playingStickerId = null
    }

    fun toggleAudio(entry: StickerEntry) {
        val soundFile = entry.soundFileName ?: return
        if (playingStickerId == entry.id) {
            stopAudio()
            return
        }
        stopAudio()
        val file = File(StickerPackStore.packDir(context), soundFile)
        if (!file.isFile) return
        runCatching {
            val mp = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    stopAudio()
                }
                prepare()
                start()
            }
            mediaPlayerHolder[0] = mp
            playingStickerId = entry.id
        }.onFailure {
            stopAudio()
        }
    }

    DisposableEffect(Unit) {
        onDispose { stopAudio() }
    }

    LaunchedEffect(feedback) {
        if (feedback != null) {
            delay(4500L)
            onDismissFeedback()
        }
    }

    val count = pack.stickers.size
    val canExport = count >= StickerPackStore.MIN_STICKERS_FOR_WHATSAPP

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
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Stickers",
                    color = TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = "$count / ${StickerPackStore.MAX_STICKERS_PER_PACK} en \"${pack.name}\"",
                    color = TextMuted,
                    fontSize = 12.sp,
                )
            }

            Surface(
                onClick = {
                    renameInput = pack.name
                    showRenameDialog = true
                },
                shape = RoundedCornerShape(10.dp),
                color = SurfaceDark,
                border = BorderStroke(1.dp, BorderDark),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = "Renombrar paquete",
                        tint = TextSecondary,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = "Paquete",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }

        // Export to WhatsApp card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = CardDark,
            border = BorderStroke(1.dp, BorderDark),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = if (canExport) {
                        "Tu paquete animado con audio está listo para enviarse a WhatsApp."
                    } else {
                        val missing = StickerPackStore.MIN_STICKERS_FOR_WHATSAPP - count
                        "WhatsApp exige al menos ${StickerPackStore.MIN_STICKERS_FOR_WHATSAPP} stickers por paquete (te faltan $missing)."
                    },
                    color = TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )

                Surface(
                    onClick = { if (canExport) onAddToWhatsApp(pack) },
                    enabled = canExport,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = if (canExport) PillWhite else SurfaceDark,
                    border = if (canExport) null else BorderStroke(1.dp, BorderDark),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.EmojiEmotions,
                            contentDescription = null,
                            tint = if (canExport) OnPillWhite else TextMuted,
                            modifier = Modifier.size(17.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Agregar a WhatsApp",
                            color = if (canExport) OnPillWhite else TextMuted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }

                Text(
                    text = "Los stickers con sonido requieren WhatsApp 2.26.48.10 o superior.",
                    color = TextMuted,
                    fontSize = 11.sp,
                )
            }
        }

        if (feedback != null) {
            val (ok, msg) = feedback
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = if (ok) StatusGreenBg else StatusRedBg,
                border = BorderStroke(1.dp, if (ok) StatusGreenBorder else StatusRedBorder),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = msg,
                        color = if (ok) StatusGreen else StatusRed,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = onDismissFeedback,
                        modifier = Modifier.size(24.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Cerrar aviso",
                            tint = if (ok) StatusGreen else StatusRed,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }

        if (pack.stickers.isEmpty()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = CardDark,
                border = BorderStroke(1.dp, BorderDark),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.EmojiEmotions,
                        contentDescription = null,
                        tint = TextMuted,
                        modifier = Modifier.size(34.dp),
                    )
                    Text(
                        text = "Todavía no creaste stickers",
                        color = TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Activá \"Sticker para WhatsApp\" al descargar un video o tocá \"Sticker\" en cualquier video de la pestaña Descargas.",
                        color = TextMuted,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Surface(
                        onClick = onGoToDownload,
                        shape = RoundedCornerShape(10.dp),
                        color = PillWhite,
                    ) {
                        Text(
                            text = "Ir a Descargar",
                            color = OnPillWhite,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                        )
                    }
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(pack.stickers, key = { it.id }) { entry ->
                    StickerGridCard(
                        entry = entry,
                        isPlaying = playingStickerId == entry.id,
                        onToggleAudio = { toggleAudio(entry) },
                        onLongPress = { detailsTarget = entry },
                        onDelete = {
                            if (playingStickerId == entry.id) stopAudio()
                            onRemoveSticker(entry.id)
                        },
                    )
                }
            }
        }
    }

    val inspectedSticker = detailsTarget
    if (inspectedSticker != null) {
        StickerDetailsDialog(
            entry = inspectedSticker,
            onDismiss = { detailsTarget = null },
        )
    }

    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            containerColor = SurfaceDark,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            title = {
                Text(
                    text = "Nombre del paquete",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
            },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(text = "Download Any", color = TextMuted) },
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
            },
            confirmButton = {
                Surface(
                    onClick = {
                        onRenamePack(renameInput)
                        showRenameDialog = false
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
                TextButton(onClick = { showRenameDialog = false }) {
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StickerGridCard(
    entry: StickerEntry,
    isPlaying: Boolean,
    onToggleAudio: () -> Unit,
    onLongPress: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val preview by produceState<ImageBitmap?>(initialValue = null, key1 = entry.imageFileName) {
        value = withContext(Dispatchers.IO) {
            val file = File(StickerPackStore.packDir(context), entry.imageFileName)
            if (!file.isFile) return@withContext null
            runCatching {
                BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap()
            }.getOrNull()
        }
    }

    val hasAudio = entry.soundFileName != null

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(
                onClick = { if (hasAudio) onToggleAudio() },
                onLongClick = onLongPress,
            ),
        shape = RoundedCornerShape(14.dp),
        color = CardDark,
        border = BorderStroke(
            width = 1.dp,
            color = if (isPlaying) StatusGreenBorder else BorderDark,
        ),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(InputDark),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = preview
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = "Sticker",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.EmojiEmotions,
                        contentDescription = null,
                        tint = TextMuted,
                        modifier = Modifier.size(30.dp),
                    )
                }

                // Top-right delete button
                Surface(
                    onClick = onDelete,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(26.dp),
                    shape = CircleShape,
                    color = Color(0xCC181818),
                    border = BorderStroke(1.dp, BorderDark),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Eliminar sticker",
                            tint = StatusRed,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = when {
                            isPlaying -> Icons.Rounded.Stop
                            hasAudio -> Icons.AutoMirrored.Rounded.VolumeUp
                            else -> Icons.AutoMirrored.Rounded.VolumeOff
                        },
                        contentDescription = null,
                        tint = if (hasAudio) StatusGreen else TextMuted,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = when {
                            isPlaying -> "Reproduciendo"
                            hasAudio -> "Con audio"
                            else -> "Sin audio"
                        },
                        color = if (hasAudio) StatusGreen else TextMuted,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Text(
                    text = DownloadHistoryStore.formatFileSize(entry.imageSizeBytes),
                    color = TextMuted,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

private data class ProbedStickerSpecs(
    val widthPx: Int,
    val heightPx: Int,
    val audioDurationMs: Long,
)

@Composable
private fun StickerDetailsDialog(
    entry: StickerEntry,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val probed by produceState(
        initialValue = ProbedStickerSpecs(512, 512, 0L),
        key1 = entry.id,
    ) {
        value = withContext(Dispatchers.IO) {
            val dir = StickerPackStore.packDir(context)
            val webpFile = File(dir, entry.imageFileName)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (webpFile.isFile) {
                runCatching { BitmapFactory.decodeFile(webpFile.absolutePath, opts) }
            }
            val w = opts.outWidth.takeIf { it > 0 } ?: 512
            val h = opts.outHeight.takeIf { it > 0 } ?: 512

            var audioDurMs = 0L
            val soundName = entry.soundFileName
            if (!soundName.isNullOrBlank()) {
                val soundFile = File(dir, soundName)
                if (soundFile.isFile) {
                    val mmr = MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(soundFile.absolutePath)
                        audioDurMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                            ?.toLongOrNull()
                            ?.coerceAtLeast(0L)
                            ?: 0L
                    } catch (_: Throwable) {
                        audioDurMs = 0L
                    } finally {
                        runCatching { mmr.release() }
                    }
                }
            }
            ProbedStickerSpecs(w, h, audioDurMs)
        }
    }

    val fpsLabel = if (entry.fps > 0) "${entry.fps} fps" else "Sin registro"
    val resolutionLabel = "${probed.widthPx} × ${probed.heightPx} px"
    val internalResLabel = when {
        entry.internalSizePx <= 0 -> null
        entry.internalSizePx >= 512 -> "512 px (nativo)"
        else -> "${entry.internalSizePx} px → 512 px"
    }
    val durationLabel = when {
        probed.audioDurationMs > 0L -> String.format(Locale.US, "%.1f s", probed.audioDurationMs / 1000.0)
        entry.durationSeconds > 0 -> "${entry.durationSeconds} s (máx.)"
        else -> "≤ 10 s"
    }
    val webpSizeLabel = "${DownloadHistoryStore.formatFileSize(entry.imageSizeBytes)} / 500 KB"
    val qualityLabel = if (entry.webpQuality > 0) "${entry.webpQuality} / 100" else "Sin registro"
    val audioLabel = if (entry.soundFileName != null) {
        val sz = DownloadHistoryStore.formatFileSize(entry.soundSizeBytes)
        "Ogg Opus · Mono 32 kbps ($sz)"
    } else {
        "Sin audio"
    }
    val createdLabel = remember(entry.createdAtMillis) {
        if (entry.createdAtMillis > 0L) {
            SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
                .format(Date(entry.createdAtMillis))
        } else {
            "—"
        }
    }

    val rows = buildList {
        add("Resolución" to resolutionLabel)
        if (internalResLabel != null) {
            add("Detalle interno" to internalResLabel)
        }
        add("FPS" to fpsLabel)
        add("Duración" to durationLabel)
        add("Peso (.webp)" to webpSizeLabel)
        add("Calidad WebP" to qualityLabel)
        add("Audio" to audioLabel)
        add("Formato" to "WebP animado (bucle)")
        add("Creado" to createdLabel)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardDark,
        shape = RoundedCornerShape(16.dp),
        title = {
            Text(
                text = "Detalles del sticker",
                color = TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 17.sp,
                fontFamily = FontFamily.Monospace,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rows.forEachIndexed { idx, (label, value) ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = label,
                            color = TextMuted,
                            fontSize = 12.sp,
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = value,
                            color = TextPrimary,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.End,
                        )
                    }
                    if (idx < rows.lastIndex) {
                        HorizontalDivider(color = Color(0xFF1F1F1F), thickness = 1.dp)
                    }
                }
            }
        },
        confirmButton = {
            Surface(
                onClick = onDismiss,
                shape = RoundedCornerShape(10.dp),
                color = PillWhite,
            ) {
                Text(
                    text = "Cerrar",
                    color = OnPillWhite,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        },
    )
}
