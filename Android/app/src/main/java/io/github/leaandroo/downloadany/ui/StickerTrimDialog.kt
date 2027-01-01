package io.github.leaandroo.downloadany.ui

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.leaandroo.downloadany.core.DownloadHistoryStore
import io.github.leaandroo.downloadany.stickers.StickerConverter
import io.github.leaandroo.downloadany.ui.theme.BorderDark
import io.github.leaandroo.downloadany.ui.theme.CardDark
import io.github.leaandroo.downloadany.ui.theme.InputDark
import io.github.leaandroo.downloadany.ui.theme.OnPillWhite
import io.github.leaandroo.downloadany.ui.theme.PillWhite
import io.github.leaandroo.downloadany.ui.theme.StatusGreen
import io.github.leaandroo.downloadany.ui.theme.StatusGreenBg
import io.github.leaandroo.downloadany.ui.theme.StatusGreenBorder
import io.github.leaandroo.downloadany.ui.theme.StatusRed
import io.github.leaandroo.downloadany.ui.theme.SurfaceDark
import io.github.leaandroo.downloadany.ui.theme.TextMuted
import io.github.leaandroo.downloadany.ui.theme.TextPrimary
import io.github.leaandroo.downloadany.ui.theme.TextSecondary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class TrimDragTarget {
    None,
    StartHandle,
    EndHandle,
    WindowBody,
}

@Composable
fun StickerTrimDialog(
    sourceUri: Uri,
    durationMs: Long,
    onConfirm: (startSeconds: Float, durationSeconds: Float, newFileName: String?, speedUpToFit: Boolean) -> Unit,
    onDismiss: () -> Unit,
    title: String = "Elegir tramo del sticker",
    maxDurationSeconds: Float? = StickerConverter.MAX_DURATION_SECONDS.toFloat(),
    hintText: String = "Arrastrá los bordes para ajustar inicio y fin (máx. 10s), o el centro para mover el tramo.",
    initialFileName: String? = null,
    allowSpeedUpToFit: Boolean = false,
) {
    val appContext = LocalContext.current.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val safeDurationMs = durationMs.coerceAtLeast(1_000L)
    val totalSeconds = (safeDurationMs / 1000f).coerceAtLeast(1f)
    val saveKey = sourceUri.toString()

    val canSpeedUp = allowSpeedUpToFit &&
        maxDurationSeconds != null &&
        totalSeconds > maxDurationSeconds + 0.5f
    var speedUpToFit by rememberSaveable(saveKey) { mutableStateOf(false) }

    val baseMaxWindowSec = if (maxDurationSeconds != null) {
        minOf(maxDurationSeconds, totalSeconds)
    } else {
        totalSeconds
    }
    val maxWindowSec = if (canSpeedUp && speedUpToFit) {
        minOf(totalSeconds, StickerConverter.MAX_SPEED_UP_SOURCE_DURATION_SECONDS)
    } else {
        baseMaxWindowSec
    }
    val minWindowSec = minOf(1f, totalSeconds)

    var startSeconds by rememberSaveable(saveKey) { mutableFloatStateOf(0f) }
    var endSeconds by rememberSaveable(saveKey) { mutableFloatStateOf(baseMaxWindowSec) }
    var previewSeconds by rememberSaveable(saveKey) { mutableFloatStateOf(0f) }
    var fileNameInput by rememberSaveable(saveKey, initialFileName) {
        mutableStateOf(initialFileName.orEmpty())
    }

    val selectedDurationSec = (endSeconds - startSeconds).coerceIn(minWindowSec, maxWindowSec)
    val activeSpeedFactor = if (canSpeedUp && speedUpToFit) {
        StickerConverter.computeSpeedUpFactor(selectedDurationSec)
    } else {
        1.0f
    }

    val trimmedName = fileNameInput.trim()
    val sanitizedResult = if (initialFileName != null) {
        DownloadHistoryStore.sanitizeNewFileName(trimmedName, initialFileName)
    } else {
        null
    }
    val fileNameError: String? = sanitizedResult?.exceptionOrNull()?.message
    val sanitizedName: String? = sanitizedResult?.getOrNull()

    val startMs = (startSeconds * 1000f).toLong()
    val endMs = (endSeconds * 1000f).toLong()
    val isTrimmed = startMs > 50L || endMs < safeDurationMs - 50L
    val isRenamed = initialFileName != null &&
        sanitizedName != null &&
        sanitizedName != initialFileName

    val effectiveConfirmLabel = if (initialFileName != null) {
        when {
            isTrimmed -> "Guardar recorte"
            isRenamed -> "Guardar nombre"
            else -> "Guardar"
        }
    } else {
        "Crear sticker"
    }
    val canConfirm = if (initialFileName != null) {
        fileNameError == null && (isTrimmed || isRenamed)
    } else {
        true
    }

    var previewFrame by remember(sourceUri) { mutableStateOf<ImageBitmap?>(null) }
    var isPreviewPlaying by remember { mutableStateOf(false) }
    val playerGuard = remember(sourceUri) { createAndroidMediaPlayerGuard() }
    val surfaceHolder = remember { arrayOfNulls<Surface>(1) }
    val stopJobHolder = remember { arrayOfNulls<Job>(1) }

    fun releaseSurface() {
        runCatching { surfaceHolder[0]?.release() }
        surfaceHolder[0] = null
    }

    fun stopPreview() {
        stopJobHolder[0]?.cancel()
        stopJobHolder[0] = null
        playerGuard.releaseCurrent()
        releaseSurface()
        isPreviewPlaying = false
    }

    fun startPlaybackOnSurface(textureView: TextureView, surfaceTexture: SurfaceTexture) {
        stopJobHolder[0]?.cancel()
        stopJobHolder[0] = null
        playerGuard.releaseCurrent()
        releaseSurface()

        val surface = Surface(surfaceTexture)
        surfaceHolder[0] = surface
        val clipStartMs = (startSeconds * 1000f).roundToInt()
        val clipLengthMs = ((endSeconds - startSeconds).coerceAtLeast(0.5f) * 1000f).toLong()

        val token = playerGuard.prepare(
            create = { MediaPlayer() },
            configure = { sessionToken, mp ->
                if (sourceUri.scheme == "file" && !sourceUri.path.isNullOrBlank()) {
                    mp.setDataSource(sourceUri.path!!)
                } else {
                    mp.setDataSource(appContext, sourceUri)
                }
                mp.setSurface(surface)
                mp.setOnVideoSizeChangedListener { _, videoW, videoH ->
                    playerGuard.runIfActive(sessionToken) {
                        applyFitCenterTransform(textureView, videoW, videoH)
                    }
                }
                mp.setOnPreparedListener { prepared ->
                    playerGuard.onPrepared(
                        token = sessionToken,
                        player = prepared,
                        onFailure = { stopPreview() },
                    ) { readyPlayer ->
                        applyFitCenterTransform(
                            textureView,
                            readyPlayer.videoWidth,
                            readyPlayer.videoHeight,
                        )
                        readyPlayer.seekTo(clipStartMs)
                        readyPlayer.start()
                        stopJobHolder[0]?.cancel()
                        stopJobHolder[0] = scope.launch {
                            delay(clipLengthMs)
                            if (playerGuard.isTokenActive(sessionToken)) {
                                stopPreview()
                            }
                        }
                    }
                }
                mp.setOnCompletionListener {
                    playerGuard.runIfActive(sessionToken) {
                        stopPreview()
                    }
                }
                mp.setOnErrorListener { failedPlayer, _, _ ->
                    playerGuard.onError(sessionToken, failedPlayer) {
                        stopPreview()
                    }
                    true
                }
                mp.prepareAsync()
            },
            onFailure = { stopPreview() },
        )
        if (token == MediaPlayerLifecycleGuard.INVALID_TOKEN) {
            releaseSurface()
            isPreviewPlaying = false
        }
    }

    DisposableEffect(lifecycleOwner, sourceUri) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                stopPreview()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            stopJobHolder[0]?.cancel()
            stopJobHolder[0] = null
            playerGuard.dispose()
            releaseSurface()
        }
    }

    // Load video frame (or sampled static image fallback for GIFs) at the active scrub position
    val previewKey = (previewSeconds * 5f).roundToInt()
    LaunchedEffect(sourceUri, previewKey) {
        delay(80L)
        val frame = withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            val videoFrame = try {
                if (sourceUri.scheme == "file" && !sourceUri.path.isNullOrBlank()) {
                    retriever.setDataSource(sourceUri.path!!)
                } else {
                    retriever.setDataSource(appContext, sourceUri)
                }
                val timeUs = (previewSeconds * 1_000_000f).toLong().coerceAtLeast(0L)
                extractScaledVideoFrame(
                    retriever = retriever,
                    timeUs = timeUs,
                    option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxWidth = ThumbnailCachePolicy.TRIM_PREVIEW_MAX_WIDTH,
                    maxHeight = ThumbnailCachePolicy.TRIM_PREVIEW_MAX_HEIGHT,
                )?.asImageBitmap()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            } finally {
                runCatching { retriever.release() }
            }
            videoFrame ?: try {
                decodeSampledImageFromUri(
                    context = appContext,
                    uri = sourceUri,
                    maxWidth = ThumbnailCachePolicy.TRIM_PREVIEW_MAX_WIDTH,
                    maxHeight = ThumbnailCachePolicy.TRIM_PREVIEW_MAX_HEIGHT,
                )?.asImageBitmap()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
        }
        if (frame != null) {
            previewFrame = frame
        }
    }

    AlertDialog(
        onDismissRequest = {
            stopPreview()
            onDismiss()
        },
        containerColor = CardDark,
        shape = RoundedCornerShape(16.dp),
        title = {
            Text(
                text = title,
                color = TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 17.sp,
                fontFamily = FontFamily.Monospace,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Video & frame preview box
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(184.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(InputDark),
                    contentAlignment = Alignment.Center,
                ) {
                    val bmp = previewFrame
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = "Vista previa del tramo",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Movie,
                            contentDescription = null,
                            tint = TextMuted,
                            modifier = Modifier.size(32.dp),
                        )
                    }

                    if (isPreviewPlaying) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                TextureView(ctx).apply {
                                    isOpaque = false
                                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                        override fun onSurfaceTextureAvailable(
                                            st: SurfaceTexture,
                                            width: Int,
                                            height: Int,
                                        ) {
                                            startPlaybackOnSurface(this@apply, st)
                                        }

                                        override fun onSurfaceTextureSizeChanged(
                                            st: SurfaceTexture,
                                            width: Int,
                                            height: Int,
                                        ) {
                                            playerGuard.withActivePlayer { mp ->
                                                runCatching {
                                                    applyFitCenterTransform(
                                                        this@apply,
                                                        mp.videoWidth,
                                                        mp.videoHeight,
                                                    )
                                                }
                                            }
                                        }

                                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                            stopPreview()
                                            return true
                                        }

                                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                                    }
                                }
                            },
                        )
                    }
                }

                // Selected start -> end & duration badge
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "${formatSeconds(startSeconds)} → ${formatSeconds(endSeconds)}",
                            color = TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                        )
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = SurfaceDark,
                            border = BorderStroke(1.dp, BorderDark),
                        ) {
                            Text(
                                text = if (activeSpeedFactor > 1.01f) {
                                    String.format(
                                        Locale.US,
                                        "%.1fs · %.1fx → 9.8s",
                                        selectedDurationSec,
                                        activeSpeedFactor,
                                    )
                                } else {
                                    String.format(Locale.US, "%.1fs", selectedDurationSec)
                                },
                                color = StatusGreen,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }

                    Text(
                        text = formatSeconds(totalSeconds),
                        color = TextMuted,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                // Dual-handle interactive timeline trimmer (start + end + body drag)
                DualHandleTimelineTrimmer(
                    totalSeconds = totalSeconds,
                    startSeconds = startSeconds,
                    endSeconds = endSeconds,
                    minDurationSec = minWindowSec,
                    maxDurationSec = maxWindowSec,
                    onRangeChange = { newStart, newEnd, focusedSec ->
                        if (isPreviewPlaying) stopPreview()
                        startSeconds = newStart
                        endSeconds = newEnd
                        previewSeconds = focusedSec
                    },
                )

                Text(
                    text = hintText,
                    color = TextMuted,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )

                if (canSpeedUp) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = if (speedUpToFit) StatusGreenBg else SurfaceDark,
                        border = BorderStroke(
                            1.dp,
                            if (speedUpToFit) StatusGreenBorder else BorderDark,
                        ),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Speed,
                                contentDescription = null,
                                tint = if (speedUpToFit) StatusGreen else TextSecondary,
                                modifier = Modifier.size(18.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Acelerar para que entre en 10 s",
                                    color = TextPrimary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    fontFamily = FontFamily.Monospace,
                                )
                                Text(
                                    text = "Elegí hasta ${minOf(totalSeconds, StickerConverter.MAX_SPEED_UP_SOURCE_DURATION_SECONDS).roundToInt()} s y aceleramos video y audio.",
                                    color = TextMuted,
                                    fontSize = 10.sp,
                                    lineHeight = 14.sp,
                                )
                            }
                            Switch(
                                checked = speedUpToFit,
                                onCheckedChange = { enabled ->
                                    if (isPreviewPlaying) stopPreview()
                                    speedUpToFit = enabled
                                    if (enabled) {
                                        val expandedCap = minOf(
                                            totalSeconds,
                                            StickerConverter.MAX_SPEED_UP_SOURCE_DURATION_SECONDS,
                                        )
                                        val targetEnd = (startSeconds + expandedCap).coerceAtMost(totalSeconds)
                                        if (targetEnd > endSeconds) {
                                            endSeconds = targetEnd
                                        }
                                    } else {
                                        val clampedEnd = (startSeconds + baseMaxWindowSec).coerceAtMost(totalSeconds)
                                        if (endSeconds > clampedEnd) {
                                            endSeconds = clampedEnd
                                        }
                                    }
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = OnPillWhite,
                                    checkedTrackColor = StatusGreen,
                                    uncheckedThumbColor = TextSecondary,
                                    uncheckedTrackColor = InputDark,
                                    uncheckedBorderColor = BorderDark,
                                ),
                            )
                        }
                    }
                }

                // Synchronized video + audio preview toggle button
                Surface(
                    onClick = {
                        if (isPreviewPlaying) {
                            stopPreview()
                        } else {
                            isPreviewPlaying = true
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = if (isPreviewPlaying) StatusGreenBg else SurfaceDark,
                    border = BorderStroke(
                        1.dp,
                        if (isPreviewPlaying) StatusGreenBorder else BorderDark,
                    ),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            imageVector = if (isPreviewPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            tint = if (isPreviewPlaying) StatusGreen else TextSecondary,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isPreviewPlaying) "Detener vista previa" else "Ver y escuchar tramo",
                            color = if (isPreviewPlaying) StatusGreen else TextSecondary,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }

                if (initialFileName != null) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Nombre del archivo",
                            color = TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            fontFamily = FontFamily.Monospace,
                        )
                        OutlinedTextField(
                            value = fileNameInput,
                            onValueChange = { fileNameInput = it },
                            singleLine = true,
                            isError = fileNameError != null,
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = {
                                Text(
                                    text = "Nuevo nombre",
                                    color = TextMuted,
                                    fontSize = 13.sp,
                                )
                            },
                            colors = darkOutlinedTextFieldColors(),
                            shape = RoundedCornerShape(10.dp),
                        )
                        Text(
                            text = fileNameError ?: "Si no escribís una extensión, se mantiene la original.",
                            color = if (fileNameError != null) StatusRed else TextMuted,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    stopPreview()
                    onDismiss()
                },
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
                    stopPreview()
                    onConfirm(
                        startSeconds,
                        selectedDurationSec,
                        if (initialFileName != null) trimmedName else null,
                        canSpeedUp && speedUpToFit,
                    )
                },
                enabled = canConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = PillWhite,
                    contentColor = OnPillWhite,
                    disabledContainerColor = Color(0xFF262626),
                    disabledContentColor = TextMuted,
                ),
                shape = RoundedCornerShape(10.dp),
            ) {
                Text(
                    text = effectiveConfirmLabel,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                )
            }
        },
    )
}

@Composable
private fun DualHandleTimelineTrimmer(
    totalSeconds: Float,
    startSeconds: Float,
    endSeconds: Float,
    minDurationSec: Float,
    maxDurationSec: Float,
    onRangeChange: (newStart: Float, newEnd: Float, focusedSeconds: Float) -> Unit,
) {
    val density = LocalDensity.current
    val handleWidthDp = 16.dp
    val barHeightDp = 48.dp

    val latestStart by rememberUpdatedState(startSeconds)
    val latestEnd by rememberUpdatedState(endSeconds)
    val latestOnRangeChange by rememberUpdatedState(onRangeChange)

    fun adjustRange(
        deltaStart: Float = 0f,
        deltaEnd: Float = 0f,
        focusEnd: Boolean = false,
    ): Boolean {
        var s = latestStart
        var e = latestEnd
        if (deltaStart != 0f) {
            s = (s + deltaStart).coerceIn(0f, (totalSeconds - minDurationSec).coerceAtLeast(0f))
            if (e - s < minDurationSec) {
                e = (s + minDurationSec).coerceAtMost(totalSeconds)
                s = (e - minDurationSec).coerceAtLeast(0f)
            } else if (e - s > maxDurationSec) {
                e = (s + maxDurationSec).coerceAtMost(totalSeconds)
            }
        }
        if (deltaEnd != 0f) {
            e = (e + deltaEnd).coerceIn(minDurationSec, totalSeconds)
            if (e - s < minDurationSec) {
                s = (e - minDurationSec).coerceAtLeast(0f)
                e = (s + minDurationSec).coerceAtMost(totalSeconds)
            } else if (e - s > maxDurationSec) {
                s = (e - maxDurationSec).coerceAtLeast(0f)
            }
        }
        if (abs(s - latestStart) < 0.01f && abs(e - latestEnd) < 0.01f) return false
        latestOnRangeChange(s, e, if (focusEnd) e else s)
        return true
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(barHeightDp)
            .semantics {
                contentDescription = "Selector de tramo de video"
                stateDescription =
                    "Desde ${formatSeconds(startSeconds)} hasta ${formatSeconds(endSeconds)} de ${formatSeconds(totalSeconds)}"
                customActions = listOf(
                    CustomAccessibilityAction("Adelantar inicio 1 segundo") {
                        adjustRange(deltaStart = 1f, focusEnd = false)
                    },
                    CustomAccessibilityAction("Retroceder inicio 1 segundo") {
                        adjustRange(deltaStart = -1f, focusEnd = false)
                    },
                    CustomAccessibilityAction("Adelantar fin 1 segundo") {
                        adjustRange(deltaEnd = 1f, focusEnd = true)
                    },
                    CustomAccessibilityAction("Retroceder fin 1 segundo") {
                        adjustRange(deltaEnd = -1f, focusEnd = true)
                    },
                )
            },
    ) {
        val totalWidthPx = with(density) { maxWidth.toPx() }
        val handleWidthPx = with(density) { handleWidthDp.toPx() }
        val usableWidthPx = (totalWidthPx - handleWidthPx * 2f).coerceAtLeast(1f)
        val touchSlopPx = with(density) { 26.dp.toPx() }

        val startFraction = (startSeconds / totalSeconds).coerceIn(0f, 1f)
        val endFraction = (endSeconds / totalSeconds).coerceIn(startFraction, 1f)

        val leftHandleX = startFraction * usableWidthPx
        val rightHandleX = handleWidthPx + endFraction * usableWidthPx
        val selectionWidthPx = (rightHandleX - leftHandleX + handleWidthPx).coerceAtLeast(handleWidthPx * 2f)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(totalSeconds, usableWidthPx, minDurationSec, maxDurationSec) {
                    var activeTarget = TrimDragTarget.None
                    var dragStart = 0f
                    var dragEnd = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            dragStart = latestStart
                            dragEnd = latestEnd
                            val curStartPx = (dragStart / totalSeconds) * usableWidthPx
                            val curEndPx = handleWidthPx + (dragEnd / totalSeconds) * usableWidthPx
                            val startCenterX = curStartPx + handleWidthPx / 2f
                            val endCenterX = curEndPx + handleWidthPx / 2f

                            val distStart = abs(offset.x - startCenterX)
                            val distEnd = abs(offset.x - endCenterX)

                            activeTarget = when {
                                distStart <= touchSlopPx && distStart <= distEnd -> TrimDragTarget.StartHandle
                                distEnd <= touchSlopPx -> TrimDragTarget.EndHandle
                                offset.x in curStartPx..(curEndPx + handleWidthPx) -> TrimDragTarget.WindowBody
                                offset.x < startCenterX -> TrimDragTarget.StartHandle
                                else -> TrimDragTarget.EndHandle
                            }
                        },
                        onDragEnd = { activeTarget = TrimDragTarget.None },
                        onDragCancel = { activeTarget = TrimDragTarget.None },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            val deltaSec = (dragAmount / usableWidthPx) * totalSeconds
                            var s = dragStart
                            var e = dragEnd

                            when (activeTarget) {
                                TrimDragTarget.StartHandle -> {
                                    s = (s + deltaSec).coerceIn(0f, (totalSeconds - minDurationSec).coerceAtLeast(0f))
                                    if (e - s < minDurationSec) {
                                        e = (s + minDurationSec).coerceAtMost(totalSeconds)
                                        s = (e - minDurationSec).coerceAtLeast(0f)
                                    } else if (e - s > maxDurationSec) {
                                        e = (s + maxDurationSec).coerceAtMost(totalSeconds)
                                    }
                                    dragStart = s
                                    dragEnd = e
                                    latestOnRangeChange(s, e, s)
                                }

                                TrimDragTarget.EndHandle -> {
                                    e = (e + deltaSec).coerceIn(minDurationSec, totalSeconds)
                                    if (e - s < minDurationSec) {
                                        s = (e - minDurationSec).coerceAtLeast(0f)
                                        e = (s + minDurationSec).coerceAtMost(totalSeconds)
                                    } else if (e - s > maxDurationSec) {
                                        s = (e - maxDurationSec).coerceAtLeast(0f)
                                    }
                                    dragStart = s
                                    dragEnd = e
                                    latestOnRangeChange(s, e, e)
                                }

                                TrimDragTarget.WindowBody -> {
                                    val span = (e - s).coerceIn(minDurationSec, maxDurationSec)
                                    val nextStart = (s + deltaSec).coerceIn(0f, (totalSeconds - span).coerceAtLeast(0f))
                                    val nextEnd = (nextStart + span).coerceAtMost(totalSeconds)
                                    dragStart = nextStart
                                    dragEnd = nextEnd
                                    latestOnRangeChange(nextStart, nextEnd, nextStart)
                                }

                                TrimDragTarget.None -> Unit
                            }
                        },
                    )
                },
        ) {
            // Unselected background track
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(10.dp))
                    .background(InputDark)
                    .border(1.dp, BorderDark, RoundedCornerShape(10.dp)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 18.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    repeat(12) {
                        Box(
                            modifier = Modifier
                                .width(2.dp)
                                .height(14.dp)
                                .clip(RoundedCornerShape(1.dp))
                                .background(Color(0xFF282828)),
                        )
                    }
                }
            }

            // Highlighted active window between left and right handles
            val selectionWidthDp = with(density) { selectionWidthPx.toDp() }
            Box(
                modifier = Modifier
                    .offset { IntOffset(leftHandleX.roundToInt(), 0) }
                    .width(selectionWidthDp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0x33FFFFFF))
                    .border(2.dp, PillWhite, RoundedCornerShape(10.dp)),
            ) {
                // Left grip handle
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .width(handleWidthDp)
                        .fillMaxHeight()
                        .background(PillWhite),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .width(2.dp)
                            .height(16.dp)
                            .clip(RoundedCornerShape(1.dp))
                            .background(OnPillWhite),
                    )
                }

                // Right grip handle
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .width(handleWidthDp)
                        .fillMaxHeight()
                        .background(PillWhite),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .width(2.dp)
                            .height(16.dp)
                            .clip(RoundedCornerShape(1.dp))
                            .background(OnPillWhite),
                    )
                }
            }
        }
    }
}

private fun applyFitCenterTransform(textureView: TextureView, videoW: Int, videoH: Int) {
    val viewW = textureView.width.toFloat()
    val viewH = textureView.height.toFloat()
    if (viewW <= 0f || viewH <= 0f || videoW <= 0 || videoH <= 0) return

    val videoRatio = videoW.toFloat() / videoH.toFloat()
    val viewRatio = viewW / viewH

    var scaleX = 1f
    var scaleY = 1f
    if (videoRatio > viewRatio) {
        scaleY = viewRatio / videoRatio
    } else {
        scaleX = videoRatio / viewRatio
    }

    val pivotX = viewW / 2f
    val pivotY = viewH / 2f
    val matrix = Matrix()
    matrix.setScale(scaleX, scaleY, pivotX, pivotY)
    textureView.setTransform(matrix)
}

private fun formatSeconds(seconds: Float): String {
    val total = seconds.roundToInt().coerceAtLeast(0)
    val mins = total / 60
    val secs = total % 60
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}
