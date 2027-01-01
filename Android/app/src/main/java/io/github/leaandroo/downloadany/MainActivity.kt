package io.github.leaandroo.downloadany

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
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
import androidx.lifecycle.lifecycleScope
import io.github.leaandroo.downloadany.core.YtDlpConfigBuilder
import io.github.leaandroo.downloadany.service.DownloadQueueItem
import io.github.leaandroo.downloadany.service.SavedFileRef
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
import io.github.leaandroo.downloadany.ui.theme.OnPillWhite
import io.github.leaandroo.downloadany.ui.theme.PillWhite
import io.github.leaandroo.downloadany.ui.theme.PureBlack
import io.github.leaandroo.downloadany.ui.theme.SurfaceDark
import io.github.leaandroo.downloadany.ui.theme.TextMuted
import io.github.leaandroo.downloadany.ui.theme.TextPrimary
import io.github.leaandroo.downloadany.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

internal const val MAX_SHARED_TEXT_LENGTH = 4096
private val SHARED_URL_REGEX = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)

internal fun extractValidatedUrlFromSharedText(rawText: CharSequence?): String? {
    val trimmed = rawText?.toString()?.trim().orEmpty()
    if (trimmed.isEmpty()) return null

    val bounded = if (trimmed.length > MAX_SHARED_TEXT_LENGTH) {
        trimmed.substring(0, MAX_SHARED_TEXT_LENGTH)
    } else {
        trimmed
    }

    val match = SHARED_URL_REGEX.find(bounded)?.value
    if (match != null) {
        val cleaned = match.trimEnd('.', ',', ';', ')', ']', '"', '\'')
        return YtDlpConfigBuilder.normalizeUrl(cleaned).getOrNull()
    }

    if (bounded.any { it.isWhitespace() }) {
        return null
    }
    return YtDlpConfigBuilder.normalizeUrl(bounded).getOrNull()
}

@SuppressLint("InlinedApi")
internal fun computeMissingRuntimePermissions(
    sdkInt: Int,
    grantedPermissions: Set<String>,
    includeMediaPermissions: Boolean,
): List<String> {
    val needed = mutableListOf<String>()

    if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
        if (Manifest.permission.POST_NOTIFICATIONS !in grantedPermissions) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    if (includeMediaPermissions) {
        when {
            sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                val hasPartialVisual =
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED in grantedPermissions
                val hasFullVisual =
                    Manifest.permission.READ_MEDIA_VIDEO in grantedPermissions &&
                        Manifest.permission.READ_MEDIA_IMAGES in grantedPermissions
                if (!hasPartialVisual && !hasFullVisual) {
                    if (Manifest.permission.READ_MEDIA_VIDEO !in grantedPermissions) {
                        needed.add(Manifest.permission.READ_MEDIA_VIDEO)
                    }
                    if (Manifest.permission.READ_MEDIA_IMAGES !in grantedPermissions) {
                        needed.add(Manifest.permission.READ_MEDIA_IMAGES)
                    }
                    needed.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                }
                if (Manifest.permission.READ_MEDIA_AUDIO !in grantedPermissions) {
                    needed.add(Manifest.permission.READ_MEDIA_AUDIO)
                }
            }

            sdkInt >= Build.VERSION_CODES.TIRAMISU -> {
                for (perm in listOf(
                    Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.READ_MEDIA_AUDIO,
                    Manifest.permission.READ_MEDIA_IMAGES,
                )) {
                    if (perm !in grantedPermissions) {
                        needed.add(perm)
                    }
                }
            }

            sdkInt <= Build.VERSION_CODES.P -> {
                for (perm in listOf(
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                )) {
                    if (perm !in grantedPermissions) {
                        needed.add(perm)
                    }
                }
            }

            else -> {
                if (Manifest.permission.READ_EXTERNAL_STORAGE !in grantedPermissions) {
                    needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
                }
            }
        }
    }

    return needed.distinct()
}

class MainActivity : ComponentActivity() {

    private val viewModel: DownloadViewModel by viewModels()
    private var activeDestination by mutableStateOf(AppDestination.Download)
    private var hasRequestedMediaPermissions = false
    private var lastCheckedClipTimestamp = Long.MIN_VALUE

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
            val appContext = applicationContext
            val persistResult = runCatching {
                appContext.contentResolver.takePersistableUriPermission(treeUri, flags)
            }
            if (persistResult.isFailure) {
                viewModel.setSettingsFeedback(
                    false,
                    "Android no permitió guardar permiso permanente para esta carpeta. Es posible que debas elegirla de nuevo tras reiniciar la app.",
                )
            } else {
                viewModel.dismissSettingsFeedback()
            }
            lifecycleScope.launch {
                val label = withContext(Dispatchers.IO) {
                    resolveFolderLabel(appContext, treeUri)
                }
                viewModel.setOutputFolder(treeUri, label)
            }
        }
    }

    private val pickVideoForStickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            if (activeDestination == AppDestination.Download) {
                activeDestination = AppDestination.Stickers
            }
            viewModel.createStickerFromDevice(uri)
        }
    }

    private fun launchStickerMediaPicker() {
        runCatching {
            pickVideoForStickerLauncher.launch(arrayOf("video/*", "image/gif"))
        }.onFailure {
            viewModel.setStickerFeedback(
                false,
                "No se pudo abrir el selector de archivos del dispositivo.",
            )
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_ACTIVE_DESTINATION, activeDestination.name)
        outState.putBoolean(KEY_MEDIA_PERMS_REQUESTED, hasRequestedMediaPermissions)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.BLACK),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.BLACK),
        )

        if (savedInstanceState != null) {
            val savedName = savedInstanceState.getString(KEY_ACTIVE_DESTINATION)
            activeDestination = AppDestination.entries.firstOrNull { it.name == savedName }
                ?: AppDestination.Download
            hasRequestedMediaPermissions =
                savedInstanceState.getBoolean(KEY_MEDIA_PERMS_REQUESTED, false)
        } else {
            requestInitialRuntimePermissionsIfNeeded()
            handleShareIntent(intent)
            if (BuildConfig.DEBUG && intent?.getBooleanExtra("show_whats_new", false) == true) {
                viewModel.showWhatsNewPreview()
            }
        }

        setContent {
            DownloadAnyTheme {
                DownloadCompletionObserver(viewModel = viewModel)

                BackHandler(enabled = activeDestination != AppDestination.Download) {
                    activeDestination = AppDestination.Download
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
                                    requestMediaPermissionsContextuallyIfNeeded()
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
                        AppDestination.Download -> DownloadDestinationHost(
                            viewModel = viewModel,
                            onPickVideoForSticker = ::launchStickerMediaPicker,
                            onChooseFolder = { openFolderLauncher.launch(null) },
                            onOpenSettings = { activeDestination = AppDestination.Settings },
                            onOpenQueueItem = { item ->
                                if (item.stickerCreated) {
                                    viewModel.refreshStickerPack()
                                    activeDestination = AppDestination.Stickers
                                } else {
                                    openDownloadedFiles(item.savedFiles)
                                }
                            },
                            onShareQueueItem = { item -> shareDownloadedFiles(item.savedFiles) },
                            modifier = contentModifier,
                        )

                        AppDestination.Downloads -> DownloadsDestinationHost(
                            viewModel = viewModel,
                            modifier = contentModifier,
                        )

                        AppDestination.Stickers -> StickersDestinationHost(
                            viewModel = viewModel,
                            onAddToWhatsApp = ::exportStickerPackToWhatsApp,
                            onPickFromDevice = ::launchStickerMediaPicker,
                            onGoToDownload = { activeDestination = AppDestination.Download },
                            modifier = contentModifier,
                        )

                        AppDestination.Settings -> SettingsDestinationHost(
                            viewModel = viewModel,
                            onChooseFolder = { openFolderLauncher.launch(null) },
                            modifier = contentModifier,
                        )

                        AppDestination.About -> AboutDestinationHost(
                            viewModel = viewModel,
                            modifier = contentModifier,
                        )
                    }
                }

                MainOverlayDialogsHost(
                    viewModel = viewModel,
                    activeDestination = activeDestination,
                    onOpenAbout = { activeDestination = AppDestination.About },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
        if (BuildConfig.DEBUG && intent.getBooleanExtra("show_whats_new", false)) {
            viewModel.showWhatsNewPreview()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            checkClipboardIfOptedIn()
        }
    }

    private fun checkClipboardIfOptedIn() {
        if (!viewModel.config.value.autoDetectClipboard) return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        if (!clipboard.hasPrimaryClip()) return
        // Respect Android 12+ clipboard privacy notices by checking MIME type and timestamp
        // before calling `primaryClip` so we never trigger unnecessary clipboard-access toasts.
        val desc = clipboard.primaryClipDescription ?: return
        val isTextClip = desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
            desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)
        if (!isTextClip) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ts = desc.timestamp
            if (ts > 0L && ts == lastCheckedClipTimestamp) return
            if (ts > 0L) {
                lastCheckedClipTimestamp = ts
            }
        }
        val text = runCatching {
            clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)
        }.getOrNull() ?: return
        viewModel.evaluateClipboardText(text)
    }

    private fun collectGrantedRuntimePermissions(): Set<String> {
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
                add(Manifest.permission.READ_MEDIA_VIDEO)
                add(Manifest.permission.READ_MEDIA_AUDIO)
                add(Manifest.permission.READ_MEDIA_IMAGES)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            }
            add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        return candidates.filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
        }.toSet()
    }

    private fun requestInitialRuntimePermissionsIfNeeded() {
        val includeLegacyWriteStorage = Build.VERSION.SDK_INT <= Build.VERSION_CODES.P
        val needed = computeMissingRuntimePermissions(
            sdkInt = Build.VERSION.SDK_INT,
            grantedPermissions = collectGrantedRuntimePermissions(),
            includeMediaPermissions = includeLegacyWriteStorage,
        )
        if (includeLegacyWriteStorage && needed.isNotEmpty()) {
            hasRequestedMediaPermissions = true
        }
        if (needed.isNotEmpty()) {
            runtimePermissionsLauncher.launch(needed.toTypedArray())
        }
    }

    private fun requestMediaPermissionsContextuallyIfNeeded() {
        if (hasRequestedMediaPermissions) return
        val needed = computeMissingRuntimePermissions(
            sdkInt = Build.VERSION.SDK_INT,
            grantedPermissions = collectGrantedRuntimePermissions(),
            includeMediaPermissions = true,
        )
        hasRequestedMediaPermissions = true
        if (needed.isNotEmpty()) {
            runtimePermissionsLauncher.launch(needed.toTypedArray())
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        if (intent.type?.startsWith("text/") != true) return

        val sharedText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
        val extractedUrl = extractValidatedUrlFromSharedText(sharedText) ?: return
        viewModel.setUrl(extractedUrl)
        activeDestination = AppDestination.Download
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

    private fun openDownloadedFiles(files: List<SavedFileRef>) {
        if (files.isEmpty()) {
            activeDestination = AppDestination.Downloads
            return
        }
        val first = files.first()
        val uri = resolveShareableUri(first.uriString)
        if (uri == null) {
            activeDestination = AppDestination.Downloads
            return
        }
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, first.mimeType.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val opened = runCatching {
            startActivity(Intent.createChooser(viewIntent, "Abrir descarga"))
            true
        }.getOrDefault(false)
        if (!opened) {
            shareDownloadedFiles(files)
        }
    }

    private fun shareDownloadedFiles(files: List<SavedFileRef>) {
        if (files.isEmpty()) return
        val shareUris = files.mapNotNull { resolveShareableUri(it.uriString) }
        if (shareUris.isEmpty()) return

        val clip = ClipData.newRawUri("Download Any", shareUris.first()).apply {
            for (i in 1 until shareUris.size) {
                addItem(ClipData.Item(shareUris[i]))
            }
        }

        val intent = if (shareUris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = files.first().mimeType.ifBlank { "*/*" }
                putExtra(Intent.EXTRA_STREAM, shareUris.first())
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            val commonType = files.map { it.mimeType.substringBefore('/') }.distinct().singleOrNull()
                ?.let { "$it/*" } ?: "*/*"
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = commonType
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(shareUris))
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        runCatching {
            startActivity(Intent.createChooser(intent, "Compartir descarga"))
        }
    }

    private fun resolveFolderLabel(appContext: Context, treeUri: Uri): String {
        val docName = runCatching {
            DocumentFile.fromTreeUri(appContext, treeUri)?.name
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
        private const val KEY_ACTIVE_DESTINATION = "active_destination"
        private const val KEY_MEDIA_PERMS_REQUESTED = "media_perms_requested"
    }
}

@Composable
private fun DownloadCompletionObserver(viewModel: DownloadViewModel) {
    val engineState by viewModel.engineState.collectAsStateWithLifecycle()
    val revision = engineState.completedRevision
    val lastWasSticker = engineState.lastCompletedWasSticker
    LaunchedEffect(revision) {
        if (revision > 0L) {
            if (lastWasSticker) {
                viewModel.refreshStickerPack()
            } else {
                viewModel.refreshDownloads()
            }
        }
    }
}

@Composable
private fun DownloadDestinationHost(
    viewModel: DownloadViewModel,
    onPickVideoForSticker: () -> Unit,
    onChooseFolder: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenQueueItem: (DownloadQueueItem) -> Unit,
    onShareQueueItem: (DownloadQueueItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val url by viewModel.url.collectAsStateWithLifecycle()
    val config by viewModel.config.collectAsStateWithLifecycle()
    val youtubePlaylist by viewModel.downloadYoutubePlaylist.collectAsStateWithLifecycle()
    val asWhatsAppSticker by viewModel.asWhatsAppSticker.collectAsStateWithLifecycle()
    val engineState by viewModel.engineState.collectAsStateWithLifecycle()
    val clipboardSuggestion by viewModel.clipboardSuggestion.collectAsStateWithLifecycle()
    val inputFeedback by viewModel.inputFeedback.collectAsStateWithLifecycle()

    DownloadScreen(
        url = url,
        config = config,
        downloadYoutubePlaylist = youtubePlaylist,
        asWhatsAppSticker = asWhatsAppSticker,
        engineState = engineState,
        inputFeedback = inputFeedback,
        onDismissInputFeedback = viewModel::dismissInputFeedback,
        onCancelQueueItem = viewModel::cancelQueueItem,
        onCancelAllQueue = viewModel::cancelDownload,
        onRetryQueueItem = viewModel::retryQueueItem,
        onOpenQueueItem = onOpenQueueItem,
        onShareQueueItem = onShareQueueItem,
        onRemoveQueueItem = viewModel::removeQueueItem,
        onClearFinishedQueue = viewModel::clearFinishedQueueItems,
        clipboardSuggestion = clipboardSuggestion,
        onUrlChange = viewModel::setUrl,
        onAcceptClipboardSuggestion = viewModel::acceptClipboardSuggestion,
        onDismissClipboardSuggestion = viewModel::dismissClipboardSuggestion,
        onMarkClipboardHandled = viewModel::markClipboardUrlHandled,
        onModeChange = { mode -> viewModel.updateConfig { it.copy(mode = mode) } },
        onYoutubePlaylistChange = viewModel::setYoutubePlaylist,
        onWhatsAppStickerChange = viewModel::setAsWhatsAppSticker,
        onPickVideoForSticker = onPickVideoForSticker,
        onStartDownload = viewModel::startDownload,
        onRetryRuntime = viewModel::retryInitRuntime,
        onChooseFolder = onChooseFolder,
        onOpenSettings = onOpenSettings,
        modifier = modifier,
    )
}

@Composable
private fun DownloadsDestinationHost(
    viewModel: DownloadViewModel,
    modifier: Modifier = Modifier,
) {
    val downloads by viewModel.downloads.collectAsStateWithLifecycle()
    val downloadsFeedback by viewModel.downloadsFeedback.collectAsStateWithLifecycle()
    val pendingRenameFallback by viewModel.pendingRenameFallback.collectAsStateWithLifecycle()

    DownloadsScreen(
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
        modifier = modifier,
    )
}

@Composable
private fun StickersDestinationHost(
    viewModel: DownloadViewModel,
    onAddToWhatsApp: (StickerPackState) -> Unit,
    onPickFromDevice: () -> Unit,
    onGoToDownload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val stickerPack by viewModel.stickerPack.collectAsStateWithLifecycle()
    val stickerFeedback by viewModel.stickerFeedback.collectAsStateWithLifecycle()

    StickersScreen(
        pack = stickerPack,
        feedback = stickerFeedback,
        onAddToWhatsApp = onAddToWhatsApp,
        onPickFromDevice = onPickFromDevice,
        onRemoveSticker = viewModel::removeSticker,
        onRenamePack = viewModel::renameStickerPack,
        onDismissFeedback = viewModel::dismissStickerFeedback,
        onGoToDownload = onGoToDownload,
        modifier = modifier,
    )
}

@Composable
private fun SettingsDestinationHost(
    viewModel: DownloadViewModel,
    onChooseFolder: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val config by viewModel.config.collectAsStateWithLifecycle()
    val settingsFeedback by viewModel.settingsFeedback.collectAsStateWithLifecycle()

    SettingsScreen(
        config = config,
        onUpdateConfig = viewModel::updateConfig,
        onChooseFolder = onChooseFolder,
        feedback = settingsFeedback,
        onDismissFeedback = viewModel::dismissSettingsFeedback,
        modifier = modifier,
    )
}

@Composable
private fun AboutDestinationHost(
    viewModel: DownloadViewModel,
    modifier: Modifier = Modifier,
) {
    val engineState by viewModel.engineState.collectAsStateWithLifecycle()
    val diagnosticReport by viewModel.diagnosticReport.collectAsStateWithLifecycle()
    val diagnosticRunning by viewModel.diagnosticRunning.collectAsStateWithLifecycle()

    AboutScreen(
        engineState = engineState,
        diagnosticReport = diagnosticReport,
        diagnosticRunning = diagnosticRunning,
        onRunDiagnostics = viewModel::runHealthDiagnostics,
        onStartUpdate = viewModel::startUpdate,
        onRetryRuntime = viewModel::retryInitRuntime,
        onClearLogs = viewModel::clearLogs,
        modifier = modifier,
    )
}

@Composable
private fun MainOverlayDialogsHost(
    viewModel: DownloadViewModel,
    activeDestination: AppDestination,
    onOpenAbout: () -> Unit,
) {
    val engineState by viewModel.engineState.collectAsStateWithLifecycle()
    val stickerBusy by viewModel.stickerBusy.collectAsStateWithLifecycle()
    val stickerProgressText by viewModel.stickerProgressText.collectAsStateWithLifecycle()
    val pendingStickerTrim by viewModel.pendingStickerTrim.collectAsStateWithLifecycle()
    val pendingVideoTrim by viewModel.pendingVideoTrim.collectAsStateWithLifecycle()
    val videoTrimBusy by viewModel.videoTrimBusy.collectAsStateWithLifecycle()
    val videoTrimProgressText by viewModel.videoTrimProgressText.collectAsStateWithLifecycle()
    val whatsNewRelease by viewModel.whatsNewRelease.collectAsStateWithLifecycle()
    val updateAvailableModal by viewModel.updateAvailableModal.collectAsStateWithLifecycle()

    val showLocalMediaBusyModal = stickerBusy || videoTrimBusy
    if (showLocalMediaBusyModal) {
        val busyTitle = if (videoTrimBusy) "Recortando video" else "Creando sticker"
        val busyDetail = if (videoTrimBusy) {
            videoTrimProgressText.ifBlank { "Procesando el tramo seleccionado..." }
        } else {
            stickerProgressText.ifBlank { "Optimizando animación y audio para WhatsApp..." }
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
                Text(
                    text = busyTitle,
                    color = TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 18.sp,
                    lineHeight = 24.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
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
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.cancelMediaOperation() },
                ) {
                    Text(
                        text = "Cancelar",
                        color = TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                    )
                }
            },
        )
    }

    val pendingEngineTrim = engineState.queue.firstOrNull { it.pendingStickerTrim != null }?.pendingStickerTrim
    if (pendingEngineTrim != null) {
        StickerTrimDialog(
            sourceUri = Uri.fromFile(File(pendingEngineTrim.sourceFilePath)),
            durationMs = pendingEngineTrim.durationMs,
            allowSpeedUpToFit = true,
            onConfirm = { startSec, durSec, _, speedUpToFit ->
                viewModel.confirmEngineStickerTrim(
                    sourceFilePath = pendingEngineTrim.sourceFilePath,
                    startSeconds = startSec,
                    durationSeconds = durSec,
                    speedUpToFit = speedUpToFit,
                )
            },
            onDismiss = {
                viewModel.cancelEngineStickerTrim(pendingEngineTrim.sourceFilePath)
            },
        )
    }

    val activeStickerTrim = pendingStickerTrim
    if (activeStickerTrim != null) {
        StickerTrimDialog(
            sourceUri = activeStickerTrim.sourceUri,
            durationMs = activeStickerTrim.durationMs,
            allowSpeedUpToFit = true,
            onConfirm = { startSec, durSec, _, speedUpToFit ->
                viewModel.confirmStickerTrim(startSec, durSec, speedUpToFit)
            },
            onDismiss = {
                viewModel.cancelStickerTrim()
            },
        )
    }

    val activeVideoTrim = pendingVideoTrim
    if (activeVideoTrim != null) {
        StickerTrimDialog(
            sourceUri = Uri.parse(activeVideoTrim.item.uriString),
            durationMs = activeVideoTrim.durationMs,
            title = "Editar video",
            maxDurationSeconds = null,
            hintText = "Arrastrá los bordes para elegir inicio y fin, o el centro para mover el tramo.",
            initialFileName = activeVideoTrim.item.fileName,
            allowSpeedUpToFit = false,
            onConfirm = { startSec, durSec, newName, _ ->
                viewModel.confirmVideoTrim(startSec, durSec, newName)
            },
            onDismiss = {
                viewModel.cancelVideoTrim()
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

    val availableUpdates = updateAvailableModal
    val hasActiveDownloads = engineState.queue.any { it.status.isActive }
    if (
        availableUpdates != null &&
        activeDestination == AppDestination.Download &&
        whatsNewRelease == null &&
        !showLocalMediaBusyModal &&
        !hasActiveDownloads &&
        pendingVideoTrim == null &&
        pendingStickerTrim == null &&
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
                        onOpenAbout()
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
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppDestination.entries.forEach { destination ->
                val selected = active == destination
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (selected) PillWhite else Color.Transparent)
                        .selectable(
                            selected = selected,
                            role = Role.Tab,
                            onClick = { onSelect(destination) },
                        )
                        .padding(vertical = 8.dp, horizontal = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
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
