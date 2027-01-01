package io.github.leaandroo.downloadany.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.EmojiEmotions
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.KeyboardDoubleArrowRight
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.leaandroo.downloadany.core.DetectedPlatform
import io.github.leaandroo.downloadany.core.DownloadConfig
import io.github.leaandroo.downloadany.core.DownloadMode
import io.github.leaandroo.downloadany.core.YtDlpConfigBuilder
import io.github.leaandroo.downloadany.service.DownloadEngineState
import io.github.leaandroo.downloadany.service.DownloadQueueItem
import io.github.leaandroo.downloadany.service.QueueItemStatus
import io.github.leaandroo.downloadany.service.RuntimeState
import io.github.leaandroo.downloadany.service.UpdateStatus
import io.github.leaandroo.downloadany.service.formatEta
import java.util.Locale
import io.github.leaandroo.downloadany.ui.theme.AccentAmber
import io.github.leaandroo.downloadany.ui.theme.AccentCoral
import io.github.leaandroo.downloadany.ui.theme.AccentViolet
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DownloadScreen(
    url: String,
    config: DownloadConfig,
    downloadYoutubePlaylist: Boolean,
    asWhatsAppSticker: Boolean,
    engineState: DownloadEngineState,
    onUrlChange: (String) -> Unit,
    onModeChange: (DownloadMode) -> Unit,
    onYoutubePlaylistChange: (Boolean) -> Unit,
    onWhatsAppStickerChange: (Boolean) -> Unit,
    onPickVideoForSticker: () -> Unit,
    onStartDownload: () -> Unit,
    onRetryRuntime: () -> Unit,
    onChooseFolder: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    inputFeedback: String? = null,
    onDismissInputFeedback: () -> Unit = {},
    onCancelQueueItem: (String) -> Unit = {},
    onCancelAllQueue: () -> Unit = {},
    onRetryQueueItem: (String) -> Unit = {},
    onOpenQueueItem: (DownloadQueueItem) -> Unit = {},
    onShareQueueItem: (DownloadQueueItem) -> Unit = {},
    onRemoveQueueItem: (String) -> Unit = {},
    onClearFinishedQueue: () -> Unit = {},
    clipboardSuggestion: Pair<String, DetectedPlatform>? = null,
    onAcceptClipboardSuggestion: () -> Unit = {},
    onDismissClipboardSuggestion: () -> Unit = {},
    onMarkClipboardHandled: (String) -> Unit = {},
) {
    val clipboardManager = LocalClipboardManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var showServices by rememberSaveable { mutableStateOf(false) }

    val trimmedUrl = url.trim()
    val hasUrl = trimmedUrl.isNotEmpty()
    val queue = engineState.queue
    val hasQueueItems = queue.isNotEmpty()
    val hasActiveDownloads = queue.any { it.status.isActive }
    val isUpdating = engineState.updateStatus is UpdateStatus.Updating
    val detectedPlatform = remember(trimmedUrl) {
        if (trimmedUrl.isEmpty()) null else DetectedPlatform.detect(trimmedUrl)
    }
    val isYouTube = detectedPlatform == DetectedPlatform.YouTube

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PureBlack)
            .padding(horizontal = 16.dp),
    ) {
        // Top bar: centered `+ Servicios compatibles` pill + top-right folder icon button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(modifier = Modifier.size(48.dp))

            Surface(
                onClick = { showServices = !showServices },
                shape = CircleShape,
                color = if (showServices) SurfaceDark else Color.Transparent,
            ) {
                Row(
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF222222)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (showServices) Icons.Rounded.Close else Icons.Rounded.Add,
                            contentDescription = null,
                            tint = TextSecondary,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                    Text(
                        text = "Servicios compatibles",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }

            Surface(
                onClick = onChooseFolder,
                modifier = Modifier.size(48.dp),
                shape = CircleShape,
                color = SurfaceDark,
                border = BorderStroke(1.dp, if (hasActiveDownloads) Color(0xFF525252) else BorderDark),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Folder,
                        contentDescription = "Elegir carpeta",
                        tint = TextSecondary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        // Collapsible supported services panel
        AnimatedVisibility(visible = showServices) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 8.dp),
                shape = RoundedCornerShape(14.dp),
                color = CardDark,
                border = BorderStroke(1.dp, BorderDark),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ServiceChip("YouTube", PlatformYouTube)
                        ServiceChip("Twitter", PlatformTwitter)
                        ServiceChip("Instagram", PlatformInstagram)
                    }
                    Text(
                        text = "Pegá el enlace directo y se detecta automáticamente.",
                        color = TextMuted,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }

        // Main content area: centered when queue is empty, top-anchored when inline queue is visible
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(top = if (hasQueueItems) 10.dp else 0.dp, bottom = if (hasQueueItems) 12.dp else 0.dp),
            verticalArrangement = if (hasQueueItems) Arrangement.Top else Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AnimatedVisibility(visible = clipboardSuggestion != null) {
                clipboardSuggestion?.let { (suggestedUrl, platform) ->
                    val badgeColor = when (platform) {
                        DetectedPlatform.YouTube -> PlatformYouTube
                        DetectedPlatform.Twitter -> PlatformTwitter
                        DetectedPlatform.Instagram -> PlatformInstagram
                        DetectedPlatform.Other -> StatusGreen
                        DetectedPlatform.Invalid -> TextMuted
                    }
                    val platformLabel = if (platform == DetectedPlatform.Other) "GIF" else platform.label
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp),
                        shape = RoundedCornerShape(14.dp),
                        color = CardDark,
                        border = BorderStroke(1.dp, Color(0xFF2E2E2E)),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(badgeColor),
                                    )
                                    Text(
                                        text = "¿Descargar este link de $platformLabel?",
                                        color = TextPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = suggestedUrl,
                                    color = TextMuted,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }

                            Surface(
                                onClick = {
                                    keyboardController?.hide()
                                    showServices = false
                                    onAcceptClipboardSuggestion()
                                },
                                shape = RoundedCornerShape(10.dp),
                                color = PillWhite,
                            ) {
                                Text(
                                    text = if (hasActiveDownloads) "Encolar" else "Descargar",
                                    color = OnPillWhite,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                )
                            }

                            Surface(
                                onClick = onDismissClipboardSuggestion,
                                modifier = Modifier.size(36.dp),
                                shape = RoundedCornerShape(10.dp),
                                color = SurfaceDark,
                                border = BorderStroke(1.dp, BorderDark),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Descartar sugerencia",
                                        tint = TextSecondary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // URL input pill
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(InputDark)
                    .border(
                        width = 1.dp,
                        color = if (hasUrl) Color(0xFFE5E5E5) else Color(0xFF8A8A8A),
                        shape = RoundedCornerShape(14.dp),
                    )
                    .padding(start = 8.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    onClick = { if (hasUrl) onUrlChange("") },
                    enabled = hasUrl,
                    modifier = Modifier.size(32.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = Color.Transparent,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Borrar enlace",
                            tint = if (hasUrl) TextSecondary else Color(0xFF4A4A4A),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (url.isEmpty()) {
                        Text(
                            text = "Pegá el enlace acá",
                            color = TextMuted,
                            fontSize = 14.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = url,
                        onValueChange = onUrlChange,
                        singleLine = true,
                        textStyle = TextStyle(
                            color = TextPrimary,
                            fontSize = 14.sp,
                            fontFamily = FontFamily.Monospace,
                        ),
                        cursorBrush = SolidColor(PillWhite),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                keyboardController?.hide()
                                if (!isUpdating) {
                                    showServices = false
                                    onStartDownload()
                                }
                            },
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                val activeSubmit = hasUrl && !isUpdating
                Surface(
                    onClick = {
                        keyboardController?.hide()
                        if (!isUpdating) {
                            showServices = false
                            onStartDownload()
                        }
                    },
                    modifier = Modifier.size(36.dp),
                    shape = RoundedCornerShape(10.dp),
                    color = if (activeSubmit) PillWhite else Color(0xFF1A1A1A),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.KeyboardDoubleArrowRight,
                            contentDescription = "Descargar",
                            tint = if (activeSubmit) OnPillWhite else TextMuted,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Controls row: segmented mode selector + Pegar button
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(SurfaceDark)
                        .border(1.dp, BorderDark, RoundedCornerShape(12.dp))
                        .padding(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DownloadMode.entries.forEach { mode ->
                        val selected = config.mode == mode
                        val (icon, accent) = when (mode) {
                            DownloadMode.VideoAndAudio -> Icons.Rounded.AutoAwesome to AccentAmber
                            DownloadMode.AudioOnly -> Icons.Rounded.MusicNote to AccentViolet
                            DownloadMode.VideoOnly -> Icons.AutoMirrored.Rounded.VolumeOff to AccentCoral
                        }
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) PillWhite else Color.Transparent)
                                .selectable(
                                    selected = selected,
                                    role = Role.Tab,
                                    onClick = { onModeChange(mode) },
                                )
                                .defaultMinSize(minHeight = 40.dp)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = mode.label,
                                color = if (selected) OnPillWhite else TextSecondary,
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                Surface(
                    onClick = {
                        val clip = clipboardManager.getText()?.text?.trim().orEmpty()
                        if (clip.isNotEmpty()) {
                            onUrlChange(clip)
                            onMarkClipboardHandled(clip)
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    color = SurfaceDark,
                    border = BorderStroke(1.dp, BorderDark),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentPaste,
                            contentDescription = null,
                            tint = Color(0xFFD4A373),
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "Pegar",
                            color = TextSecondary,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Android-exclusive WhatsApp animated sticker with audio toggle + local file picker
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (asWhatsAppSticker) StatusGreenBg else SurfaceDark,
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (asWhatsAppSticker) StatusGreenBorder else BorderDark,
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .toggleable(
                                value = asWhatsAppSticker,
                                role = Role.Checkbox,
                                onValueChange = onWhatsAppStickerChange,
                            )
                            .defaultMinSize(minHeight = 40.dp)
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.EmojiEmotions,
                            contentDescription = null,
                            tint = if (asWhatsAppSticker) StatusGreen else TextMuted,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = "Sticker para WhatsApp",
                            color = if (asWhatsAppSticker) StatusGreen else TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = if (asWhatsAppSticker) FontWeight.SemiBold else FontWeight.Normal,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }

                AnimatedVisibility(visible = asWhatsAppSticker) {
                    Surface(
                        onClick = onPickVideoForSticker,
                        enabled = !isUpdating,
                        shape = RoundedCornerShape(10.dp),
                        color = SurfaceDark,
                        border = BorderStroke(1.dp, BorderDark),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.VideoLibrary,
                                contentDescription = null,
                                tint = TextSecondary,
                                modifier = Modifier.size(15.dp),
                            )
                            Text(
                                text = "Elegir archivo",
                                color = TextSecondary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Stable fixed-height metadata row (ZERO layout shift when pasting URL)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (detectedPlatform != null) {
                    PlatformBadge(platform = detectedPlatform)
                } else {
                    Spacer(modifier = Modifier.width(1.dp))
                }

                if (isYouTube) {
                    val dedicatedPlaylist = remember(trimmedUrl) {
                        YtDlpConfigBuilder.isDedicatedYoutubePlaylistUrl(trimmedUrl)
                    }
                    val playlistChecked = downloadYoutubePlaylist || dedicatedPlaylist
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .then(
                                if (!dedicatedPlaylist) {
                                    Modifier.toggleable(
                                        value = downloadYoutubePlaylist,
                                        role = Role.Checkbox,
                                        onValueChange = onYoutubePlaylistChange,
                                    )
                                } else {
                                    Modifier
                                },
                            )
                            .defaultMinSize(minHeight = 40.dp)
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(if (playlistChecked) PillWhite else SurfaceDark)
                                .border(
                                    width = 1.dp,
                                    color = if (playlistChecked) PillWhite else Color(0xFF424242),
                                    shape = RoundedCornerShape(5.dp),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (playlistChecked) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = OnPillWhite,
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                        }
                        Text(
                            text = "Playlist",
                            color = TextSecondary,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            if (!inputFeedback.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = StatusRedBg,
                    border = BorderStroke(1.dp, StatusRedBorder),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = inputFeedback,
                            color = StatusRed,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            modifier = Modifier.weight(1f),
                        )
                        Surface(
                            onClick = onDismissInputFeedback,
                            modifier = Modifier.size(28.dp),
                            shape = RoundedCornerShape(8.dp),
                            color = Color.Transparent,
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Cerrar aviso",
                                    tint = StatusRed,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    }
                }
            }

            if (hasQueueItems) {
                Spacer(modifier = Modifier.height(10.dp))
                InlineDownloadQueuePanel(
                    queue = queue,
                    maxConcurrent = config.effectiveMaxConcurrentDownloads(),
                    onCancelItem = onCancelQueueItem,
                    onCancelAll = onCancelAllQueue,
                    onRetryItem = onRetryQueueItem,
                    onOpenItem = onOpenQueueItem,
                    onShareItem = onShareQueueItem,
                    onRemoveItem = onRemoveQueueItem,
                    onClearFinished = onClearFinishedQueue,
                )
            }
        }

        // Minimal bottom status row: runtime dot · format summary · folder label
        val failedRuntime = engineState.runtimeState as? RuntimeState.Failed
        if (failedRuntime != null) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp),
                shape = RoundedCornerShape(12.dp),
                color = StatusRedBg,
                border = BorderStroke(1.dp, StatusRedBorder),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = failedRuntime.message,
                        color = StatusRed,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        onClick = onRetryRuntime,
                        shape = RoundedCornerShape(8.dp),
                        color = PillWhite,
                    ) {
                        Text(
                            text = "Reintentar",
                            color = OnPillWhite,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }
            }

            if (!inputFeedback.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = StatusRedBg,
                    border = BorderStroke(1.dp, StatusRedBorder),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = inputFeedback,
                            color = StatusRed,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            modifier = Modifier.weight(1f),
                        )
                        Surface(
                            onClick = onDismissInputFeedback,
                            modifier = Modifier.size(28.dp),
                            shape = RoundedCornerShape(8.dp),
                            color = Color.Transparent,
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Cerrar aviso",
                                    tint = StatusRed,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    }
                }
            }

            if (hasQueueItems) {
                Spacer(modifier = Modifier.height(10.dp))
                InlineDownloadQueuePanel(
                    queue = queue,
                    maxConcurrent = config.effectiveMaxConcurrentDownloads(),
                    onCancelItem = onCancelQueueItem,
                    onCancelAll = onCancelAllQueue,
                    onRetryItem = onRetryQueueItem,
                    onOpenItem = onOpenQueueItem,
                    onShareItem = onShareQueueItem,
                    onRemoveItem = onRemoveQueueItem,
                    onClearFinished = onClearFinishedQueue,
                )
            }
        }

        val (runtimeLabel, runtimeColor) = when (engineState.runtimeState) {
            is RuntimeState.Preparing -> "Iniciando..." to AccentAmber
            is RuntimeState.Ready -> "Listo" to StatusGreen
            is RuntimeState.Failed -> "Error" to StatusRed
        }
        val formatSummary = remember(config) { formatSummaryText(config) }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(runtimeColor),
                )
                Text(
                    text = runtimeLabel,
                    color = TextMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                )
            }

            Text(
                text = " · ",
                color = Color(0xFF4A4A4A),
                fontSize = 12.sp,
            )

            Text(
                text = formatSummary,
                color = TextMuted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onOpenSettings)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )

            Text(
                text = " · ",
                color = Color(0xFF4A4A4A),
                fontSize = 12.sp,
            )

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onChooseFolder)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Folder,
                    contentDescription = null,
                    tint = TextMuted,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = config.outputFolderLabel,
                    color = TextMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ServiceChip(
    label: String,
    dotColor: Color,
) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(SurfaceDark)
            .border(1.dp, BorderDark, CircleShape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = label,
            color = TextSecondary,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun PlatformBadge(platform: DetectedPlatform) {
    val (dotColor, textColor) = when (platform) {
        DetectedPlatform.YouTube -> PlatformYouTube to TextSecondary
        DetectedPlatform.Twitter -> PlatformTwitter to TextSecondary
        DetectedPlatform.Instagram -> PlatformInstagram to TextSecondary
        DetectedPlatform.Other -> Color(0xFF9CA3AF) to TextMuted
        DetectedPlatform.Invalid -> AccentAmber to AccentAmber
    }

    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(SurfaceDark)
            .border(1.dp, BorderDark, CircleShape)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = platform.label,
            color = textColor,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

private fun formatSummaryText(config: DownloadConfig): String {
    return when (config.mode) {
        DownloadMode.VideoAndAudio -> "${config.quality.label} · ${config.videoContainer.label}"
        DownloadMode.AudioOnly -> "Audio · ${config.audioFormat.label}"
        DownloadMode.VideoOnly -> "Sin audio · ${config.quality.label}"
    }
}

@Composable
private fun InlineDownloadQueuePanel(
    queue: List<DownloadQueueItem>,
    maxConcurrent: Int,
    onCancelItem: (String) -> Unit,
    onCancelAll: () -> Unit,
    onRetryItem: (String) -> Unit,
    onOpenItem: (DownloadQueueItem) -> Unit,
    onShareItem: (DownloadQueueItem) -> Unit,
    onRemoveItem: (String) -> Unit,
    onClearFinished: () -> Unit,
) {
    val activeCount = queue.count { it.status.isActive }
    val queuedCount = queue.count { it.status == QueueItemStatus.Queued }
    val inFlightCount = queue.count { it.status.isInFlight }
    val clearableCount = queue.count { it.status.isClearable }

    val summaryText = remember(activeCount, queuedCount, queue.size, maxConcurrent) {
        buildList {
            if (activeCount > 0) {
                add(if (activeCount == 1) "1 activa" else "$activeCount activas")
            }
            if (queuedCount > 0) {
                add("$queuedCount en cola")
            }
            if (isEmpty()) {
                add(if (queue.size == 1) "1 finalizada" else "${queue.size} finalizadas")
            }
            add("máx. $maxConcurrent")
        }.joinToString(" · ")
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "Cola de descargas",
                    color = TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = summaryText,
                    color = TextMuted,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (inFlightCount > 1) {
                    Surface(
                        onClick = onCancelAll,
                        shape = RoundedCornerShape(8.dp),
                        color = StatusRedBg,
                        border = BorderStroke(1.dp, StatusRedBorder),
                    ) {
                        Text(
                            text = "Cancelar todo",
                            color = StatusRed,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
                if (clearableCount > 0) {
                    Surface(
                        onClick = onClearFinished,
                        shape = RoundedCornerShape(8.dp),
                        color = SurfaceDark,
                        border = BorderStroke(1.dp, BorderDark),
                    ) {
                        Text(
                            text = "Limpiar finalizadas",
                            color = TextSecondary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }

        queue.forEach { item ->
            InlineQueueItemCard(
                item = item,
                onCancel = { onCancelItem(item.id) },
                onRetry = { onRetryItem(item.id) },
                onOpen = { onOpenItem(item) },
                onShare = { onShareItem(item) },
                onRemove = { onRemoveItem(item.id) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InlineQueueItemCard(
    item: DownloadQueueItem,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onRemove: () -> Unit,
) {
    val (dotColor, badgeBg, badgeBorder, badgeText) = when (item.status) {
        QueueItemStatus.Queued -> Quadruple(
            Color(0xFF9CA3AF),
            Color(0xFF1A1A1D),
            Color(0xFF2C2C32),
            Color(0xFFC8C8D0),
        )
        QueueItemStatus.Downloading -> Quadruple(
            Color(0xFF60A5FA),
            Color(0xFF111C2B),
            Color(0xFF233B5C),
            Color(0xFF93C5FD),
        )
        QueueItemStatus.Processing -> Quadruple(
            AccentAmber,
            Color(0xFF241C0D),
            Color(0xFF4A3916),
            Color(0xFFFBD38D),
        )
        QueueItemStatus.Completed -> Quadruple(
            StatusGreen,
            StatusGreenBg,
            StatusGreenBorder,
            Color(0xFF86EFAC),
        )
        QueueItemStatus.Failed -> Quadruple(
            StatusRed,
            StatusRedBg,
            StatusRedBorder,
            Color(0xFFFF9AA4),
        )
        QueueItemStatus.Cancelled -> Quadruple(
            Color(0xFF9A9A9A),
            Color(0xFF1A1A1A),
            Color(0xFF2D2D2D),
            Color(0xFFA8A8A8),
        )
    }

    val platformColor = when (item.platform) {
        DetectedPlatform.YouTube -> PlatformYouTube
        DetectedPlatform.Twitter -> PlatformTwitter
        DetectedPlatform.Instagram -> PlatformInstagram
        DetectedPlatform.Other -> StatusGreen
        DetectedPlatform.Invalid -> TextMuted
    }

    val cardBorder = when (item.status) {
        QueueItemStatus.Failed -> StatusRedBorder
        QueueItemStatus.Completed -> StatusGreenBorder
        else -> BorderDark
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = CardDark,
        border = BorderStroke(1.dp, cardBorder),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Top line: platform dot + title/URL on the left, status badge on the right
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(platformColor),
                    )

                    Text(
                        text = item.displayTitle(),
                        color = TextPrimary,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }

                Surface(
                    shape = CircleShape,
                    color = badgeBg,
                    border = BorderStroke(1.dp, badgeBorder),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                        Text(
                            text = item.status.label,
                            color = badgeText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            // Body depending on item status
            when (item.status) {
                QueueItemStatus.Queued -> {
                    val playlistBadge = item.effectivePlaylistBadge()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (playlistBadge != null) {
                                "Esperando turno · $playlistBadge"
                            } else {
                                "Esperando turno en la cola..."
                            },
                            color = TextMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = item.formatTag(),
                            color = TextMuted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }

                QueueItemStatus.Downloading,
                QueueItemStatus.Processing,
                -> {
                    val showDeterminate = item.stage.isDeterminate && item.progressPercent > 0f
                    val stageText = if (item.stage.detail.isNotBlank()) {
                        "${item.stage.title} · ${item.stage.detail}"
                    } else {
                        item.stage.title
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stageText,
                            color = TextSecondary,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (showDeterminate) {
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = String.format(Locale.US, "%.1f%%", item.progressPercent),
                                color = TextPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }

                    item.effectivePlaylistBadge()?.let { badge ->
                        Text(
                            text = badge,
                            color = TextMuted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }

                    if (showDeterminate) {
                        LinearProgressIndicator(
                            progress = { (item.progressPercent / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(CircleShape),
                            color = PillWhite,
                            trackColor = Color(0xFF262626),
                        )
                        if (item.progressEtaSeconds > 0L) {
                            Text(
                                text = "Restante ${formatEta(item.progressEtaSeconds)}",
                                color = TextMuted,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(CircleShape),
                            color = PillWhite,
                            trackColor = Color(0xFF262626),
                        )
                    }
                }

                QueueItemStatus.Completed -> {
                    val subtitle = when {
                        item.stickerCreated -> item.message.ifBlank { "Agregado a tu paquete de WhatsApp." }
                        item.savedFiles.size > 1 -> "${item.savedFiles.size} archivos guardados · ${item.formatTag()}"
                        else -> "Listo · ${item.formatTag()}"
                    }
                    Text(
                        text = subtitle,
                        color = Color(0xFF86C99E),
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                QueueItemStatus.Failed -> {
                    val errText = buildString {
                        append(item.message.ifBlank { "Error al descargar." })
                        if (item.errorLogSaved) {
                            append(" Más detalles en error-log.txt.")
                        }
                    }
                    Text(
                        text = errText,
                        color = Color(0xFFFFA4AD),
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                    if (item.logs.isNotEmpty()) {
                        ErrorLogsDrawer(
                            logs = item.logs,
                            showCardWrapper = false,
                            showLineCount = false,
                            resetKey = item.id to item.runId,
                        )
                    }
                }

                QueueItemStatus.Cancelled -> {
                    Text(
                        text = item.message.ifBlank { "Descarga cancelada." },
                        color = TextMuted,
                        fontSize = 12.sp,
                    )
                }
            }

            // Individual item action buttons
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                when (item.status) {
                    QueueItemStatus.Queued,
                    QueueItemStatus.Downloading,
                    QueueItemStatus.Processing,
                    -> {
                        Surface(
                            onClick = onCancel,
                            shape = RoundedCornerShape(8.dp),
                            color = StatusRedBg,
                            border = BorderStroke(1.dp, StatusRedBorder),
                        ) {
                            Text(
                                text = "Cancelar",
                                color = StatusRed,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }

                    QueueItemStatus.Completed -> {
                        if (item.stickerCreated || item.savedFiles.isNotEmpty()) {
                            Surface(
                                onClick = onOpen,
                                shape = RoundedCornerShape(8.dp),
                                color = PillWhite,
                            ) {
                                Text(
                                    text = if (item.stickerCreated) "Ver stickers" else "Abrir",
                                    color = OnPillWhite,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                        if (!item.stickerCreated && item.savedFiles.isNotEmpty()) {
                            Surface(
                                onClick = onShare,
                                shape = RoundedCornerShape(8.dp),
                                color = SurfaceDark,
                                border = BorderStroke(1.dp, BorderDark),
                            ) {
                                Text(
                                    text = "Compartir",
                                    color = TextSecondary,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                        Surface(
                            onClick = onRemove,
                            shape = RoundedCornerShape(8.dp),
                            color = SurfaceDark,
                            border = BorderStroke(1.dp, BorderDark),
                        ) {
                            Text(
                                text = "Quitar",
                                color = TextMuted,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }

                    QueueItemStatus.Failed,
                    QueueItemStatus.Cancelled,
                    -> {
                        Surface(
                            onClick = onRetry,
                            shape = RoundedCornerShape(8.dp),
                            color = PillWhite,
                        ) {
                            Text(
                                text = "Reintentar",
                                color = OnPillWhite,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                        Surface(
                            onClick = onRemove,
                            shape = RoundedCornerShape(8.dp),
                            color = SurfaceDark,
                            border = BorderStroke(1.dp, BorderDark),
                        ) {
                            Text(
                                text = "Quitar",
                                color = TextMuted,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

private data class Quadruple<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D,
)
