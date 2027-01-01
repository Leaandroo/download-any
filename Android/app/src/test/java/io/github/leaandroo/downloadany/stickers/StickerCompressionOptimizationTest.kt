package io.github.leaandroo.downloadany.stickers

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StickerCompressionOptimizationTest {

    @Test
    fun presetsLowerFpsBeforeShrinkingResolutionAndUseCompressionLevel6() {
        assertEquals(6, StickerConverter.WEBP_COMPRESSION_LEVEL)
        assertTrue(StickerConverter.presets.size >= 6)

        // First 3 tiers keep full 512px while stepping down FPS (24 -> 18 -> 15)
        val topThree = StickerConverter.presets.take(3)
        assertEquals(listOf(512, 512, 512), topThree.map { it.internalSize })
        assertEquals(listOf(24, 18, 15), topThree.map { it.fps })

        // Lower resolution tiers enable gentle denoise
        val smallTiers = StickerConverter.presets.filter { it.internalSize <= 320 }
        assertTrue(smallTiers.isNotEmpty())
        assertTrue(smallTiers.all { it.applySoftDenoise })
    }

    @Test
    fun binarySearchFastPathsMaxQualityInSingleProbe() = runBlocking {
        val probed = mutableListOf<Int>()
        val result = StickerConverter.searchBestQualityInTier(
            minQuality = 45,
            maxQuality = 78,
        ) { q ->
            probed.add(q)
            StickerConverter.QualityProbeOutcome.Fits("ok-$q")
        }

        assertEquals(78, result.bestQuality)
        assertEquals("ok-78", result.bestValue)
        assertEquals(listOf(78), probed)
        assertEquals(1, result.probesExecuted)
    }

    @Test
    fun binarySearchFastFailsWhenMinQualityStillOverflows() = runBlocking {
        val probed = mutableListOf<Int>()
        val result = StickerConverter.searchBestQualityInTier<String>(
            minQuality = 45,
            maxQuality = 78,
        ) { q ->
            probed.add(q)
            StickerConverter.QualityProbeOutcome.TooLarge(600_000L)
        }

        assertNull(result.bestQuality)
        assertNull(result.bestValue)
        assertEquals(listOf(78, 45), probed)
        assertEquals(2, result.probesExecuted)
    }

    @Test
    fun binarySearchFindsHighestFittingQualityWithinProbeBudget() = runBlocking {
        // Suppose any quality <= 63 fits under 490 KB, and > 63 overflows.
        val probed = mutableListOf<Int>()
        val result = StickerConverter.searchBestQualityInTier(
            minQuality = 45,
            maxQuality = 78,
            maxProbes = 5,
            minStep = 3,
        ) { q ->
            probed.add(q)
            if (q <= 63) {
                StickerConverter.QualityProbeOutcome.Fits("best-$q")
            } else {
                StickerConverter.QualityProbeOutcome.TooLarge(520_000L)
            }
        }

        assertTrue("Expected quality near 63, got ${result.bestQuality}", result.bestQuality in 60..63)
        assertEquals("best-${result.bestQuality}", result.bestValue)
        assertTrue(result.probesExecuted <= 5)
        assertEquals(78, probed[0])
        assertEquals(45, probed[1])
    }

    @Test
    fun videoFilterUsesYuv420pForSquareOpaqueAndRgbaWithPadForNonSquareOrAlpha() {
        val squareOpaque = StickerConverter.buildStickerVideoFilter(
            internalSize = 512,
            fps = 24,
            isSquareOpaque = true,
            hasAlphaSource = false,
            applySoftDenoise = false,
        )
        assertTrue(squareOpaque.startsWith("format=yuv420p,"))
        assertFalse(squareOpaque.contains("format=rgba"))
        assertFalse(squareOpaque.contains("pad=512:512"))
        assertTrue(squareOpaque.contains("flags=lanczos"))
        assertTrue(squareOpaque.endsWith(",fps=24"))

        val squareOpaqueDenoise = StickerConverter.buildStickerVideoFilter(
            internalSize = 256,
            fps = 12,
            isSquareOpaque = true,
            hasAlphaSource = false,
            applySoftDenoise = true,
        )
        assertTrue(squareOpaqueDenoise.contains("hqdn3d=1.5:1.5:3:3"))
        assertTrue(squareOpaqueDenoise.contains("scale=256:256:flags=lanczos"))
        assertFalse(squareOpaqueDenoise.contains("format=rgba"))

        val nonSquareOpaque = StickerConverter.buildStickerVideoFilter(
            internalSize = 320,
            fps = 15,
            isSquareOpaque = false,
            hasAlphaSource = false,
            applySoftDenoise = true,
        )
        assertTrue(nonSquareOpaque.contains("hqdn3d=1.5:1.5:3:3"))
        assertTrue(nonSquareOpaque.contains("format=rgba,pad=512:512:(ow-iw)/2:(oh-ih)/2:color=0x00000000"))
        assertTrue(nonSquareOpaque.indexOf("hqdn3d") < nonSquareOpaque.indexOf("format=rgba"))

        val alphaGif = StickerConverter.buildStickerVideoFilter(
            internalSize = 256,
            fps = 12,
            isSquareOpaque = false,
            hasAlphaSource = true,
            applySoftDenoise = true,
        )
        assertTrue(alphaGif.startsWith("format=rgba,"))
        assertFalse("hqdn3d must not strip alpha from alpha sources", alphaGif.contains("hqdn3d"))
        assertTrue(alphaGif.contains("pad=512:512"))
    }

    @Test
    fun speedUpFactorSetptsAndAtempoChainWorkForLongClips() {
        assertEquals(1.0f, StickerConverter.computeSpeedUpFactor(8.0f), 0.001f)
        assertEquals(1.0f, StickerConverter.computeSpeedUpFactor(9.8f), 0.001f)

        val factor15 = StickerConverter.computeSpeedUpFactor(14.7f, 9.8f)
        assertEquals(1.5f, factor15, 0.001f)
        assertEquals("atempo=1.5000", StickerConverter.buildAtempoFilterChain(factor15))

        // > 2.0x chains atempo=2.0 stages so FFmpeg accepts it
        val factor30 = StickerConverter.computeSpeedUpFactor(29.4f, 9.8f)
        assertEquals(3.0f, factor30, 0.001f)
        assertEquals("atempo=2.0,atempo=1.5000", StickerConverter.buildAtempoFilterChain(factor30))

        // Capped at MAX_SPEED_UP_FACTOR (4.0x)
        assertEquals(4.0f, StickerConverter.computeSpeedUpFactor(90f, 9.8f), 0.001f)
        assertEquals("atempo=2.0,atempo=2.0000", StickerConverter.buildAtempoFilterChain(4.0f))

        // Filter includes setpts when speedFactor > 1.01
        val spedUpFilter = StickerConverter.buildStickerVideoFilter(
            internalSize = 512,
            fps = 18,
            isSquareOpaque = true,
            hasAlphaSource = false,
            speedFactor = 1.5f,
        )
        assertTrue(spedUpFilter.contains("setpts=PTS/1.5000"))

        // Built FFmpeg video args include -compression_level 6 and input/output durations
        val args = StickerConverter.buildStickerVideoArgs(
            ffmpegPath = "/bin/ffmpeg",
            inputPath = "/tmp/in.mp4",
            outputPath = "/tmp/out.webp",
            startArg = "2.00",
            inputDurationArg = "14.70",
            outputDurationArg = "9.80",
            maxFrames = 176,
            videoFilter = spedUpFilter,
            quality = 62,
        )
        val compIdx = args.indexOf("-compression_level")
        assertTrue(compIdx >= 0 && args[compIdx + 1] == "6")
        val qIdx = args.indexOf("-q:v")
        assertTrue(qIdx >= 0 && args[qIdx + 1] == "62")
        assertTrue(args.indexOf("-t") < args.indexOf("-i"))

        // Built FFmpeg audio args include -af atempo=...
        val audioArgs = StickerConverter.buildStickerAudioArgs(
            ffmpegPath = "/bin/ffmpeg",
            inputPath = "/tmp/in.mp4",
            outputPath = "/tmp/out.opus",
            startArg = "2.00",
            inputDurationArg = "14.70",
            outputDurationArg = "9.80",
            atempoFilter = "atempo=1.5000",
        )
        val afIdx = audioArgs.indexOf("-af")
        assertTrue(afIdx >= 0 && audioArgs[afIdx + 1] == "atempo=1.5000")
    }

    @Test
    fun detectsSquareOpaqueVideosSafely() {
        assertTrue(StickerConverter.isSquareOpaqueVideo(720, 720, "video/mp4", "src.media"))
        assertFalse(StickerConverter.isSquareOpaqueVideo(1280, 720, "video/mp4", "src.media"))
        assertFalse(StickerConverter.isSquareOpaqueVideo(512, 512, "image/gif", "anim.gif"))
        assertFalse(StickerConverter.isSquareOpaqueVideo(512, 512, "video/webm", "clip.webm"))
        assertTrue(StickerConverter.isSquareOpaqueVideo(512, 512, null, "clip.mp4"))
        assertFalse(StickerConverter.isSquareOpaqueVideo(512, 512, null, "unknown.media"))
    }
}
