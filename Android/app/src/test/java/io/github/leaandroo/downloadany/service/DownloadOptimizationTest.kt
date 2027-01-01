package io.github.leaandroo.downloadany.service

import io.github.leaandroo.downloadany.core.DetectedPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DownloadOptimizationTest {

    @Test
    fun stageProfilerMeasuresEachPhaseDeterministically() {
        var now = 1_000L
        val profiler = DownloadStageProfiler(clockMs = { now })

        now = 1_150L
        profiler.enter(DownloadPhase.Metadata)
        now = 1_650L
        profiler.enter(DownloadPhase.Download)
        now = 3_650L
        profiler.enter(DownloadPhase.PostProcess)
        now = 4_150L
        profiler.enter(DownloadPhase.Save)
        now = 4_350L
        profiler.finish()

        assertEquals(150L, profiler.durationMs(DownloadPhase.Startup))
        assertEquals(500L, profiler.durationMs(DownloadPhase.Metadata))
        assertEquals(2_000L, profiler.durationMs(DownloadPhase.Download))
        assertEquals(500L, profiler.durationMs(DownloadPhase.PostProcess))
        assertEquals(200L, profiler.durationMs(DownloadPhase.Save))

        val summary = profiler.formatSummary()
        assertTrue(summary.contains("Perfil de descarga:"))
        assertTrue(summary.contains("inicio 0.2s"))
        assertTrue(summary.contains("metadatos 0.5s"))
        assertTrue(summary.contains("descarga 2.0s"))
        assertTrue(summary.contains("FFmpeg 0.5s"))
        assertTrue(summary.contains("guardado 0.2s"))
    }

    @Test
    fun failFastStopsRetriesOnDefinitiveErrors() {
        assertTrue(isDefinitiveDownloadError("error: [youtube] xyz: video unavailable"))
        assertTrue(isDefinitiveDownloadError("error: sign in to confirm your age"))
        assertTrue(isDefinitiveDownloadError("oserror: [errno 28] no space left on device"))
        assertFalse(isDefinitiveDownloadError("error: unable to download video data: http error 403: forbidden"))

        assertFalse(
            shouldRetryYouTube403(
                platform = DetectedPlatform.YouTube,
                combinedLower = "http error 403: forbidden\nerror: video unavailable",
            ),
        )
        assertTrue(
            shouldRetryYouTube403(
                platform = DetectedPlatform.YouTube,
                combinedLower = "error: http error 403: forbidden",
            ),
        )
        assertNull(
            shouldRetryTwitterMediaIndex(
                platform = DetectedPlatform.Twitter,
                normalizedUrl = "https://x.com/user/status/12345/video/2",
                combinedLower = "media #2 is not a video\nerror: private video",
            ),
        )
        assertNotNull(
            shouldRetryTwitterMediaIndex(
                platform = DetectedPlatform.Twitter,
                normalizedUrl = "https://x.com/user/status/12345/video/2",
                combinedLower = "error: media #2 is not a video",
            ),
        )
    }

    @Test
    fun clearPartialRetryArtifactsDeletesOnlyTemporaryPartFiles() {
        val dir = Files.createTempDirectory("download-any-partials-test").toFile()
        try {
            File(dir, "video.mp4.part").writeText("part")
            File(dir, "video.mp4.part-Frag2").writeText("frag")
            File(dir, "video.mp4.ytdl").writeText("meta")
            File(dir, "video.temp.mp4").writeText("tmp")
            val finished = File(dir, "completed.mp4").apply { writeText("done") }

            val removed = clearPartialRetryArtifacts(dir)
            assertEquals(4, removed)
            assertTrue(finished.isFile)
            assertFalse(File(dir, "video.mp4.part").exists())
            assertFalse(File(dir, "video.temp.mp4").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun progressThrottleDropsHighFrequencyTicksButAlwaysEmitsCompletionAndIntervalTicks() {
        val throttle = DownloadEngine.ProgressUpdateThrottle(minIntervalMs = 80L)
        assertTrue(throttle.shouldEmit(percent = 1.0f, nowMs = 1_000L))
        assertFalse(throttle.shouldEmit(percent = 1.1f, nowMs = 1_020L))
        assertFalse(throttle.shouldEmit(percent = 1.3f, nowMs = 1_050L))
        assertTrue(throttle.shouldEmit(percent = 1.4f, nowMs = 1_080L))
        // Completion (100%) always emits immediately even inside interval
        assertTrue(throttle.shouldEmit(percent = 100.0f, nowMs = 1_090L))
    }
}
