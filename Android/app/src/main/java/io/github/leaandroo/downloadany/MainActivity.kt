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
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.leaandroo.downloadany.ui.AboutScreen
import io.github.leaandroo.downloadany.ui.DownloadScreen
import io.github.leaandroo.downloadany.ui.DownloadViewModel
import io.github.leaandroo.downloadany.ui.SettingsScreen
import io.github.leaandroo.downloadany.ui.UpdatesScreen
import io.github.leaandroo.downloadany.ui.theme.BorderDark
import io.github.leaandroo.downloadany.ui.theme.DownloadAnyTheme
import io.github.leaandroo.downloadany.ui.theme.OnPillWhite
import io.github.leaandroo.downloadany.ui.theme.PillWhite
import io.github.leaandroo.downloadany.ui.theme.PureBlack
import io.github.leaandroo.downloadany.ui.theme.SurfaceDark
import io.github.leaandroo.downloadany.ui.theme.TextMuted

private enum class AppDestination(
    val label: String,
    val icon: ImageVector,
) {
    Download("Descargar", Icons.Rounded.Download),
    Settings("Ajustes", Icons.Rounded.Settings),
    Updates("Actualizar", Icons.Rounded.AutoAwesome),
    About("Acerca de", Icons.Rounded.Info),
}

class MainActivity : ComponentActivity() {

    private val viewModel: DownloadViewModel by viewModels()
    private var activeDestination by mutableStateOf(AppDestination.Download)

    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        // Permission result handled silently; app continues gracefully either way.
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.BLACK),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.BLACK),
        )

        requestRuntimePermissionsIfNeeded()
        handleShareIntent(intent)

        setContent {
            DownloadAnyTheme {
                val url by viewModel.url.collectAsStateWithLifecycle()
                val config by viewModel.config.collectAsStateWithLifecycle()
                val youtubePlaylist by viewModel.downloadYoutubePlaylist.collectAsStateWithLifecycle()
                val engineState by viewModel.engineState.collectAsStateWithLifecycle()

                Scaffold(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(PureBlack)
                        .statusBarsPadding(),
                    containerColor = PureBlack,
                    bottomBar = {
                        DownloadAnyBottomBar(
                            active = activeDestination,
                            onSelect = { activeDestination = it },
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
                            engineState = engineState,
                            onUrlChange = viewModel::setUrl,
                            onModeChange = { mode ->
                                viewModel.updateConfig { it.copy(mode = mode) }
                            },
                            onYoutubePlaylistChange = viewModel::setYoutubePlaylist,
                            onStartDownload = viewModel::startDownload,
                            onCancelDownload = viewModel::cancelDownload,
                            onChooseFolder = { openFolderLauncher.launch(null) },
                            onOpenSettings = { activeDestination = AppDestination.Settings },
                            onClearLogs = viewModel::clearLogs,
                            modifier = contentModifier,
                        )

                        AppDestination.Settings -> SettingsScreen(
                            config = config,
                            onUpdateConfig = viewModel::updateConfig,
                            onChooseFolder = { openFolderLauncher.launch(null) },
                            modifier = contentModifier,
                        )

                        AppDestination.Updates -> UpdatesScreen(
                            engineState = engineState,
                            onStartUpdate = viewModel::startUpdate,
                            onClearLogs = viewModel::clearLogs,
                            modifier = contentModifier,
                        )

                        AppDestination.About -> AboutScreen(
                            modifier = contentModifier,
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun requestRuntimePermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                runtimePermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                runtimePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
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
                        .padding(vertical = 8.dp, horizontal = 4.dp),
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
                    )
                }
            }
        }
    }
}
