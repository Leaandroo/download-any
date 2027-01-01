package io.github.leaandroo.downloadany.ui

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.leaandroo.downloadany.core.AudioFormat
import io.github.leaandroo.downloadany.core.AutoDeleteAfter
import io.github.leaandroo.downloadany.core.CookiesManager
import io.github.leaandroo.downloadany.core.DownloadConfig
import io.github.leaandroo.downloadany.core.DownloadHistoryStore
import io.github.leaandroo.downloadany.core.DownloadMode
import io.github.leaandroo.downloadany.core.VideoContainer
import io.github.leaandroo.downloadany.core.VideoQuality
import io.github.leaandroo.downloadany.core.WebViewSecurityPolicy
import io.github.leaandroo.downloadany.core.YtDlpConfigBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.leaandroo.downloadany.ui.theme.AccentAmber
import io.github.leaandroo.downloadany.ui.theme.BorderDark
import io.github.leaandroo.downloadany.ui.theme.CardDark
import io.github.leaandroo.downloadany.ui.theme.InputDark
import io.github.leaandroo.downloadany.ui.theme.OnPillWhite
import io.github.leaandroo.downloadany.ui.theme.PillWhite
import io.github.leaandroo.downloadany.ui.theme.PureBlack
import io.github.leaandroo.downloadany.ui.theme.StatusGreen
import io.github.leaandroo.downloadany.ui.theme.StatusRed
import io.github.leaandroo.downloadany.ui.theme.StatusRedBg
import io.github.leaandroo.downloadany.ui.theme.StatusRedBorder
import io.github.leaandroo.downloadany.ui.theme.SurfaceDark
import io.github.leaandroo.downloadany.ui.theme.TextMuted
import io.github.leaandroo.downloadany.ui.theme.TextPrimary
import io.github.leaandroo.downloadany.ui.theme.TextSecondary

private enum class SettingsTab(val label: String) {
    Format("Formato y contenido"),
    Destination("Carpeta y nombre"),
    Network("Sesión y red"),
}

private enum class LoginSite(val label: String, val loginUrl: String) {
    YouTube("YouTube", "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fm.youtube.com%2F"),
    Twitter("Twitter", "https://x.com/i/flow/login"),
    Instagram("Instagram", "https://www.instagram.com/accounts/login/"),
}

private val TemplateLegend = listOf(
    "%(title)s" to "Título del video o publicación",
    "%(id)s" to "Identificador único del enlace",
    "%(ext)s" to "Extensión del archivo (ej. mp4, mp3)",
    "%(uploader)s" to "Nombre del canal o autor (opcional)",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    config: DownloadConfig,
    onUpdateConfig: ((DownloadConfig) -> DownloadConfig) -> Unit,
    onChooseFolder: () -> Unit,
    modifier: Modifier = Modifier,
    feedback: Pair<Boolean, String>? = null,
    onDismissFeedback: () -> Unit = {},
) {
    var activeTab by rememberSaveable { mutableStateOf(SettingsTab.Format) }
    var pendingAutoDeleteConfirm by rememberSaveable { mutableStateOf<AutoDeleteAfter?>(null) }
    var pendingAutoDeletePreviewCount by remember { mutableStateOf<Int?>(null) }
    val appContext = LocalContext.current.applicationContext
    val coroutineScope = rememberCoroutineScope()
    val isAudioOnly = config.mode == DownloadMode.AudioOnly

    LaunchedEffect(pendingAutoDeleteConfirm, config.outputTreeUri) {
        val period = pendingAutoDeleteConfirm
        val maxAge = period?.maxAgeMillis
        if (maxAge == null) {
            pendingAutoDeletePreviewCount = null
        } else {
            pendingAutoDeletePreviewCount = null
            pendingAutoDeletePreviewCount = withContext(Dispatchers.IO) {
                DownloadHistoryStore.countExpiredManaged(
                    context = appContext,
                    outputTreeUri = config.outputTreeUri,
                    maxAgeMillis = maxAge,
                )
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PureBlack)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "Ajustes",
            color = TextPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
        )

        if (feedback != null) {
            FeedbackBanner(
                isSuccess = feedback.first,
                message = feedback.second,
                onDismiss = onDismissFeedback,
            )
        }

        // Pill tab bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .clip(RoundedCornerShape(14.dp))
                .background(SurfaceDark)
                .border(1.dp, BorderDark, RoundedCornerShape(14.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SettingsTab.entries.forEach { tab ->
                val selected = activeTab == tab
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (selected) PillWhite else Color.Transparent)
                        .selectable(
                            selected = selected,
                            role = Role.Tab,
                            onClick = { activeTab = tab },
                        )
                        .defaultMinSize(minHeight = 40.dp)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = tab.label,
                        color = if (selected) OnPillWhite else TextMuted,
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                    )
                }
            }
        }

        when (activeTab) {
            SettingsTab.Format -> {
                // Quality / Container or Audio Format card
                SettingsCard {
                    if (!isAudioOnly) {
                        SectionLabel("CALIDAD MÁXIMA")
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            VideoQuality.entries.forEach { quality ->
                                PillOptionButton(
                                    label = quality.label,
                                    selected = config.quality == quality,
                                    onClick = { onUpdateConfig { it.copy(quality = quality) } },
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))
                        SectionLabel("TIPO DE ARCHIVO")
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            VideoContainer.entries.forEach { container ->
                                PillOptionButton(
                                    label = container.label,
                                    selected = config.videoContainer == container,
                                    onClick = { onUpdateConfig { it.copy(videoContainer = container) } },
                                )
                            }
                        }

                        if (config.videoContainer != VideoContainer.Mp4 &&
                            config.videoContainer != VideoContainer.Auto &&
                            config.videoContainer != VideoContainer.Gif
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF1F1A10))
                                    .border(1.dp, Color(0xFF4A3B1C), RoundedCornerShape(10.dp))
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                            ) {
                                Text(
                                    text = "MP4 es el mejor formato para dispositivos móviles",
                                    color = AccentAmber,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    } else {
                        SectionLabel("FORMATO DE AUDIO")
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            AudioFormat.entries.forEach { audioFormat ->
                                PillOptionButton(
                                    label = audioFormat.label,
                                    selected = config.audioFormat == audioFormat,
                                    onClick = { onUpdateConfig { it.copy(audioFormat = audioFormat) } },
                                )
                            }
                        }
                    }
                }

                // Metadata & Subtitles card
                SettingsCard {
                    SectionLabel("METADATOS Y SUBTÍTULOS")

                    if (YtDlpConfigBuilder.supportsThumbnailEmbedding(config)) {
                        SettingsToggleRow(
                            label = "Incluir portada",
                            checked = config.embedThumbnail,
                            onToggle = {
                                onUpdateConfig { it.copy(embedThumbnail = !it.embedThumbnail) }
                            },
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(InputDark)
                                .border(1.dp, Color(0xFF222222), RoundedCornerShape(10.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Text(
                                text = "Portada no compatible con este formato",
                                color = Color(0xFF6E6E6E),
                                fontSize = 13.sp,
                            )
                        }
                    }

                    SettingsToggleRow(
                        label = "Incluir información del video",
                        checked = config.embedMetadata,
                        onToggle = {
                            onUpdateConfig { it.copy(embedMetadata = !it.embedMetadata) }
                        },
                    )

                    SettingsToggleRow(
                        label = "Descargar subtítulos",
                        checked = config.downloadSubtitles,
                        onToggle = {
                            onUpdateConfig { it.copy(downloadSubtitles = !it.downloadSubtitles) }
                        },
                    )

                    if (config.downloadSubtitles) {
                        val (subtitleLangsInput, onSubtitleLangsChange) = rememberDebouncedTextState(
                            persistedValue = config.subtitleLangs,
                            onSave = { value ->
                                onUpdateConfig { it.copy(subtitleLangs = value) }
                            },
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "Idiomas de subtítulos",
                                color = TextMuted,
                                fontSize = 12.sp,
                            )
                            StyledTextInput(
                                value = subtitleLangsInput,
                                onValueChange = onSubtitleLangsChange,
                                placeholder = "es,en",
                            )
                        }
                    }

                    SettingsToggleRow(
                        label = "Incrustar subtítulos en el video",
                        checked = config.embedSubtitles,
                        onToggle = {
                            onUpdateConfig { it.copy(embedSubtitles = !it.embedSubtitles) }
                        },
                    )

                    SettingsToggleRow(
                        label = "Saltar anuncios integrados",
                        checked = config.sponsorblockRemove,
                        onToggle = {
                            onUpdateConfig { it.copy(sponsorblockRemove = !it.sponsorblockRemove) }
                        },
                    )
                }

                // Clipboard detection card (opt-in)
                SettingsCard {
                    SectionLabel("PORTAPAPELES")

                    SettingsToggleRow(
                        label = "Detectar enlaces del portapapeles",
                        checked = config.autoDetectClipboard,
                        onToggle = {
                            onUpdateConfig { it.copy(autoDetectClipboard = !it.autoDetectClipboard) }
                        },
                    )

                    Text(
                        text = "Lee el portapapeles y sugiere enlaces compatibles",
                        color = TextMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                }
            }

            SettingsTab.Destination -> {
                val (outputTemplateInput, onOutputTemplateChange) = rememberDebouncedTextState(
                    persistedValue = config.outputTemplate,
                    onSave = { value ->
                        onUpdateConfig { it.copy(outputTemplate = value) }
                    },
                )
                val effectiveTemplate = outputTemplateInput.trim()
                    .ifEmpty { "%(title)s [%(id)s].%(ext)s" }
                val sampleExt = when (config.mode) {
                    DownloadMode.AudioOnly -> config.audioFormat.ytdlpValue
                    DownloadMode.VideoAndAudio,
                    DownloadMode.VideoOnly,
                    -> config.videoContainer.ext ?: "mp4"
                }
                val previewName = remember(effectiveTemplate, sampleExt) {
                    effectiveTemplate
                        .replace("%(title)s", "Mi video")
                        .replace("%(id)s", "abc123")
                        .replace("%(ext)s", sampleExt)
                        .replace("%(uploader)s", "Canal")
                        .replace("%(upload_date)s", "20261212")
                }

                SettingsCard {
                    SectionLabel("CARPETA DE DESTINO")

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(InputDark)
                                .border(1.dp, BorderDark, RoundedCornerShape(10.dp))
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                        ) {
                            Text(
                                text = if (config.outputTreeUri.isBlank()) {
                                    "${config.outputFolderLabel}/DownloadAny"
                                } else {
                                    config.outputFolderLabel
                                },
                                color = TextSecondary,
                                fontSize = 13.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        Surface(
                            onClick = onChooseFolder,
                            shape = RoundedCornerShape(10.dp),
                            color = PillWhite,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Folder,
                                    contentDescription = null,
                                    tint = OnPillWhite,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = "Elegir carpeta",
                                    color = OnPillWhite,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    SectionLabel("NOMBRE DEL ARCHIVO")

                    StyledTextInput(
                        value = outputTemplateInput,
                        onValueChange = onOutputTemplateChange,
                        placeholder = "%(title)s [%(id)s].%(ext)s",
                    )

                    // Live preview + variable legend
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(InputDark)
                            .border(1.dp, Color(0xFF202020), RoundedCornerShape(12.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "Ejemplo:",
                                color = TextMuted,
                                fontSize = 12.sp,
                            )
                            Text(
                                text = previewName,
                                color = TextPrimary,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        HorizontalDivider(color = Color(0xFF1B1B1B), thickness = 1.dp)

                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            TemplateLegend.forEach { (token, description) ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Text(
                                        text = token,
                                        color = TextSecondary,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        modifier = Modifier.width(106.dp),
                                    )
                                    Text(
                                        text = description,
                                        color = TextMuted,
                                        fontSize = 11.sp,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }

                SettingsCard {
                    SectionLabel("LIMPIEZA AUTOMÁTICA")

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AutoDeleteAfter.entries.forEach { period ->
                            PillOptionButton(
                                label = period.label,
                                selected = config.autoDeleteAfter == period,
                                onClick = {
                                    if (period == config.autoDeleteAfter) return@PillOptionButton
                                    if (period == AutoDeleteAfter.Never) {
                                        pendingAutoDeleteConfirm = null
                                        onUpdateConfig { it.copy(autoDeleteAfter = period) }
                                    } else {
                                        pendingAutoDeleteConfirm = period
                                    }
                                },
                            )
                        }
                    }

                    Text(
                        text = "Borra solo los archivos descargados o recortados por Download Any cuando superan el tiempo elegido. Nunca borra archivos personales previos de tu carpeta.",
                        color = TextMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                }
            }

            SettingsTab.Network -> {
                var hasSavedCookies by remember { mutableStateOf(false) }
                var isCookieActionBusy by remember { mutableStateOf(false) }
                var sessionMessage by rememberSaveable { mutableStateOf<String?>(null) }
                var activeLoginSite by rememberSaveable { mutableStateOf<LoginSite?>(null) }

                LaunchedEffect(appContext) {
                    hasSavedCookies = withContext(Dispatchers.IO) {
                        CookiesManager.hasSavedCookies(appContext)
                    }
                }

                SettingsCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SectionLabel("SESIÓN")
                    }

                    Text(
                        text = if (hasSavedCookies) "Sesión guardada ✓" else "Sin sesión iniciada",
                        color = if (hasSavedCookies) StatusGreen else TextMuted,
                        fontSize = 13.sp,
                        fontWeight = if (hasSavedCookies) FontWeight.SemiBold else FontWeight.Normal,
                        fontFamily = FontFamily.Monospace,
                    )

                    Text(
                        text = "Algunos videos requieren cuenta.",
                        color = TextMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LoginSite.entries.forEach { site ->
                            Surface(
                                enabled = !isCookieActionBusy,
                                onClick = {
                                    if (!isCookieActionBusy) {
                                        sessionMessage = null
                                        activeLoginSite = site
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                                color = SurfaceDark,
                                border = BorderStroke(1.dp, BorderDark),
                            ) {
                                Text(
                                    text = site.label,
                                    color = TextPrimary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                )
                            }
                        }

                        if (hasSavedCookies) {
                            Surface(
                                enabled = !isCookieActionBusy,
                                onClick = {
                                    if (!isCookieActionBusy) {
                                        isCookieActionBusy = true
                                        coroutineScope.launch {
                                            try {
                                                withContext(Dispatchers.IO) {
                                                    CookiesManager.clearSavedCookies(appContext)
                                                }
                                                hasSavedCookies = false
                                                sessionMessage = "Sesión eliminada."
                                            } catch (ce: CancellationException) {
                                                throw ce
                                            } catch (_: Exception) {
                                                sessionMessage = "No se pudo eliminar la sesión."
                                            } finally {
                                                isCookieActionBusy = false
                                            }
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                                color = StatusRedBg,
                                border = BorderStroke(1.dp, StatusRedBorder),
                            ) {
                                Text(
                                    text = "Borrar sesión",
                                    color = StatusRed,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                )
                            }
                        }
                    }

                    sessionMessage?.let { msg ->
                        Text(
                            text = msg,
                            color = TextSecondary,
                            fontSize = 12.sp,
                        )
                    }
                }

                activeLoginSite?.let { site ->
                    WebViewLoginDialog(
                        site = site,
                        isSaving = isCookieActionBusy,
                        onSaveSession = {
                            if (!isCookieActionBusy) {
                                isCookieActionBusy = true
                                coroutineScope.launch {
                                    try {
                                        val (savedCount, savedNow) = withContext(Dispatchers.IO) {
                                            val count = CookiesManager.saveCookiesFromWebView(appContext)
                                            val hasAny = CookiesManager.hasSavedCookies(appContext)
                                            count to hasAny
                                        }
                                        hasSavedCookies = savedNow
                                        sessionMessage = if (savedCount > 0) {
                                            "Sesión guardada correctamente."
                                        } else {
                                            "No se detectaron cookies activas. Iniciá sesión primero."
                                        }
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (_: Exception) {
                                        sessionMessage = "No se pudo guardar la sesión."
                                    } finally {
                                        isCookieActionBusy = false
                                        activeLoginSite = null
                                    }
                                }
                            }
                        },
                        onDismiss = {
                            if (!isCookieActionBusy) {
                                activeLoginSite = null
                            }
                        },
                    )
                }

                val (rateLimitInput, onRateLimitChange) = rememberDebouncedTextState(
                    persistedValue = config.rateLimit,
                    onSave = { value ->
                        onUpdateConfig { it.copy(rateLimit = value) }
                    },
                )
                val (extraArgsInput, onExtraArgsChange) = rememberDebouncedTextState(
                    persistedValue = config.extraArgs,
                    onSave = { value ->
                        onUpdateConfig { it.copy(extraArgs = value) }
                    },
                )

                SettingsCard {
                    SectionLabel("COLA DE DESCARGAS")

                    Text(
                        text = "Descargas simultáneas",
                        color = TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        (DownloadConfig.MIN_CONCURRENT_DOWNLOADS..DownloadConfig.MAX_CONCURRENT_DOWNLOADS)
                            .forEach { limit ->
                                PillOptionButton(
                                    label = limit.toString(),
                                    selected = config.effectiveMaxConcurrentDownloads() == limit,
                                    onClick = {
                                        onUpdateConfig { it.copy(maxConcurrentDownloads = limit) }
                                    },
                                )
                            }
                    }

                    Text(
                        text = "Máximo de descargas activas al mismo tiempo.",
                        color = TextMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                }

                SettingsCard {
                    SectionLabel("RED Y OPCIONES PERSONALIZADAS")

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Límite de velocidad",
                            color = TextMuted,
                            fontSize = 12.sp,
                        )
                        StyledTextInput(
                            value = rateLimitInput,
                            onValueChange = onRateLimitChange,
                            placeholder = "Ej: 5M (sin límite si está vacío)",
                        )
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Opciones personalizadas",
                            color = TextMuted,
                            fontSize = 12.sp,
                        )
                        StyledTextInput(
                            value = extraArgsInput,
                            onValueChange = onExtraArgsChange,
                            placeholder = "Opciones adicionales (opcional)",
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
    }

    pendingAutoDeleteConfirm?.let { period ->
        val folderDisplay = if (config.outputTreeUri.isBlank()) {
            "${config.outputFolderLabel}/DownloadAny"
        } else {
            config.outputFolderLabel
        }
        val previewCount = pendingAutoDeletePreviewCount

        AlertDialog(
            onDismissRequest = { pendingAutoDeleteConfirm = null },
            containerColor = CardDark,
            shape = RoundedCornerShape(16.dp),
            title = {
                Text(
                    text = "Confirmar limpieza automática",
                    color = TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp,
                    fontFamily = FontFamily.Monospace,
                )
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Al activar «${period.label}», se borrarán de forma permanente los archivos descargados o recortados por Download Any en «$folderDisplay» que superen ese tiempo.",
                        color = TextSecondary,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                    )
                    Text(
                        text = "Nunca se borrarán otros archivos personales que ya estuvieran en tu carpeta.",
                        color = TextMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                    if (previewCount != null) {
                        val hasExpired = previewCount > 0
                        val previewText = when (previewCount) {
                            0 -> "Por ahora no hay archivos vencidos para borrar en esta carpeta."
                            1 -> "Se borrará ahora mismo 1 archivo descargado por la app que ya supera ese tiempo."
                            else -> "Se borrarán ahora mismo $previewCount archivos descargados por la app que ya superan ese tiempo."
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (hasExpired) Color(0xFF1F1A10) else InputDark)
                                .border(
                                    width = 1.dp,
                                    color = if (hasExpired) Color(0xFF4A3B1C) else BorderDark,
                                    shape = RoundedCornerShape(10.dp),
                                )
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                        ) {
                            Text(
                                text = previewText,
                                color = if (hasExpired) AccentAmber else TextMuted,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                            )
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingAutoDeleteConfirm = null },
                ) {
                    Text(
                        text = "Cancelar",
                        color = TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingAutoDeleteConfirm = null
                        onUpdateConfig { it.copy(autoDeleteAfter = period) }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PillWhite,
                        contentColor = OnPillWhite,
                    ),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(
                        text = "Activar limpieza",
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
private fun SettingsCard(
    content: @Composable () -> Unit,
) {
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
            content()
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        color = TextMuted,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp,
    )
}

@Composable
private fun PillOptionButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) PillWhite else SurfaceDark,
        border = BorderStroke(1.dp, if (selected) PillWhite else BorderDark),
    ) {
        Text(
            text = label,
            color = if (selected) OnPillWhite else TextSecondary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun SettingsToggleRow(
    label: String,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (checked) Color(0xFF1E1E1E) else InputDark)
            .border(
                width = 1.dp,
                color = if (checked) Color(0xFF4A4A4A) else BorderDark,
                shape = RoundedCornerShape(10.dp),
            )
            .toggleable(
                value = checked,
                role = Role.Checkbox,
                onValueChange = { onToggle() },
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(18.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(if (checked) PillWhite else SurfaceDark)
                .border(
                    width = 1.dp,
                    color = if (checked) PillWhite else Color(0xFF3A3A3A),
                    shape = RoundedCornerShape(5.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = OnPillWhite,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
        Text(
            text = label,
            color = TextPrimary,
            fontSize = 13.sp,
        )
    }
}

@Composable
private fun rememberDebouncedTextState(
    persistedValue: String,
    onSave: (String) -> Unit,
): Pair<String, (String) -> Unit> {
    val saver = remember { DebouncedSettingSaver(persistedValue) }
    var localValue by remember { mutableStateOf(persistedValue) }
    val latestOnSave by rememberUpdatedState(onSave)

    LaunchedEffect(persistedValue) {
        val reconciled = saver.syncExternalValue(persistedValue)
        if (reconciled != localValue) {
            localValue = reconciled
        }
    }

    LaunchedEffect(localValue) {
        saver.awaitAndPersist { latestOnSave(it) }
    }

    DisposableEffect(saver) {
        onDispose {
            saver.flushIfDirty { latestOnSave(it) }
        }
    }

    val onChange: (String) -> Unit = { next ->
        saver.onDraftChanged(next)
        localValue = next
    }
    return localValue to onChange
}

@Composable
private fun StyledTextInput(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(InputDark)
            .border(1.dp, BorderDark, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 11.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) {
            Text(
                text = placeholder,
                color = Color(0xFF666666),
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = TextStyle(
                color = TextPrimary,
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
            ),
            cursorBrush = SolidColor(PillWhite),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebViewLoginDialog(
    site: LoginSite,
    isSaving: Boolean = false,
    onSaveSession: () -> Unit,
    onDismiss: () -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    DisposableEffect(lifecycleOwner, webViewRef) {
        val currentWebView = webViewRef
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    currentWebView?.onPause()
                    currentWebView?.pauseTimers()
                }

                Lifecycle.Event.ON_RESUME -> {
                    currentWebView?.onResume()
                    currentWebView?.resumeTimers()
                }

                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    Dialog(
        onDismissRequest = { if (!isSaving) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        BackHandler(enabled = !isSaving) {
            val wv = webViewRef
            if (wv != null && wv.canGoBack()) {
                wv.goBack()
            } else {
                onDismiss()
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(PureBlack)
                .safeDrawingPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(SurfaceDark)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Iniciar sesión · ${site.label}",
                    color = TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                Spacer(modifier = Modifier.width(8.dp))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        enabled = !isSaving,
                        onClick = onSaveSession,
                        shape = RoundedCornerShape(10.dp),
                        color = PillWhite,
                    ) {
                        Text(
                            text = if (isSaving) "Guardando..." else "Guardar sesión",
                            color = OnPillWhite,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }

                    Surface(
                        enabled = !isSaving,
                        onClick = onDismiss,
                        shape = RoundedCornerShape(10.dp),
                        color = InputDark,
                        border = BorderStroke(1.dp, BorderDark),
                    ) {
                        Text(
                            text = "Cerrar",
                            color = TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }

            HorizontalDivider(color = BorderDark, thickness = 1.dp)

            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        settings.setGeolocationEnabled(false)
                        applyDeprecatedHardeningSettings(settings)
                        settings.userAgentString = settings.userAgentString.replace("; wv", "")

                        val cookieManager = CookieManager.getInstance()
                        cookieManager.setAcceptCookie(true)
                        cookieManager.setAcceptThirdPartyCookies(this, true)

                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean = WebViewSecurityPolicy.shouldBlockNavigation(
                                request?.url?.toString(),
                            )

                            @Deprecated("Deprecated in Java")
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                url: String?,
                            ): Boolean = WebViewSecurityPolicy.shouldBlockNavigation(url)
                        }

                        onResume()
                        resumeTimers()
                        if (WebViewSecurityPolicy.isAllowedNavigationUrl(site.loginUrl)) {
                            loadUrl(site.loginUrl)
                        }
                    }.also { webViewRef = it }
                },
                onRelease = { webView ->
                    if (webViewRef === webView) {
                        webViewRef = null
                    }
                    webView.onPause()
                    webView.stopLoading()
                    webView.destroy()
                },
            )
        }
    }
}

@Suppress("DEPRECATION")
private fun applyDeprecatedHardeningSettings(settings: WebSettings) {
    settings.allowFileAccessFromFileURLs = false
    settings.allowUniversalAccessFromFileURLs = false
    settings.savePassword = false
    settings.saveFormData = false
}
