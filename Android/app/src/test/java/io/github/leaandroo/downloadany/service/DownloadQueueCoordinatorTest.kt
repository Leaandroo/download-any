package io.github.leaandroo.downloadany.service

import io.github.leaandroo.downloadany.core.DetectedPlatform
import io.github.leaandroo.downloadany.core.DownloadConfig
import io.github.leaandroo.downloadany.core.YtDlpConfigBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadQueueCoordinatorTest {

    private fun makeItem(
        id: String,
        order: Long,
        status: QueueItemStatus = QueueItemStatus.Queued,
        runId: Long = 1L,
    ) = DownloadQueueItem(
        id = id,
        runId = runId,
        rawUrl = "https://youtu.be/$id",
        normalizedUrl = "https://youtu.be/$id",
        platform = DetectedPlatform.YouTube,
        config = DownloadConfig(),
        downloadYoutubePlaylist = false,
        status = status,
        enqueuedOrder = order,
    )

    @Test
    fun fifoSelectionRespectsOrderAndConcurrencyLimit() {
        val queue = listOf(
            makeItem("a", order = 1L, status = QueueItemStatus.Downloading),
            makeItem("b", order = 2L, status = QueueItemStatus.Queued),
            makeItem("c", order = 3L, status = QueueItemStatus.Queued),
            makeItem("d", order = 4L, status = QueueItemStatus.Queued),
        )

        // Limit 1: already 1 active -> select none
        assertTrue(selectNextFifoQueueItems(queue, maxConcurrent = 1).isEmpty())

        // Limit 2: 1 active -> select only oldest queued ("b")
        assertEquals(
            listOf("b"),
            selectNextFifoQueueItems(queue, maxConcurrent = 2).map { it.id },
        )

        // Limit 3: 1 active -> select "b", "c" in FIFO order
        assertEquals(
            listOf("b", "c"),
            selectNextFifoQueueItems(queue, maxConcurrent = 3).map { it.id },
        )
    }

    @Test
    fun requeueMovesFailedOrCancelledItemToFifoTailWithIncrementedRunId() {
        val queue = listOf(
            makeItem("failed", order = 1L, status = QueueItemStatus.Failed, runId = 1L),
            makeItem("waiting", order = 2L, status = QueueItemStatus.Queued, runId = 1L),
        )

        val updated = requeueItemAtFifoTail(queue, itemId = "failed", nextOrder = 3L)
        val retried = updated.first { it.id == "failed" }
        assertEquals(QueueItemStatus.Queued, retried.status)
        assertEquals(2L, retried.runId)
        assertEquals(3L, retried.enqueuedOrder)

        // Waiting item (order 2) must run before retried item (order 3)
        assertEquals(
            listOf("waiting"),
            selectNextFifoQueueItems(updated, maxConcurrent = 1).map { it.id },
        )
    }

    @Test
    fun clearFinishedRemovesCompletedFailedAndCancelledButKeepsInFlight() {
        val queue = listOf(
            makeItem("running", order = 1L, status = QueueItemStatus.Downloading),
            makeItem("done", order = 2L, status = QueueItemStatus.Completed),
            makeItem("err", order = 3L, status = QueueItemStatus.Failed),
            makeItem("cancel", order = 4L, status = QueueItemStatus.Cancelled),
            makeItem("queued", order = 5L, status = QueueItemStatus.Queued),
        )

        val remaining = clearFinishedQueueItemsFrom(queue)
        assertEquals(listOf("running", "queued"), remaining.map { it.id })
    }

    @Test
    fun activeStatusClassifierMapsStagesAccurately() {
        assertEquals(
            QueueItemStatus.Downloading,
            classifyActiveQueueStatus(DownloadStage("Descargando video", "...", isDeterminate = true)),
        )
        assertEquals(
            QueueItemStatus.Downloading,
            classifyActiveQueueStatus(DownloadStage("Descargando GIF", "...", isDeterminate = false)),
        )
        assertEquals(
            QueueItemStatus.Processing,
            classifyActiveQueueStatus(DownloadStage("Analizando enlace", "...", isDeterminate = false)),
        )
        assertEquals(
            QueueItemStatus.Processing,
            classifyActiveQueueStatus(DownloadStage("Uniendo archivos", "...", isDeterminate = false)),
        )
        assertEquals(
            QueueItemStatus.Processing,
            classifyActiveQueueStatus(DownloadStage("Guardando archivo", "...", isDeterminate = false)),
        )
        assertEquals(
            QueueItemStatus.Processing,
            classifyActiveQueueStatus(DownloadStage("Creando sticker", "...", isDeterminate = false)),
        )
    }

    @Test
    fun playlistExpansionReplacesPlaceholderAndSchedulesInParallel() {
        assertTrue(
            YtDlpConfigBuilder.shouldExpandPlaylistUrl(
                "https://music.youtube.com/playlist?list=PLR2bJ4YrGOsQ",
                downloadYoutubePlaylist = false,
            ),
        )
        assertFalse(
            YtDlpConfigBuilder.shouldExpandPlaylistUrl(
                "https://www.youtube.com/watch?v=abc123&list=PL123",
                downloadYoutubePlaylist = false,
            ),
        )
        assertTrue(
            YtDlpConfigBuilder.shouldExpandPlaylistUrl(
                "https://www.youtube.com/watch?v=abc123&list=PL123",
                downloadYoutubePlaylist = true,
            ),
        )
        assertFalse(
            YtDlpConfigBuilder.shouldExpandPlaylistUrl(
                "https://www.youtube.com/watch?v=abc123",
                downloadYoutubePlaylist = true,
            ),
        )

        val parsed = YtDlpConfigBuilder.parseFlatPlaylistEntryJson(
            """{"_type":"url","id":"abc123XYZ_-","url":"https://www.youtube.com/watch?v=abc123XYZ_-","title":"Track \"One\"","playlist_title":"My Mix"}""",
            "https://music.youtube.com/playlist?list=PLR2bJ4YrGOsQ",
        )
        assertNotNull(parsed)
        assertEquals("https://music.youtube.com/watch?v=abc123XYZ_-", parsed!!.first.url)
        assertEquals("""Track "One"""", parsed.first.title)
        assertEquals("My Mix", parsed.second)

        assertNull(
            YtDlpConfigBuilder.parseFlatPlaylistEntryJson(
                """{"id":"del000","title":"[Deleted video]"}""",
                "https://www.youtube.com/playlist?list=PL123",
            ),
        )

        val placeholder = DownloadQueueItem(
            id = "pl-1",
            runId = 1L,
            rawUrl = "https://music.youtube.com/playlist?list=PL123",
            normalizedUrl = "https://music.youtube.com/playlist?list=PL123",
            isPlaylistExpansion = true,
            platform = DetectedPlatform.YouTube,
            config = DownloadConfig(noPlaylist = false),
            downloadYoutubePlaylist = true,
            status = QueueItemStatus.Processing,
            enqueuedOrder = 1L,
        )

        // Placeholder expansion does not block download concurrency slots
        assertTrue(selectNextFifoQueueItems(listOf(placeholder), maxConcurrent = 1).isEmpty())

        var seq = 1L
        var idNum = 0
        val expanded = replacePlaylistExpansionInQueue(
            queue = listOf(placeholder),
            placeholderId = "pl-1",
            runId = 1L,
            entries = listOf(
                YtDlpConfigBuilder.PlaylistEntry("https://music.youtube.com/watch?v=aaa", "Tema 1"),
                YtDlpConfigBuilder.PlaylistEntry("https://music.youtube.com/watch?v=bbb", "Tema 2"),
                YtDlpConfigBuilder.PlaylistEntry("https://music.youtube.com/watch?v=ccc", "Tema 3"),
            ),
            allocateItemId = { "item-${++idNum}" },
            allocateOrder = { ++seq },
        )
        assertNotNull(expanded)
        assertEquals(3, expanded!!.size)
        assertTrue(expanded.all { it.config.noPlaylist })
        assertEquals("Tema 1", expanded[0].displayTitle())
        assertEquals("Playlist · 1 de 3", expanded[0].effectivePlaylistBadge())

        // With maxConcurrent=2, first two playlist entries launch in parallel
        assertEquals(
            listOf("item-1", "item-2"),
            selectNextFifoQueueItems(expanded, maxConcurrent = 2).map { it.id },
        )
    }
}
