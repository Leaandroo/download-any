package io.github.leaandroo.downloadany.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.MediaPlayer
import android.os.Build
import android.widget.ImageView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.leaandroo.downloadany.core.DownloadHistoryStore
import io.github.leaandroo.downloadany.stickers.StickerConverter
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
    onPickFromDevice: () -> Unit,
    onRemoveSticker: (String) -> Unit,
    onRenamePack: (String) -> Unit,
    onDismissFeedback: () -> Unit,
    onGoToDownload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showRenameDialog by rememberSaveable { mutableStateOf(false) }
    var renameInput by rememberSaveable { mutableStateOf(pack.name) }
    var previewTargetId by rememberSaveable { mutableStateOf<String?>(null) }
    var detailsTargetId by rememberSaveable { mutableStateOf<String?>(null) }

    val previewTarget = remember(previewTargetId, pack.stickers) {
        previewTargetId?.let { id -> pack.stickers.firstOrNull { it.id == id } }
    }
    val detailsTarget = remember(detailsTargetId, pack.stickers) {
        detailsTargetId?.let { id -> pack.stickers.firstOrNull { it.id == id } }
    }

    LaunchedEffect(feedback) {
        if (feedback != null) {
            delay(4500L)
            onDismissFeedback()
        }
    }

    val count = pack.stickers.size
    val canExport = count >= StickerPackStore.MIN_STICKERS_FOR_WHATSAPP
    val packFull = count >= StickerPackStore.MAX_STICKERS_PER_PACK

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
                        val missingText = if (missing == 1) "te falta 1" else "te faltan $missing"
                        "WhatsApp exige al menos ${StickerPackStore.MIN_STICKERS_FOR_WHATSAPP} stickers por paquete ($missingText)."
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

        // Create sticker directly from a local video/GIF on the device
        Surface(
            onClick = { if (!packFull) onPickFromDevice() },
            enabled = !packFull,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = if (!canExport && !packFull) PillWhite else SurfaceDark,
            border = if (!canExport && !packFull) null else BorderStroke(1.dp, BorderDark),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.VideoLibrary,
                    contentDescription = null,
                    tint = when {
                        packFull -> TextMuted
                        !canExport -> OnPillWhite
                        else -> TextPrimary
                    },
                    modifier = Modifier.size(17.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (packFull) {
                        "Paquete lleno (${StickerPackStore.MAX_STICKERS_PER_PACK}/${StickerPackStore.MAX_STICKERS_PER_PACK})"
                    } else {
                        "Crear desde un archivo"
                    },
                    color = when {
                        packFull -> TextMuted
                        !canExport -> OnPillWhite
                        else -> TextPrimary
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        if (feedback != null) {
            FeedbackBanner(
                isSuccess = feedback.first,
                message = feedback.second,
                onDismiss = onDismissFeedback,
            )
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
                        text = "Elegí un video o GIF de tu celular, activá \"Sticker para WhatsApp\" al descargar o tocá \"Sticker\" en la pestaña Descargas.",
                        color = TextMuted,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Surface(
                        onClick = onGoToDownload,
                        shape = RoundedCornerShape(10.dp),
                        color = SurfaceDark,
                        border = BorderStroke(1.dp, BorderDark),
                    ) {
                        Text(
                            text = "Ir a Descargar",
                            color = TextSecondary,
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
                        onPreview = { previewTargetId = entry.id },
                        onLongPress = { detailsTargetId = entry.id },
                        onDelete = {
                            if (previewTargetId == entry.id) previewTargetId = null
                            if (detailsTargetId == entry.id) detailsTargetId = null
                            onRemoveSticker(entry.id)
                        },
                    )
                }
            }
        }
    }

    val activePreview = previewTarget
    if (activePreview != null) {
        StickerPreviewDialog(
            entry = activePreview,
            onShowDetails = {
                previewTargetId = null
                detailsTargetId = activePreview.id
            },
            onDismiss = { previewTargetId = null },
        )
    }

    val inspectedSticker = detailsTarget
    if (inspectedSticker != null) {
        StickerDetailsDialog(
            entry = inspectedSticker,
            onDismiss = { detailsTargetId = null },
        )
    }

    if (showRenameDialog) {
        RenameTextDialog(
            title = "Nombre del paquete",
            value = renameInput,
            onValueChange = { renameInput = it },
            placeholder = "Download Any",
            onConfirm = {
                onRenamePack(renameInput)
                showRenameDialog = false
            },
            onDismiss = { showRenameDialog = false },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StickerGridCard(
    entry: StickerEntry,
    onPreview: () -> Unit,
    onLongPress: () -> Unit,
    onDelete: () -> Unit,
) {
    val appContext = LocalContext.current.applicationContext
    val preview by produceState<ImageBitmap?>(initialValue = null, key1 = entry.imageFileName) {
        value = withContext(Dispatchers.IO) {
            val file = File(StickerPackStore.packDir(appContext), entry.imageFileName)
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
                onClick = onPreview,
                onLongClick = onLongPress,
            ),
        shape = RoundedCornerShape(14.dp),
        color = CardDark,
        border = BorderStroke(width = 1.dp, color = BorderDark),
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

                // Top-right delete button with a 48dp accessible touch target
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(48.dp)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "Eliminar sticker",
                            onClick = onDelete,
                        )
                        .padding(6.dp),
                    contentAlignment = Alignment.TopEnd,
                ) {
                    Surface(
                        modifier = Modifier.size(26.dp),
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
                        imageVector = if (hasAudio) {
                            Icons.AutoMirrored.Rounded.VolumeUp
                        } else {
                            Icons.AutoMirrored.Rounded.VolumeOff
                        },
                        contentDescription = null,
                        tint = if (hasAudio) StatusGreen else TextMuted,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = if (hasAudio) "Con audio" else "Sin audio",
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

private fun loadAnimatedOrStaticDrawable(context: Context, file: File): Drawable? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val decoded = runCatching {
            val source = ImageDecoder.createSource(file)
            ImageDecoder.decodeDrawable(source)
        }.getOrNull()
        if (decoded != null) return decoded
    }
    return runCatching {
        BitmapFactory.decodeFile(file.absolutePath)?.let { bmp ->
            BitmapDrawable(context.resources, bmp)
        }
    }.getOrNull()
}

@Composable
private fun StickerPreviewDialog(
    entry: StickerEntry,
    onShowDetails: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val hasAudio = entry.soundFileName != null

    val drawable by produceState<Drawable?>(initialValue = null, key1 = entry.imageFileName) {
        value = withContext(Dispatchers.IO) {
            val file = File(StickerPackStore.packDir(appContext), entry.imageFileName)
            if (!file.isFile) return@withContext null
            loadAnimatedOrStaticDrawable(appContext, file)
        }
    }

    var isPlaying by remember(entry.id) { mutableStateOf(true) }
    var isMuted by remember(entry.id) { mutableStateOf(false) }
    var isAudioPrepared by remember(entry.id) { mutableStateOf(false) }
    val playerGuard = remember(entry.id) { createAndroidMediaPlayerGuard() }

    fun releaseAudio() {
        isAudioPrepared = false
        playerGuard.releaseCurrent()
    }

    fun startAudioSynced(currentDrawable: Drawable?, soundFilePath: String) {
        releaseAudio()
        playerGuard.prepare(
            create = { MediaPlayer() },
            configure = { sessionToken, mp ->
                mp.setDataSource(soundFilePath)
                val vol = if (isMuted) 0f else 1f
                mp.setVolume(vol, vol)
                mp.setOnCompletionListener {
                    playerGuard.runIfActive(sessionToken) { activePlayer ->
                        if (!isPlaying) return@runIfActive
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            (currentDrawable as? AnimatedImageDrawable)?.let { anim ->
                                anim.stop()
                                anim.start()
                            }
                        }
                        runCatching {
                            activePlayer.seekTo(0)
                            activePlayer.start()
                        }.onFailure {
                            isAudioPrepared = false
                            playerGuard.releaseIfActive(sessionToken)
                        }
                    }
                }
                mp.setOnErrorListener { failedPlayer, _, _ ->
                    playerGuard.onError(sessionToken, failedPlayer) {
                        isAudioPrepared = false
                    }
                    true
                }
                mp.setOnPreparedListener { readyMp ->
                    playerGuard.onPrepared(
                        token = sessionToken,
                        player = readyMp,
                        onFailure = { isAudioPrepared = false },
                    ) { readyPlayer ->
                        if (!isPlaying) {
                            isAudioPrepared = false
                            playerGuard.releaseIfActive(sessionToken)
                        } else {
                            isAudioPrepared = true
                            val latestVol = if (isMuted) 0f else 1f
                            readyPlayer.setVolume(latestVol, latestVol)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                (currentDrawable as? AnimatedImageDrawable)?.let { anim ->
                                    anim.stop()
                                    anim.start()
                                }
                            }
                            readyPlayer.start()
                        }
                    }
                }
                mp.prepareAsync()
            },
        )
    }

    LaunchedEffect(entry.id, drawable, isPlaying) {
        val currentDrawable = drawable ?: return@LaunchedEffect
        if (isPlaying) {
            if (hasAudio) {
                val soundFile = entry.soundFileName ?: return@LaunchedEffect
                val soundFilePath = withContext(Dispatchers.IO) {
                    val file = File(StickerPackStore.packDir(appContext), soundFile)
                    file.takeIf { it.isFile }?.absolutePath
                } ?: return@LaunchedEffect
                startAudioSynced(currentDrawable, soundFilePath)
            }
        } else {
            releaseAudio()
        }
    }

    LaunchedEffect(isMuted) {
        if (!isAudioPrepared) return@LaunchedEffect
        val vol = if (isMuted) 0f else 1f
        playerGuard.withActivePlayer { mp ->
            runCatching { mp.setVolume(vol, vol) }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, entry.id) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                isPlaying = false
                releaseAudio()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching { (drawable as? AnimatedImageDrawable)?.stop() }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            isAudioPrepared = false
            playerGuard.dispose()
        }
    }

    DisposableEffect(drawable) {
        val current = drawable
        onDispose {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { (current as? AnimatedImageDrawable)?.stop() }
            }
        }
    }

    AlertDialog(
        onDismissRequest = {
            playerGuard.dispose()
            onDismiss()
        },
        containerColor = CardDark,
        shape = RoundedCornerShape(16.dp),
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Vista previa",
                    color = TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (hasAudio) StatusGreenBg else SurfaceDark,
                    border = BorderStroke(
                        1.dp,
                        if (hasAudio) StatusGreenBorder else BorderDark,
                    ),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = if (hasAudio) {
                                Icons.AutoMirrored.Rounded.VolumeUp
                            } else {
                                Icons.AutoMirrored.Rounded.VolumeOff
                            },
                            contentDescription = null,
                            tint = if (hasAudio) StatusGreen else TextMuted,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = if (hasAudio) "Con audio" else "Sin audio",
                            color = if (hasAudio) StatusGreen else TextMuted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(InputDark),
                    contentAlignment = Alignment.Center,
                ) {
                    val activeDrawable = drawable
                    if (activeDrawable != null) {
                        AndroidView(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(10.dp),
                            factory = { ctx ->
                                ImageView(ctx).apply {
                                    scaleType = ImageView.ScaleType.FIT_CENTER
                                    adjustViewBounds = true
                                }
                            },
                            update = { imageView ->
                                if (imageView.drawable !== activeDrawable) {
                                    imageView.setImageDrawable(activeDrawable)
                                }
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                    val anim = activeDrawable as? AnimatedImageDrawable
                                    if (anim != null) {
                                        anim.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                                        if (isPlaying) {
                                            if (!anim.isRunning) {
                                                imageView.post {
                                                    if (isPlaying) anim.start()
                                                }
                                            }
                                        } else if (anim.isRunning) {
                                            anim.stop()
                                        }
                                    }
                                }
                            },
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.EmojiEmotions,
                            contentDescription = null,
                            tint = TextMuted,
                            modifier = Modifier.size(36.dp),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        onClick = { isPlaying = !isPlaying },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        color = SurfaceDark,
                        border = BorderStroke(1.dp, BorderDark),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                tint = TextPrimary,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (isPlaying) "Pausar" else "Reproducir",
                                color = TextPrimary,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }

                    if (hasAudio) {
                        Surface(
                            onClick = { isMuted = !isMuted },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            color = if (isMuted) SurfaceDark else StatusGreenBg,
                            border = BorderStroke(
                                1.dp,
                                if (isMuted) BorderDark else StatusGreenBorder,
                            ),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                Icon(
                                    imageVector = if (isMuted) {
                                        Icons.AutoMirrored.Rounded.VolumeOff
                                    } else {
                                        Icons.AutoMirrored.Rounded.VolumeUp
                                    },
                                    contentDescription = null,
                                    tint = if (isMuted) TextMuted else StatusGreen,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (isMuted) "Silenciado" else "Sonido",
                                    color = if (isMuted) TextMuted else StatusGreen,
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    playerGuard.dispose()
                    onShowDetails()
                },
            ) {
                Icon(
                    imageVector = Icons.Rounded.Info,
                    contentDescription = null,
                    tint = TextMuted,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = "Detalles",
                    color = TextMuted,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        },
        confirmButton = {
            Surface(
                onClick = {
                    playerGuard.dispose()
                    onDismiss()
                },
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
    val appContext = LocalContext.current.applicationContext
    val probed by produceState(
        initialValue = ProbedStickerSpecs(512, 512, 0L),
        key1 = entry.id,
    ) {
        value = withContext(Dispatchers.IO) {
            val dir = StickerPackStore.packDir(appContext)
            val webpFile = File(dir, entry.imageFileName)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (webpFile.isFile) {
                runCatching { BitmapFactory.decodeFile(webpFile.absolutePath, opts) }
            }
            val w = opts.outWidth.takeIf { it > 0 } ?: 512
            val h = opts.outHeight.takeIf { it > 0 } ?: 512

            val soundName = entry.soundFileName
            val audioDurMs = if (!soundName.isNullOrBlank()) {
                StickerConverter.probeDurationMs(File(dir, soundName))
            } else {
                0L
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
