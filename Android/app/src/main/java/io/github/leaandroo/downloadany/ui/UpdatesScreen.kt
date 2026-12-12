package io.github.leaandroo.downloadany.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.leaandroo.downloadany.service.AppUpdater
import io.github.leaandroo.downloadany.service.DownloadEngineState
import io.github.leaandroo.downloadany.service.DownloadStatus
import io.github.leaandroo.downloadany.service.RuntimeState
import io.github.leaandroo.downloadany.service.UpdateStatus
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

@Composable
fun UpdatesScreen(
    engineState: DownloadEngineState,
    onStartUpdate: () -> Unit,
    onClearLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val isDownloading = engineState.downloadStatus is DownloadStatus.Running
    val isUpdating = engineState.updateStatus is UpdateStatus.Updating
    val isReady = engineState.runtimeState is RuntimeState.Ready
    val canUpdate = isReady && !isDownloading && !isUpdating

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PureBlack)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "Actualizar",
            color = TextPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
        )

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = CardDark,
            border = BorderStroke(1.dp, BorderDark),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = "Mantené al día Download Any y el motor interno para asegurar compatibilidad con YouTube, Twitter e Instagram.",
                    color = TextSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                )

                Surface(
                    onClick = { if (canUpdate) onStartUpdate() },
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
                                    context.startActivity(
                                        AppUpdater.createInstallIntent(context, status.apkPath),
                                    )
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
                                onClick = { uriHandler.openUri(status.manualReleaseUrl) },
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
            }
        }

        // Error-only log drawer
        if (engineState.updateStatus is UpdateStatus.Error && engineState.logs.isNotEmpty()) {
            ErrorLogsDrawer(
                logs = engineState.logs,
                onClearLogs = onClearLogs,
            )
        }
    }
}
