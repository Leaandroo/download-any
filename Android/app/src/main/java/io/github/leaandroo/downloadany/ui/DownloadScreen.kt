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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.KeyboardDoubleArrowRight
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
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
import io.github.leaandroo.downloadany.service.DownloadEngineState
import io.github.leaandroo.downloadany.service.DownloadStatus
import io.github.leaandroo.downloadany.service.RuntimeState
import io.github.leaandroo.downloadany.service.UpdateStatus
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
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DownloadScreen(
    url: String,
    config: DownloadConfig,
    downloadYoutubePlaylist: Boolean,
    engineState: DownloadEngineState,
    onUrlChange: (String) -> Unit,
    onModeChange: (DownloadMode) -> Unit,
    onYoutubePlaylistChange: (Boolean) -> Unit,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onChooseFolder: () -> Unit,
    onOpenSettings: () -> Unit,
    onClearLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val clipboardManager = LocalClipboardManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var showServices by remember { mutableStateOf(false) }

    val trimmedUrl = url.trim()
    val hasUrl = trimmedUrl.isNotEmpty()
    val isRunning = engineState.downloadStatus is DownloadStatus.Running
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
            Spacer(modifier = Modifier.size(38.dp))

            Surface(
                onClick = { showServices = !showServices },
                shape = CircleShape,
                color = if (showServices) SurfaceDark else Color.Transparent,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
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
                modifier = Modifier.size(38.dp),
                shape = CircleShape,
                color = SurfaceDark,
                border = BorderStroke(1.dp, if (isRunning) Color(0xFF525252) else BorderDark),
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

        // Main vertically-centered area (clean pure-black empty space above, NO mascot/title)
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // URL input pill
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(InputDark)
                    .border(
                        width = 1.dp,
                        color = if (hasUrl || isRunning) Color(0xFFE5E5E5) else Color(0xFF8A8A8A),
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
                                if (!isRunning && !isUpdating) {
                                    showServices = false
                                    onStartDownload()
                                }
                            },
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (isRunning) {
                    Surface(
                        onClick = onCancelDownload,
                        modifier = Modifier.size(36.dp),
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0xFF3A1518),
                        border = BorderStroke(1.dp, Color(0xFF7F2630)),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Cancelar descarga",
                                tint = StatusRed,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                } else {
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
                            DownloadMode.VideoOnly -> Icons.Rounded.VolumeOff to AccentCoral
                        }
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) PillWhite else Color.Transparent)
                                .clickable { onModeChange(mode) }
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
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onYoutubePlaylistChange(!downloadYoutubePlaylist) }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(if (downloadYoutubePlaylist) PillWhite else SurfaceDark)
                                .border(
                                    width = 1.dp,
                                    color = if (downloadYoutubePlaylist) PillWhite else Color(0xFF424242),
                                    shape = RoundedCornerShape(5.dp),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (downloadYoutubePlaylist) {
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

            // Progress / Status feedback
            Spacer(modifier = Modifier.height(8.dp))

            when (val status = engineState.downloadStatus) {
                is DownloadStatus.Idle -> Unit

                is DownloadStatus.Running -> {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = CardDark,
                        border = BorderStroke(1.dp, BorderDark),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val pctText = String.format(Locale.US, "%.1f%%", engineState.progressPercent)
                                Text(
                                    text = if (engineState.progressPercent > 0f) {
                                        "Descargando · $pctText"
                                    } else {
                                        "Preparando descarga..."
                                    },
                                    color = TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    fontFamily = FontFamily.Monospace,
                                )
                                if (engineState.progressEtaSeconds > 0L) {
                                    Text(
                                        text = formatEta(engineState.progressEtaSeconds),
                                        color = TextMuted,
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                            }

                            if (engineState.progressPercent > 0f) {
                                LinearProgressIndicator(
                                    progress = { (engineState.progressPercent / 100f).coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(5.dp)
                                        .clip(CircleShape),
                                    color = PillWhite,
                                    trackColor = Color(0xFF262626),
                                )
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
                    }
                }

                is DownloadStatus.Success -> {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = StatusGreenBg,
                        border = BorderStroke(1.dp, StatusGreenBorder),
                    ) {
                        Text(
                            text = status.message,
                            color = StatusGreen,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                        )
                    }
                }

                is DownloadStatus.Error -> {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = StatusRedBg,
                            border = BorderStroke(1.dp, StatusRedBorder),
                        ) {
                            Text(
                                text = status.message,
                                color = StatusRed,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                            )
                        }

                        if (engineState.logs.isNotEmpty()) {
                            ErrorLogsDrawer(
                                logs = engineState.logs,
                                onClearLogs = onClearLogs,
                            )
                        }
                    }
                }
            }
        }

        // Minimal bottom status row: runtime dot · format summary · folder label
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

@Composable
internal fun ErrorLogsDrawer(
    logs: List<String>,
    onClearLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (logs.isEmpty()) return

    val clipboardManager = LocalClipboardManager.current
    var expanded by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = CardDark,
        border = BorderStroke(1.dp, BorderDark),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    onClick = { expanded = !expanded },
                    shape = RoundedCornerShape(8.dp),
                    color = SurfaceDark,
                    border = BorderStroke(1.dp, BorderDark),
                ) {
                    Text(
                        text = if (expanded) {
                            "Ocultar registro (${logs.size}) ▲"
                        } else {
                            "Ver registro (${logs.size}) ▼"
                        },
                        color = TextSecondary,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Surface(
                        onClick = {
                            clipboardManager.setText(AnnotatedString(logs.joinToString("\n")))
                            copied = true
                        },
                        shape = RoundedCornerShape(8.dp),
                        color = if (copied) PillWhite else SurfaceDark,
                        border = BorderStroke(1.dp, if (copied) PillWhite else BorderDark),
                    ) {
                        Text(
                            text = if (copied) "Copiado ✓" else "Copiar registro",
                            color = if (copied) OnPillWhite else TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = if (copied) FontWeight.SemiBold else FontWeight.Normal,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }

                    if (expanded) {
                        Surface(
                            onClick = {
                                expanded = false
                                copied = false
                                onClearLogs()
                            },
                            shape = RoundedCornerShape(8.dp),
                            color = SurfaceDark,
                            border = BorderStroke(1.dp, BorderDark),
                        ) {
                            Text(
                                text = "Limpiar",
                                color = TextMuted,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }

            AnimatedVisibility(visible = expanded) {
                val recentLogs = remember(logs) { logs.takeLast(80) }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 180.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(InputDark)
                        .border(1.dp, Color(0xFF1F1F1F), RoundedCornerShape(10.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    recentLogs.forEach { line ->
                        Text(
                            text = line,
                            color = Color(0xFF9A9A9A),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 15.sp,
                        )
                    }
                }
            }
        }
    }
}

private fun formatSummaryText(config: DownloadConfig): String {
    return when (config.mode) {
        DownloadMode.VideoAndAudio -> "${config.quality.label} · ${config.videoContainer.label}"
        DownloadMode.AudioOnly -> "Audio · ${config.audioFormat.label}"
        DownloadMode.VideoOnly -> "Sin audio · ${config.quality.label}"
    }
}

private fun formatEta(seconds: Long): String {
    val mins = seconds / 60
    val secs = seconds % 60
    return if (mins > 0) {
        String.format(Locale.US, "%d:%02d", mins, secs)
    } else {
        "${secs}s"
    }
}
