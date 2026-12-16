package io.github.leaandroo.downloadany

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.EmojiEmotions
import androidx.compose.material.icons.rounded.FolderCopy
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.leaandroo.downloadany.service.DownloadStatus
import io.github.leaandroo.downloadany.service.SavedFileRef
import io.github.leaandroo.downloadany.service.formatEta
import io.github.leaandroo.downloadany.stickers.StickerPackState
import io.github.leaandroo.downloadany.stickers.WhatsAppStickerExporter
import io.github.leaandroo.downloadany.ui.AboutScreen
import io.github.leaandroo.downloadany.ui.DownloadScreen
import io.github.leaandroo.downloadany.ui.DownloadViewModel
import io.github.leaandroo.downloadany.ui.DownloadsScreen
import io.github.leaandroo.downloadany.ui.SettingsScreen
import io.github.leaandroo.downloadany.ui.StickerTrimDialog
import io.github.leaandroo.downloadany.ui.StickersScreen
import io.github.leaandroo.downloadany.ui.theme.BorderDark
import io.github.leaandroo.downloadany.ui.theme.CardDark
import io.github.leaandroo.downloadany.ui.theme.DownloadAnyTheme
import io.github.leaandroo.downloadany.ui.theme.InputDark
import io.github.leaandroo.downloadany.ui.theme.OnPillWhite
import io.github.leaandroo.downloadany.ui.theme.PillWhite
import io.github.leaandroo.downloadany.ui.theme.PureBlack
import io.github.leaandroo.downloadany.ui.theme.SurfaceDark
import io.github.leaandroo.downloadany.ui.theme.TextMuted
import io.github.leaandroo.downloadany.ui.theme.TextPrimary
import io.github.leaandroo.downloadany.ui.theme.TextSecondary
import java.io.File
import java.util.Locale

private enum class AppDestination(
    val label: String,
    val icon: ImageVector,
) {
    Download("Descargar", Icons.Rounded.Download),
    Downloads("Descargas", Icons.Rounded.FolderCopy),
    Stickers("Stickers", Icons.Rounded.EmojiEmotions),
    Settings("Ajustes", Icons.Rounded.Settings),
    About("Acerca de", Icons.Rounded.Info),
}

class MainActivity : ComponentActivity() {

    private val viewModel: DownloadViewModel by viewModels()
    private var activeDestination by mutableStateOf(AppDestination.Download)

    private val runtimePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        viewModel.refreshDownloads()
    }

    private val openFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri: Uri? ->
        if (treeUri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching {
                contentResolver.takePersistableUriPermission(treeUri, flags)
            }
            val label = resolveFolderLabel(treeUri)
            viewModel.setOutputFolder(treeUri, label)
        }
    }

    private val addStickerPackLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val validationError = result.data?.getStringExtra(
            WhatsAppStickerExporter.EXTRA_VALIDATION_ERROR,
        )
        when {
            !validationError.isNullOrBlank() -> {
                viewModel.setStickerFeedback(
                    false,
                    "WhatsApp rechazó el paquete: $validationError",
                )
            }

            result.resultCode == RESULT_OK -> {
                viewModel.setStickerFeedback(
                    true,
                    "¡Paquete agregado a WhatsApp!",
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.BLACK),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.BLACK),
        )

        requestRuntimePermissionsIfNeeded()
        handleShareIntent(intent)
        if (intent?.getBooleanExtra("show_whats_new", false) == true) {
            viewModel.showWhatsNewPreview()
        }

        setContent {
            DownloadAnyTheme {
                val url by viewModel.url.collectAsStateWithLifecycle()
                val config by viewModel.config.collectAsStateWithLifecycle()
                val youtubePlaylist by viewModel.downloadYoutubePlaylist.collectAsStateWithLifecycle()
                val asWhatsAppSticker by viewModel.asWhatsAppSticker.collectAsStateWithLifecycle()
                val engineState by viewModel.engineState.collectAsStateWithLifecycle()
                val downloads by viewModel.downloads.collectAsStateWithLifecycle()
                val downloadsFeedback by viewModel.downloadsFeedback.collectAsStateWithLifecycle()
                val stickerPack by viewModel.stickerPack.collectAsStateWithLifecycle()
                val stickerFeedback by viewModel.stickerFeedback.collectAsStateWithLifecycle()
                val stickerBusy by viewModel.stickerBusy.collectAsStateWithLifecycle()
                val stickerProgressText by viewModel.stickerProgressText.collectAsStateWithLifecycle()
                val pendingDownloadTrim by viewModel.pendingDownloadTrim.collectAsStateWithLifecycle()
                val pendingVideoTrim by viewModel.pendingVideoTrim.collectAsStateWithLifecycle()
                val pendingRenameFallback by viewModel.pendingRenameFallback.collectAsStateWithLifecycle()
                val videoTrimBusy by viewModel.videoTrimBusy.collectAsStateWithLifecycle()
                val videoTrimProgressText by viewModel.videoTrimProgressText.collectAsStateWithLifecycle()
                val whatsNewRelease by viewModel.whatsNewRelease.collectAsStateWithLifecycle()
                val updateAvailableModal by viewModel.updateAvailableModal.collectAsStateWithLifecycle()

                LaunchedEffect(engineState.downloadStatus) {
                    val status = engineState.downloadStatus
                    if (status is DownloadStatus.Success) {
                        if (status.stickerCreated) {
                            viewModel.refreshStickerPack()
                        } else {
                            viewModel.refreshDownloads()
                        }
                    }
                }

                Scaffold(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(PureBlack)
                        .statusBarsPadding(),
                    containerColor = PureBlack,
                    bottomBar = {
                        DownloadAnyBottomBar(
                            active = activeDestination,
                            onSelect = { destination ->
                                activeDestination = destination
                                if (destination == AppDestination.Downloads) {
                                    viewModel.refreshDownloads()
                                } else if (destination == AppDestination.Stickers) {
                                    viewModel.refreshStickerPack()
                                }
                            },
                        )
                    },
                ) { innerPadding ->
                    val contentModifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)

                    when (activeDestination) {
                        AppDestination.Download -> DownloadScreen(
                            url = url,
                            config = config,
                            downloadYoutubePlaylist = youtubePlaylist,
                            asWhatsAppSticker = asWhatsAppSticker,
                            engineState = engineState,
                            onUrlChange = viewModel::setUrl,
                            onModeChange = { mode ->
                                viewModel.updateConfig { it.copy(mode = mode) }
                            },
                            onYoutubePlaylistChange = viewModel::setYoutubePlaylist,
                            onWhatsAppStickerChange = viewModel::setAsWhatsAppSticker,
                            onStartDownload = viewModel::startDownload,
                            onCancelDownload = viewModel::cancelDownload,
                            onChooseFolder = { openFolderLauncher.launch(null) },
                            onOpenSettings = { activeDestination = AppDestination.Settings },
                            modifier = contentModifier,
                        )

                        AppDestination.Downloads -> DownloadsScreen(
                            downloads = downloads,
                            feedback = downloadsFeedback,
                            onRefresh = viewModel::refreshDownloads,
                            onRename = viewModel::renameDownload,
                            onDelete = viewModel::deleteDownload,
                            onCreateSticker = viewModel::createStickerFromDownload,
                            onTrimVideo = viewModel::requestTrimVideo,
                            onDismissFeedback = viewModel::dismissDownloadsFeedback,
                            pendingRenameFallback = pendingRenameFallback,
                            onConsumeRenameFallback = viewModel::consumePendingRenameFallback,
                            modifier = contentModifier,
                        )

                        AppDestination.Stickers -> StickersScreen(
                            pack = stickerPack,
                            feedback = stickerFeedback,
                            onAddToWhatsApp = ::exportStickerPackToWhatsApp,
                            onRemoveSticker = viewModel::removeSticker,
                            onRenamePack = viewModel::renameStickerPack,
                            onDismissFeedback = viewModel::dismissStickerFeedback,
                            onGoToDownload = { activeDestination = AppDestination.Download },
                            modifier = contentModifier,
                        )

                        AppDestination.Settings -> SettingsScreen(
                            config = config,
                            onUpdateConfig = viewModel::updateConfig,
                            onChooseFolder = { openFolderLauncher.launch(null) },
                            modifier = contentModifier,
                        )

                        AppDestination.About -> AboutScreen(
                            engineState = engineState,
                            onStartUpdate = viewModel::startUpdate,
                            onClearLogs = viewModel::clearLogs,
                            modifier = contentModifier,
                        )
                    }
                }

                val isEngineRunning = engineState.downloadStatus is DownloadStatus.Running
                val showBusyModal = isEngineRunning || stickerBusy || videoTrimBusy
                if (showBusyModal) {
                    val stage = engineState.currentStage
                    val isStickerPhase = stickerBusy || engineState.isStickerConversion
                    val busyTitle = when {
                        videoTrimBusy -> "Recortando video"
                        isStickerPhase -> "Creando sticker"
                        else -> stage.title.ifBlank { "Descargando" }
                    }
                    val busyDetail = when {
                        videoTrimBusy -> videoTrimProgressText.ifBlank {
                            "Procesando el tramo seleccionado..."
                        }

                        stickerBusy -> stickerProgressText.ifBlank {
                            "Optimizando animación y audio para WhatsApp..."
                        }

                        engineState.isStickerConversion -> stage.detail.ifBlank {
                            engineState.progressLine.ifBlank {
                                "Optimizando animación y audio para WhatsApp..."
                            }
                        }

                        else -> stage.detail.ifBlank { "Procesando..." }
                    }
                    val showDeterminate = isEngineRunning &&
                        !videoTrimBusy &&
                        !isStickerPhase &&
                        stage.isDeterminate &&
                        engineState.progressPercent > 0f
                    val activePlaylistProgress = if (isEngineRunning && !videoTrimBusy && !isStickerPhase) {
                        engineState.playlistProgress
                    } else {
                        null
                    }

                    AlertDialog(
                        onDismissRequest = {},
                        properties = DialogProperties(
                            dismissOnBackPress = false,
                            dismissOnClickOutside = false,
                        ),
                        containerColor = CardDark,
                        shape = RoundedCornerShape(16.dp),
                        title = {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = busyTitle,
                                    color = TextPrimary,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = if (activePlaylistProgress != null) 16.sp else 18.sp,
                                    lineHeight = if (activePlaylistProgress != null) 20.sp else 24.sp,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (activePlaylistProgress != null) {
                                    Surface(
                                        shape = CircleShape,
                                        color = SurfaceDark,
                                        border = BorderStroke(1.dp, BorderDark),
                                    ) {
                                        Text(
                                            text = activePlaylistProgress.badgeLabel(),
                                            color = Color(0xFFE5E5E5),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                            }
                        },
                        text = {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = busyDetail,
                                    color = TextSecondary,
                                    fontSize = 13.sp,
                                    lineHeight = 18.sp,
                                )

                                val itemTitle = activePlaylistProgress?.currentTitle
                                if (!itemTitle.isNullOrBlank()) {
                                    Text(
                                        text = itemTitle,
                                        color = TextPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }

                                if (showDeterminate) {
                                    LinearProgressIndicator(
                                        progress = { (engineState.progressPercent / 100f).coerceIn(0f, 1f) },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(6.dp)
                                            .clip(CircleShape),
                                        color = PillWhite,
                                        trackColor = Color(0xFF262626),
                                    )

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = String.format(Locale.US, "%.1f%%", engineState.progressPercent),
                                            color = TextPrimary,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            fontFamily = FontFamily.Monospace,
                                        )
                                        if (engineState.progressEtaSeconds > 0L) {
                                            Text(
                                                text = "Restante ${formatEta(engineState.progressEtaSeconds)}",
                                                color = TextMuted,
                                                fontSize = 12.sp,
                                                fontFamily = FontFamily.Monospace,
                                            )
                                        }
                                    }
                                } else {
                                    LinearProgressIndicator(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(6.dp)
                                            .clip(CircleShape),
                                        color = PillWhite,
                                        trackColor = Color(0xFF262626),
                                    )

                                    Text(
                                        text = "Procesando...",
                                        color = TextMuted,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                            }
                        },
                        confirmButton = {
                            if (isEngineRunning && !isStickerPhase && !videoTrimBusy) {
                                TextButton(
                                    onClick = { viewModel.cancelDownload() },
                                ) {
                                    Text(
                                        text = "Cancelar",
                                        color = TextMuted,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 13.sp,
                                    )
                                }
                            }
                        },
                    )
                }

                val pendingEngineTrim = engineState.downloadStatus as? DownloadStatus.PendingStickerTrim
                if (pendingEngineTrim != null) {
                    StickerTrimDialog(
                        sourceUri = Uri.fromFile(File(pendingEngineTrim.sourceFilePath)),
                        durationMs = pendingEngineTrim.durationMs,
                        onConfirm = { startSec, durSec ->
                            viewModel.confirmEngineStickerTrim(
                                sourceFilePath = pendingEngineTrim.sourceFilePath,
                                startSeconds = startSec,
                                durationSeconds = durSec,
                            )
                        },
                        onDismiss = {
                            viewModel.cancelEngineStickerTrim(pendingEngineTrim.sourceFilePath)
                        },
                    )
                }

                val activeDownloadTrim = pendingDownloadTrim
                if (activeDownloadTrim != null) {
                    StickerTrimDialog(
                        sourceUri = Uri.parse(activeDownloadTrim.item.uriString),
                        durationMs = activeDownloadTrim.durationMs,
                        onConfirm = { startSec, durSec ->
                            viewModel.confirmDownloadStickerTrim(startSec, durSec)
                        },
                        onDismiss = {
                            viewModel.cancelDownloadStickerTrim()
                        },
                    )
                }

                val activeVideoTrim = pendingVideoTrim
                if (activeVideoTrim != null) {
                    StickerTrimDialog(
                        sourceUri = Uri.parse(activeVideoTrim.item.uriString),
                        durationMs = activeVideoTrim.durationMs,
                        title = "Editar video",
                        confirmLabel = "Guardar recorte",
                        maxDurationSeconds = null,
                        hintText = "Arrastrá los bordes para elegir inicio y fin, o el centro para mover el tramo.",
                        initialFileName = activeVideoTrim.item.fileName,
                        onConfirm = { startSec, durSec ->
                            viewModel.confirmVideoTrim(startSec, durSec)
                        },
                        onConfirmWithRename = { startSec, durSec, newName ->
                            viewModel.confirmVideoTrim(startSec, durSec, newName)
                        },
                        onDismiss = {
                            viewModel.cancelVideoTrim()
                        },
                    )
                }

                val completedStatus = engineState.downloadStatus as? DownloadStatus.Success
                if (completedStatus != null) {
                    val isSticker = completedStatus.stickerCreated
                    val subtitle = if (isSticker) {
                        completedStatus.message
                    } else {
                        when (completedStatus.savedFiles.size) {
                            0 -> completedStatus.message
                            1 -> completedStatus.savedFiles.first().fileName
                            else -> "${completedStatus.savedFiles.size} archivos guardados"
                        }
                    }
                    AlertDialog(
                        onDismissRequest = { viewModel.dismissDownloadStatus() },
                        containerColor = CardDark,
                        shape = RoundedCornerShape(16.dp),
                        title = {
                            Text(
                                text = if (isSticker) "¡Sticker creado!" else "Descarga completa!",
                                color = TextPrimary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 18.sp,
                            )
                        },
                        text = {
                            Text(
                                text = subtitle,
                                color = TextMuted,
                                fontSize = 13.sp,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        dismissButton = {
                            TextButton(
                                onClick = { viewModel.dismissDownloadStatus() },
                            ) {
                                Text(
                                    text = "Ok",
                                    color = TextPrimary,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp,
                                )
                            }
                        },
                        confirmButton = {
                            Button(
                                onClick = {
                                    if (isSticker) {
                                        viewModel.dismissDownloadStatus()
                                        viewModel.refreshStickerPack()
                                        activeDestination = AppDestination.Stickers
                                    } else {
                                        val filesToShare = completedStatus.savedFiles
                                        viewModel.dismissDownloadStatus()
                                        shareDownloadedFiles(filesToShare)
                                    }
                                },
                                enabled = isSticker || completedStatus.savedFiles.isNotEmpty(),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = PillWhite,
                                    contentColor = OnPillWhite,
                                ),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(
                                    text = if (isSticker) "Ver stickers" else "Compartir",
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                )
                            }
                        },
                    )
                }

                val releaseNotes = whatsNewRelease
                if (releaseNotes != null) {
                    AlertDialog(
                        onDismissRequest = { viewModel.dismissWhatsNew() },
                        containerColor = CardDark,
                        shape = RoundedCornerShape(16.dp),
                        title = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "Qué hay de nuevo",
                                    color = TextPrimary,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 18.sp,
                                )
                                Text(
                                    text = "v${releaseNotes.version}",
                                    color = TextMuted,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                )
                            }
                        },
                        text = {
                            val showSectionHeaders = releaseNotes.sections.size > 1
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 320.dp)
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                releaseNotes.sections.forEach { section ->
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        if (showSectionHeaders) {
                                            Text(
                                                text = "v${section.version}",
                                                color = TextMuted,
                                                fontFamily = FontFamily.Monospace,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 12.sp,
                                            )
                                        }
                                        section.items.forEach { entry ->
                                            Row(
                                                verticalAlignment = Alignment.Top,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .padding(top = 6.dp)
                                                        .size(5.dp)
                                                        .clip(CircleShape)
                                                        .background(TextPrimary),
                                                )
                                                Text(
                                                    text = entry,
                                                    color = Color(0xFFD4D4D4),
                                                    fontSize = 13.sp,
                                                    lineHeight = 18.sp,
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        },
                        confirmButton = {
                            Button(
                                onClick = { viewModel.dismissWhatsNew() },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = PillWhite,
                                    contentColor = OnPillWhite,
                                ),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(
                                    text = "Entendido",
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                )
                            }
                        },
                    )
                }

                val errorStatus = engineState.downloadStatus as? DownloadStatus.Error
                if (errorStatus != null && !errorStatus.isCancelled) {
                    val clipboardManager = LocalClipboardManager.current
                    var showTechnicalLogs by remember(errorStatus) { mutableStateOf(false) }
                    var logsCopied by remember(errorStatus) { mutableStateOf(false) }
                    val bodyText = if (errorStatus.errorLogSaved) {
                        "${errorStatus.message}\n\nMás detalles en error-log.txt."
                    } else {
                        errorStatus.message
                    }
                    AlertDialog(
                        onDismissRequest = { viewModel.dismissDownloadStatus() },
                        containerColor = CardDark,
                        shape = RoundedCornerShape(16.dp),
                        title = {
                            Text(
                                text = "Error en la descarga",
                                color = TextPrimary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 18.sp,
                            )
                        },
                        text = {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = bodyText,
                                    color = TextMuted,
                                    fontSize = 13.sp,
                                    lineHeight = 18.sp,
                                )

                                if (engineState.logs.isNotEmpty()) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Surface(
                                            onClick = { showTechnicalLogs = !showTechnicalLogs },
                                            shape = RoundedCornerShape(8.dp),
                                            color = SurfaceDark,
                                            border = BorderStroke(1.dp, BorderDark),
                                        ) {
                                            Text(
                                                text = if (showTechnicalLogs) {
                                                    "Ocultar registro ▲"
                                                } else {
                                                    "Ver registro ▼"
                                                },
                                                color = TextSecondary,
                                                fontSize = 11.sp,
                                                fontFamily = FontFamily.Monospace,
                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                            )
                                        }

                                        Surface(
                                            onClick = {
                                                clipboardManager.setText(
                                                    AnnotatedString(engineState.logs.joinToString("\n")),
                                                )
                                                logsCopied = true
                                            },
                                            shape = RoundedCornerShape(8.dp),
                                            color = if (logsCopied) PillWhite else SurfaceDark,
                                            border = BorderStroke(
                                                1.dp,
                                                if (logsCopied) PillWhite else BorderDark,
                                            ),
                                        ) {
                                            Text(
                                                text = if (logsCopied) "Copiado ✓" else "Copiar registro",
                                                color = if (logsCopied) OnPillWhite else TextSecondary,
                                                fontSize = 11.sp,
                                                fontWeight = if (logsCopied) FontWeight.SemiBold else FontWeight.Normal,
                                                fontFamily = FontFamily.Monospace,
                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                            )
                                        }
                                    }

                                    AnimatedVisibility(visible = showTechnicalLogs) {
                                        val recentLogs = remember(engineState.logs) {
                                            engineState.logs.takeLast(80)
                                        }
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(max = 170.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(InputDark)
                                                .border(1.dp, BorderDark, RoundedCornerShape(10.dp))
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
                        },
                        confirmButton = {
                            Button(
                                onClick = { viewModel.dismissDownloadStatus() },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = PillWhite,
                                    contentColor = OnPillWhite,
                                ),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(
                                    text = "Ok",
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                )
                            }
                        },
                    )
                }

                val availableUpdates = updateAvailableModal
                val hasActiveErrorDialog = errorStatus != null && !errorStatus.isCancelled
                if (
                    availableUpdates != null &&
                    activeDestination == AppDestination.Download &&
                    whatsNewRelease == null &&
                    !showBusyModal &&
                    completedStatus == null &&
                    !hasActiveErrorDialog &&
                    pendingVideoTrim == null &&
                    pendingDownloadTrim == null &&
                    pendingEngineTrim == null
                ) {
                    val updateLines = buildList {
                        availableUpdates.appLatestVersion?.let { rawVer ->
                            val cleanVer = if (rawVer.startsWith("v", ignoreCase = true)) {
                                rawVer
                            } else {
                                "v$rawVer"
                            }
                            add("Hay una nueva versión de la aplicación ($cleanVer).")
                        }
                        if (availableUpdates.ytDlpLatestVersion != null) {
                            add("Hay una actualización disponible para el motor de descargas.")
                        }
                    }

                    AlertDialog(
                        onDismissRequest = { viewModel.dismissUpdateAvailableModal() },
                        containerColor = CardDark,
                        shape = RoundedCornerShape(16.dp),
                        title = {
                            Text(
                                text = "Hay actualizaciones disponibles",
                                color = TextPrimary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 18.sp,
                            )
                        },
                        text = {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                updateLines.forEach { line ->
                                    Row(
                                        verticalAlignment = Alignment.Top,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .padding(top = 6.dp)
                                                .size(5.dp)
                                                .clip(CircleShape)
                                                .background(TextPrimary),
                                        )
                                        Text(
                                            text = line,
                                            color = TextSecondary,
                                            fontSize = 13.sp,
                                            lineHeight = 18.sp,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                                Text(
                                    text = "Para actualizar, entrá a la pestaña «Acerca de» en la barra inferior y tocá el botón «Buscar actualizaciones».",
                                    color = TextMuted,
                                    fontSize = 13.sp,
                                    lineHeight = 18.sp,
                                )
                            }
                        },
                        dismissButton = {
                            TextButton(
                                onClick = { viewModel.dismissUpdateAvailableModal() },
                            ) {
                                Text(
                                    text = "Después",
                                    color = TextMuted,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp,
                                )
                            }
                        },
                        confirmButton = {
                            Button(
                                onClick = {
                                    viewModel.dismissUpdateAvailableModal()
                                    activeDestination = AppDestination.About
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = PillWhite,
                                    contentColor = OnPillWhite,
                                ),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(
                                    text = "Ir a Acerca de",
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                )
                            }
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
        if (intent.getBooleanExtra("show_whats_new", false)) {
            viewModel.showWhatsNewPreview()
        }
    }

    private fun requestRuntimePermissionsIfNeeded() {
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
                add(Manifest.permission.READ_MEDIA_VIDEO)
                add(Manifest.permission.READ_MEDIA_AUDIO)
                add(Manifest.permission.READ_MEDIA_IMAGES)
            } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }.filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }

        if (needed.isNotEmpty()) {
            runtimePermissionsLauncher.launch(needed.toTypedArray())
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        if (intent.type?.startsWith("text/") != true) return

        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        if (sharedText.isEmpty()) return

        val extractedUrl = extractUrlFromSharedText(sharedText)
        if (extractedUrl.isNotEmpty()) {
            viewModel.setUrl(extractedUrl)
            activeDestination = AppDestination.Download
        }
    }

    private fun extractUrlFromSharedText(rawText: String): String {
        val match = URL_REGEX.find(rawText)?.value
        if (match != null) {
            return match.trimEnd('.', ',', ';', ')', ']', '"', '\'')
        }
        return rawText.trim()
    }

    private fun resolveShareableUri(uriString: String): Uri? {
        val parsed = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
        if (parsed.scheme == "file") {
            val filePath = parsed.path ?: return null
            return runCatching {
                FileProvider.getUriForFile(this, "$packageName.fileprovider", File(filePath))
            }.getOrNull()
        }
        return parsed
    }

    private fun exportStickerPackToWhatsApp(pack: StickerPackState) {
        if (!WhatsAppStickerExporter.isWhatsAppInstalled(this)) {
            viewModel.setStickerFeedback(
                false,
                "No se encontró WhatsApp instalado en este dispositivo.",
            )
            return
        }
        runCatching {
            addStickerPackLauncher.launch(WhatsAppStickerExporter.buildAddPackIntent(pack))
        }.onFailure {
            viewModel.setStickerFeedback(
                false,
                "No se pudo abrir WhatsApp para importar el paquete de stickers.",
            )
        }
    }

    private fun shareDownloadedFiles(files: List<SavedFileRef>) {
        if (files.isEmpty()) return
        val shareUris = files.mapNotNull { resolveShareableUri(it.uriString) }
        if (shareUris.isEmpty()) return

        val intent = if (shareUris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = files.first().mimeType.ifBlank { "*/*" }
                putExtra(Intent.EXTRA_STREAM, shareUris.first())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            val commonType = files.map { it.mimeType.substringBefore('/') }.distinct().singleOrNull()
                ?.let { "$it/*" } ?: "*/*"
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = commonType
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(shareUris))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        runCatching {
            startActivity(Intent.createChooser(intent, "Compartir descarga"))
        }
    }

    private fun resolveFolderLabel(treeUri: Uri): String {
        val docName = runCatching {
            DocumentFile.fromTreeUri(this, treeUri)?.name
        }.getOrNull()
        if (!docName.isNullOrBlank()) {
            return docName
        }

        val lastSegment = treeUri.lastPathSegment.orEmpty()
        val afterColon = lastSegment.substringAfterLast(':', lastSegment)
        val leaf = afterColon.substringAfterLast('/', afterColon).trim()
        return leaf.ifEmpty { "Carpeta elegida" }
    }

    companion object {
        private val URL_REGEX = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    }
}

@Composable
private fun DownloadAnyBottomBar(
    active: AppDestination,
    onSelect: (AppDestination) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(SurfaceDark)
            .navigationBarsPadding(),
    ) {
        HorizontalDivider(color = BorderDark, thickness = 1.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppDestination.entries.forEach { destination ->
                val selected = active == destination
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (selected) PillWhite else Color.Transparent)
                        .clickable { onSelect(destination) }
                        .padding(vertical = 8.dp, horizontal = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = destination.icon,
                        contentDescription = destination.label,
                        tint = if (selected) OnPillWhite else TextMuted,
                        modifier = Modifier.size(19.dp),
                    )
                    Text(
                        text = destination.label,
                        color = if (selected) OnPillWhite else TextMuted,
                        fontSize = 10.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
