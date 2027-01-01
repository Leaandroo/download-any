package io.github.leaandroo.downloadany.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.leaandroo.downloadany.BuildConfig
import io.github.leaandroo.downloadany.R
import io.github.leaandroo.downloadany.service.AppUpdater
import io.github.leaandroo.downloadany.service.DiagnosticReport
import io.github.leaandroo.downloadany.service.DiagnosticSeverity
import io.github.leaandroo.downloadany.service.DownloadEngineState
import io.github.leaandroo.downloadany.service.DownloadStatus
import io.github.leaandroo.downloadany.service.HealthDiagnostics
import io.github.leaandroo.downloadany.service.RuntimeState
import io.github.leaandroo.downloadany.service.UpdateStatus
import io.github.leaandroo.downloadany.ui.theme.AccentAmber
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
import java.io.File

private data class CreditItem(
    val name: String,
    val description: String,
    val url: String,
)

private val Credits = listOf(
    CreditItem(
        name = "yt-dlp",
        description = "Motor de extracción y descarga multimedia.",
        url = "https://github.com/yt-dlp/yt-dlp",
    ),
    CreditItem(
        name = "youtubedl-android",
        description = "Integración nativa de yt-dlp y Python para Android.",
        url = "https://github.com/yausername/youtubedl-android",
    ),
    CreditItem(
        name = "FFmpeg",
        description = "Procesamiento, fusión y conversión de video y audio.",
        url = "https://ffmpeg.org",
    ),
    CreditItem(
        name = "Jetpack Compose",
        description = "Interfaz nativa y declarativa para Android.",
        url = "https://developer.android.com/compose",
    ),
    CreditItem(
        name = "cobalt",
        description = "Inspiración para el diseño.",
        url = "https://cobalt.tools",
    ),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AboutScreen(
    engineState: DownloadEngineState,
    diagnosticReport: DiagnosticReport?,
    diagnosticRunning: Boolean,
    onRunDiagnostics: () -> Unit,
    onStartUpdate: () -> Unit,
    onRetryRuntime: () -> Unit,
    onClearLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val clipboardManager = LocalClipboardManager.current
    var updateActionMessage by remember(engineState.updateStatus) { mutableStateOf<String?>(null) }
    var reportCopied by remember(diagnosticReport) { mutableStateOf(false) }
    val isDownloading = engineState.downloadStatus is DownloadStatus.Running ||
        engineState.queue.any { it.status.isInFlight }
    val isUpdating = engineState.updateStatus is UpdateStatus.Updating
    val isPreparing = engineState.runtimeState is RuntimeState.Preparing
    val failedRuntime = engineState.runtimeState as? RuntimeState.Failed
    val canUpdate = !isPreparing && !isDownloading && !isUpdating

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PureBlack)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "Acerca de",
            color = TextPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
        )

        // App info card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = CardDark,
            border = BorderStroke(1.dp, BorderDark),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.app_logo),
                            contentDescription = "Download Any",
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(10.dp)),
                        )
                        Text(
                            text = "Download Any",
                            color = TextPrimary,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        text = "v${BuildConfig.VERSION_NAME}",
                        color = TextMuted,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                Text(
                    text = "Aplicación para guardar videos y audios desde YouTube, Twitter e Instagram.",
                    color = TextSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        onClick = { uriHandler.openUri("https://github.com/Leaandroo") },
                        shape = RoundedCornerShape(10.dp),
                        color = PillWhite,
                    ) {
                        Text(
                            text = "GitHub · @Leaandroo ↗",
                            color = OnPillWhite,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }

                    Surface(
                        onClick = { uriHandler.openUri("https://github.com/Leaandroo/download-any") },
                        shape = RoundedCornerShape(10.dp),
                        color = SurfaceDark,
                        border = BorderStroke(1.dp, BorderDark),
                    ) {
                        Text(
                            text = "Repositorio ↗",
                            color = TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }

        // Update card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = CardDark,
            border = BorderStroke(1.dp, BorderDark),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "ACTUALIZAR",
                    color = TextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp,
                )

                Text(
                    text = "Mantené al día Download Any y el motor interno para asegurar compatibilidad con YouTube, Twitter e Instagram.",
                    color = TextSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        onClick = {
                            if (canUpdate) {
                                updateActionMessage = null
                                onStartUpdate()
                            }
                        },
                        enabled = canUpdate,
                        shape = RoundedCornerShape(12.dp),
                        color = if (canUpdate) PillWhite else Color(0xFF222222),
                    ) {
                        Text(
                            text = if (isUpdating) "Actualizando..." else "Buscar actualizaciones",
                            color = if (canUpdate) OnPillWhite else TextMuted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }

                    if (failedRuntime != null) {
                        Surface(
                            onClick = onRetryRuntime,
                            enabled = !isDownloading && !isUpdating,
                            shape = RoundedCornerShape(12.dp),
                            color = StatusRedBg,
                            border = BorderStroke(1.dp, StatusRedBorder),
                        ) {
                            Text(
                                text = "Reintentar motor",
                                color = StatusRed,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            )
                        }
                    }
                }

                when (val status = engineState.updateStatus) {
                    is UpdateStatus.Idle -> Unit

                    is UpdateStatus.Updating -> {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = SurfaceDark,
                            border = BorderStroke(1.dp, Color(0xFF333333)),
                        ) {
                            Text(
                                text = "Buscando actualizaciones...",
                                color = TextSecondary,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            )
                        }
                    }

                    is UpdateStatus.Success -> {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = StatusGreenBg,
                            border = BorderStroke(1.dp, StatusGreenBorder),
                        ) {
                            Text(
                                text = status.message,
                                color = StatusGreen,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            )
                        }

                        if (status.apkPath != null) {
                            Surface(
                                onClick = {
                                    val apkFile = File(status.apkPath)
                                    if (!apkFile.isFile) {
                                        updateActionMessage =
                                            "El archivo de actualización ya no está disponible en la caché. Buscá actualizaciones nuevamente para descargarlo de nuevo."
                                    } else if (
                                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                                        !context.packageManager.canRequestPackageInstalls()
                                    ) {
                                        val settingsIntent = Intent(
                                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                            Uri.parse("package:${context.packageName}"),
                                        ).apply {
                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        val openedSettings = runCatching {
                                            context.startActivity(settingsIntent)
                                        }
                                        updateActionMessage = if (openedSettings.isSuccess) {
                                            "Habilitá el permiso \"Instalar apps desconocidas\" para Download Any y volvé a pulsar \"Instalar actualización\"."
                                        } else {
                                            "Necesitás habilitar el permiso \"Instalar apps desconocidas\" para Download Any desde los ajustes de Android antes de instalar."
                                        }
                                    } else {
                                        updateActionMessage = runCatching {
                                            val installIntent = AppUpdater.createInstallIntent(
                                                context,
                                                status.apkPath,
                                            )
                                            context.startActivity(installIntent)
                                        }.fold(
                                            onSuccess = { null },
                                            onFailure = {
                                                "No se pudo abrir el instalador del sistema. Verificá los permisos de instalación o volvé a descargar la actualización."
                                            },
                                        )
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                color = PillWhite,
                            ) {
                                Text(
                                    text = "Instalar actualización",
                                    color = OnPillWhite,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                )
                            }
                        }

                        if (status.manualReleaseUrl != null) {
                            Surface(
                                onClick = {
                                    AppUpdater.validateGitHubReleaseUrl(status.manualReleaseUrl).fold(
                                        onSuccess = { validUrl ->
                                            updateActionMessage = runCatching {
                                                uriHandler.openUri(validUrl)
                                            }.fold(
                                                onSuccess = { null },
                                                onFailure = {
                                                    "No se pudo abrir el enlace en el navegador. Verificá que tengas un navegador instalado."
                                                },
                                            )
                                        },
                                        onFailure = {
                                            updateActionMessage =
                                                "No se pudo abrir el enlace de descarga porque la URL no pertenece al repositorio oficial de Download Any en GitHub."
                                        },
                                    )
                                },
                                shape = RoundedCornerShape(12.dp),
                                color = SurfaceDark,
                                border = BorderStroke(1.dp, Color(0xFF333333)),
                            ) {
                                Text(
                                    text = "Abrir en GitHub ↗",
                                    color = TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                )
                            }
                        }
                    }

                    is UpdateStatus.Error -> {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = StatusRedBg,
                            border = BorderStroke(1.dp, StatusRedBorder),
                        ) {
                            Text(
                                text = status.message,
                                color = StatusRed,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            )
                        }
                    }
                }

                updateActionMessage?.let { actionError ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = StatusRedBg,
                        border = BorderStroke(1.dp, StatusRedBorder),
                    ) {
                        Text(
                            text = actionError,
                            color = StatusRed,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }

        // Error-only log drawer
        if (engineState.updateStatus is UpdateStatus.Error && engineState.logs.isNotEmpty()) {
            ErrorLogsDrawer(
                logs = engineState.logs,
                onClearLogs = onClearLogs,
            )
        }

        // Health & network diagnostics card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = CardDark,
            border = BorderStroke(1.dp, BorderDark),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "DIAGNÓSTICO DE SALUD",
                    color = TextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp,
                )

                Text(
                    text = "Comprobá el estado de yt-dlp, FFmpeg, espacio libre, permisos, cookies y conectividad HTTPS en un toque.",
                    color = TextSecondary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        onClick = {
                            if (!diagnosticRunning) {
                                reportCopied = false
                                onRunDiagnostics()
                            }
                        },
                        enabled = !diagnosticRunning,
                        shape = RoundedCornerShape(12.dp),
                        color = if (!diagnosticRunning) PillWhite else Color(0xFF222222),
                    ) {
                        Text(
                            text = if (diagnosticRunning) "Analizando..." else "Ejecutar diagnóstico",
                            color = if (!diagnosticRunning) OnPillWhite else TextMuted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }

                    if (diagnosticReport != null && !diagnosticRunning) {
                        Surface(
                            onClick = {
                                val text = HealthDiagnostics.formatRedactedReport(
                                    report = diagnosticReport,
                                    recentLogs = engineState.logs,
                                )
                                clipboardManager.setText(AnnotatedString(text))
                                reportCopied = true
                            },
                            shape = RoundedCornerShape(12.dp),
                            color = if (reportCopied) StatusGreenBg else SurfaceDark,
                            border = BorderStroke(
                                1.dp,
                                if (reportCopied) StatusGreenBorder else BorderDark,
                            ),
                        ) {
                            Text(
                                text = if (reportCopied) "¡Reporte copiado!" else "Copiar reporte redactado",
                                color = if (reportCopied) StatusGreen else TextSecondary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            )
                        }
                    }
                }

                if (diagnosticReport != null) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        diagnosticReport.checks.forEach { check ->
                            val (badgeBg, badgeBorder, badgeText) = when (check.severity) {
                                DiagnosticSeverity.OK -> Triple(StatusGreenBg, StatusGreenBorder, StatusGreen)
                                DiagnosticSeverity.WARNING -> Triple(Color(0xFF2B2110), Color(0xFF664918), AccentAmber)
                                DiagnosticSeverity.ERROR -> Triple(StatusRedBg, StatusRedBorder, StatusRed)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(InputDark)
                                    .border(1.dp, BorderDark, RoundedCornerShape(12.dp))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.Top,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = check.title,
                                        color = TextPrimary,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = check.summary,
                                        color = TextSecondary,
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
                                    )
                                    check.detail?.takeIf { it.isNotBlank() }?.let { detail ->
                                        Text(
                                            text = detail,
                                            color = TextMuted,
                                            fontSize = 11.sp,
                                            fontFamily = FontFamily.Monospace,
                                            lineHeight = 15.sp,
                                        )
                                    }
                                }
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = badgeBg,
                                    border = BorderStroke(1.dp, badgeBorder),
                                ) {
                                    Text(
                                        text = check.severity.uiLabel,
                                        color = badgeText,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        fontFamily = FontFamily.Monospace,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Credits card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = CardDark,
            border = BorderStroke(1.dp, BorderDark),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "AGRADECIMIENTOS",
                    color = TextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp,
                )

                Credits.forEach { credit ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(InputDark)
                            .border(1.dp, BorderDark, RoundedCornerShape(12.dp))
                            .clickable { uriHandler.openUri(credit.url) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = credit.name,
                                color = TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = credit.description,
                                color = TextMuted,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                            )
                        }
                        Text(
                            text = "↗",
                            color = TextMuted,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
    }
}
