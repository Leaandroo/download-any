package io.github.leaandroo.downloadany.service

import io.github.leaandroo.downloadany.core.DetectedPlatform
import io.github.leaandroo.downloadany.core.DownloadConfig
import io.github.leaandroo.downloadany.core.DownloadMode

enum class QueueItemStatus(val label: String) {
    Queued("En cola"),
    Downloading("Descargando"),
    Processing("Procesando"),
    Completed("Listo"),
    Failed("Error"),
    Cancelled("Cancelado");

    val isActive: Boolean
        get() = this == Downloading || this == Processing

    val isInFlight: Boolean
        get() = this == Queued || isActive

    val isClearable: Boolean
        get() = this == Completed || this == Failed || this == Cancelled
}

data class PendingStickerTrimInfo(
    val sourceFilePath: String,
    val durationMs: Long,
)

data class DownloadQueueItem(
    val id: String,
    val runId: Long = 1L,
    val rawUrl: String,
    val normalizedUrl: String,
    val titleHint: String? = null,
    val playlistPosition: Pair<Int, Int>? = null,
    val isPlaylistExpansion: Boolean = false,
    val platform: DetectedPlatform,
    val config: DownloadConfig,
    val downloadYoutubePlaylist: Boolean,
    val asWhatsAppSticker: Boolean = false,
    val status: QueueItemStatus = QueueItemStatus.Queued,
    val stage: DownloadStage = DownloadStage("En cola", "Esperando turno en la cola..."),
    val progressPercent: Float = 0f,
    val progressEtaSeconds: Long = -1L,
    val progressLine: String = "",
    val playlistProgress: PlaylistProgress? = null,
    val isStickerConversion: Boolean = false,
    val savedFiles: List<SavedFileRef> = emptyList(),
    val stickerCreated: Boolean = false,
    val pendingStickerTrim: PendingStickerTrimInfo? = null,
    val message: String = "",
    val errorLogSaved: Boolean = false,
    val logs: List<String> = emptyList(),
    val enqueuedOrder: Long = 0L,
    val processId: String? = null,
) {
    fun formatTag(): String = when {
        asWhatsAppSticker -> "Sticker"
        config.mode == DownloadMode.AudioOnly -> config.audioFormat.label
        else -> "${config.quality.label} · ${config.videoContainer.label}"
    }

    fun effectivePlaylistBadge(): String? {
        playlistProgress?.let { return it.badgeLabel() }
        return playlistPosition?.let { (cur, total) -> "Playlist · $cur de $total" }
    }

    fun displayTitle(): String {
        playlistProgress?.currentTitle?.takeIf { it.isNotBlank() }?.let { return it }
        titleHint?.takeIf { it.isNotBlank() }?.let { return it }
        if (status == QueueItemStatus.Completed) {
            if (stickerCreated) {
                return "Sticker para WhatsApp"
            }
            when (savedFiles.size) {
                1 -> return savedFiles.first().fileName
                in 2..Int.MAX_VALUE -> return "${savedFiles.size} archivos guardados"
            }
        }
        return rawUrl
    }
}

internal fun classifyActiveQueueStatus(stage: DownloadStage): QueueItemStatus = when (stage.title) {
    "Descargando video",
    "Descargando audio",
    "Descargando archivo",
    "Descargando GIF",
    "Descargando portada",
    "Descargando subtítulos",
    "Descargando playlist",
    "Verificando archivo",
    -> QueueItemStatus.Downloading

    "Preparando descarga",
    "Analizando enlace",
    "Analizando playlist",
    "Procesando contenido",
    "Preparando transmisión",
    "Reintentando descarga",
    "Uniendo archivos",
    "Empaquetando video",
    "Convirtiendo video",
    "Convirtiendo a GIF",
    "Convirtiendo audio",
    "Quitando segmentos",
    "Incrustando subtítulos",
    "Incrustando portada",
    "Guardando metadatos",
    "Ajustando archivo",
    "Guardando archivo",
    "Creando sticker",
    "Recortar sticker",
    -> QueueItemStatus.Processing

    else -> if (stage.isDeterminate) QueueItemStatus.Downloading else QueueItemStatus.Processing
}

/**
 * Pure FIFO selector returning the queued items eligible to start immediately
 * without exceeding [maxConcurrent] active downloads.
 */
internal fun selectNextFifoQueueItems(
    queue: List<DownloadQueueItem>,
    maxConcurrent: Int,
): List<DownloadQueueItem> {
    val limit = maxConcurrent.coerceAtLeast(1)
    val activeCount = queue.count {
        it.status.isActive && !it.isPlaylistExpansion && it.pendingStickerTrim == null
    }
    val available = (limit - activeCount).coerceAtLeast(0)
    if (available == 0) return emptyList()
    return queue
        .filter { it.status == QueueItemStatus.Queued && !it.isPlaylistExpansion }
        .sortedBy { it.enqueuedOrder }
        .take(available)
}

internal fun replacePlaylistExpansionInQueue(
    queue: List<DownloadQueueItem>,
    placeholderId: String,
    runId: Long,
    entries: List<io.github.leaandroo.downloadany.core.YtDlpConfigBuilder.PlaylistEntry>,
    allocateItemId: () -> String,
    allocateOrder: () -> Long,
): List<DownloadQueueItem>? {
    val idx = queue.indexOfFirst { it.id == placeholderId }
    if (idx < 0) return null
    val placeholder = queue[idx]
    if (placeholder.runId != runId || !placeholder.isPlaylistExpansion || !placeholder.status.isActive) {
        return null
    }
    if (entries.isEmpty()) return null

    val itemConfig = placeholder.config.copy(noPlaylist = true)
    val total = entries.size
    val expanded = entries.mapIndexed { entryIdx, entry ->
        DownloadQueueItem(
            id = allocateItemId(),
            runId = 1L,
            rawUrl = entry.url,
            normalizedUrl = entry.url,
            titleHint = entry.title,
            playlistPosition = if (total > 1) (entryIdx + 1) to total else null,
            isPlaylistExpansion = false,
            platform = DetectedPlatform.detect(entry.url),
            config = itemConfig,
            downloadYoutubePlaylist = false,
            asWhatsAppSticker = placeholder.asWhatsAppSticker,
            status = QueueItemStatus.Queued,
            stage = DownloadStage("En cola", "Esperando turno en la cola..."),
            enqueuedOrder = allocateOrder(),
        )
    }

    return buildList(queue.size - 1 + expanded.size) {
        addAll(queue.subList(0, idx))
        addAll(expanded)
        addAll(queue.subList(idx + 1, queue.size))
    }
}

internal fun clearFinishedQueueItemsFrom(queue: List<DownloadQueueItem>): List<DownloadQueueItem> =
    queue.filterNot { it.status.isClearable }

internal fun requeueItemAtFifoTail(
    queue: List<DownloadQueueItem>,
    itemId: String,
    nextOrder: Long,
): List<DownloadQueueItem> = queue.map { item ->
    if (item.id != itemId || (item.status != QueueItemStatus.Failed && item.status != QueueItemStatus.Cancelled)) {
        item
    } else {
        item.copy(
            runId = item.runId + 1L,
            status = QueueItemStatus.Queued,
            stage = DownloadStage("En cola", "Esperando turno en la cola..."),
            progressPercent = 0f,
            progressEtaSeconds = -1L,
            progressLine = "",
            playlistProgress = null,
            isStickerConversion = false,
            savedFiles = emptyList(),
            stickerCreated = false,
            pendingStickerTrim = null,
            message = "",
            errorLogSaved = false,
            logs = emptyList(),
            enqueuedOrder = nextOrder,
            processId = null,
        )
    }
}
