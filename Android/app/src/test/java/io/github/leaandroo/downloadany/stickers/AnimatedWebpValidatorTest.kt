package io.github.leaandroo.downloadany.stickers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class AnimatedWebpValidatorTest {

    // -------------------------------------------------------------------------
    // Valid animated WebP cases
    // -------------------------------------------------------------------------

    @Test
    fun acceptsValidTwoFrameAnimatedWebpOf1000Ms() {
        val bytes = buildAnimatedWebp(
            width = 512,
            height = 512,
            frameDurationsMs = listOf(500, 500),
        )

        val result = AnimatedWebpValidator.validate(bytes)
        assertTrue("Expected Valid, got $result", result is AnimatedWebpValidationResult.Valid)
        val info = (result as AnimatedWebpValidationResult.Valid).info
        assertEquals(512, info.width)
        assertEquals(512, info.height)
        assertEquals(2, info.frameCount)
        assertEquals(1_000L, info.totalDurationMs)
        assertEquals(bytes.size.toLong(), info.fileSizeBytes)
    }

    @Test
    fun acceptsExactBoundaryDuration10000MsAnd1Ms() {
        val exact10s = buildAnimatedWebp(
            width = 512,
            height = 512,
            frameDurationsMs = List(200) { 50 },
        )
        val res10s = AnimatedWebpValidator.validate(exact10s)
        assertTrue("Expected Valid for exact 10,000 ms, got $res10s", res10s is AnimatedWebpValidationResult.Valid)
        val info10s = (res10s as AnimatedWebpValidationResult.Valid).info
        assertEquals(200, info10s.frameCount)
        assertEquals(10_000L, info10s.totalDurationMs)

        val exact1ms = buildAnimatedWebp(
            width = 512,
            height = 512,
            frameDurationsMs = listOf(0, 1),
        )
        val res1ms = AnimatedWebpValidator.validate(exact1ms)
        assertTrue("Expected Valid for exact 1 ms across 2 frames, got $res1ms", res1ms is AnimatedWebpValidationResult.Valid)
        val info1ms = (res1ms as AnimatedWebpValidationResult.Valid).info
        assertEquals(2, info1ms.frameCount)
        assertEquals(1L, info1ms.totalDurationMs)
    }

    @Test
    fun acceptsChunksWithOddPayloadSizesAndRiffPaddingBytes() {
        // Insert an odd-sized EXIF chunk (5 bytes + 1 padding byte) and odd-sized ANMF payloads
        // (16-byte header + 5 bytes data = 21 bytes + 1 padding byte) to verify RIFF alignment.
        val bytes = buildRiffWebp(
            listOf(
                vp8xChunk(width = 512, height = 512, flags = AnimatedWebpValidator.VP8X_ANIMATION_FLAG),
                rawChunk("EXIF", byteArrayOf(1, 2, 3, 4, 5)),
                animChunk(),
                anmfChunk(durationMs = 450, frameData = byteArrayOf(11, 22, 33, 44, 55)),
                rawChunk("XMP ", byteArrayOf(65, 66, 67)),
                anmfChunk(durationMs = 550, frameData = byteArrayOf(99, 88, 77)),
            ),
        )

        val result = AnimatedWebpValidator.validate(bytes)
        assertTrue("Expected Valid with odd-length RIFF chunks, got $result", result is AnimatedWebpValidationResult.Valid)
        val info = (result as AnimatedWebpValidationResult.Valid).info
        assertEquals(512, info.width)
        assertEquals(512, info.height)
        assertEquals(2, info.frameCount)
        assertEquals(1_000L, info.totalDurationMs)
    }

    @Test
    fun acceptsExact500KbAnimatedWebpAndFileValidation() {
        val tempDir = Files.createTempDirectory("download-any-webp-valid").toFile()
        try {
            // Overhead: RIFF(12) + VP8X(18) + ANIM(14) + 2 * (ANMF header 8+16 = 24) = 92 bytes
            val targetSize = AnimatedWebpValidator.WHATSAPP_MAX_FILE_BYTES.toInt() // 512_000 bytes
            val baseOverhead = 12 + 18 + 14 + 24 + 24
            val remaining = targetSize - baseOverhead
            val frame1Payload = ByteArray(remaining / 2) { 0x42 }
            val frame2Payload = ByteArray(remaining - frame1Payload.size) { 0x24 }

            val bytes = buildRiffWebp(
                listOf(
                    vp8xChunk(width = 512, height = 512, flags = AnimatedWebpValidator.VP8X_ANIMATION_FLAG),
                    animChunk(),
                    anmfChunk(durationMs = 500, frameData = frame1Payload),
                    anmfChunk(durationMs = 500, frameData = frame2Payload),
                ),
            )
            assertEquals(targetSize, bytes.size)

            val file = File(tempDir, "exact_500kb.webp").apply { writeBytes(bytes) }
            val result = AnimatedWebpValidator.validate(file)
            assertTrue("Expected Valid at exact 500 KB, got $result", result is AnimatedWebpValidationResult.Valid)
            assertEquals(targetSize.toLong(), (result as AnimatedWebpValidationResult.Valid).info.fileSizeBytes)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Static / non-animated WebP rejections
    // -------------------------------------------------------------------------

    @Test
    fun rejectsStaticLossyVp8AndLosslessVp8lWebp() {
        val staticVp8 = buildStaticVp8Webp(width = 512, height = 512)
        val resVp8 = AnimatedWebpValidator.validate(staticVp8)
        assertTrue(resVp8 is AnimatedWebpValidationResult.Invalid)
        assertEquals(
            AnimatedWebpRejectionReason.NOT_ANIMATED,
            (resVp8 as AnimatedWebpValidationResult.Invalid).reason,
        )

        val staticVp8l = buildStaticVp8lWebp(width = 512, height = 512, hasAlpha = true)
        val resVp8l = AnimatedWebpValidator.validate(staticVp8l)
        assertTrue(resVp8l is AnimatedWebpValidationResult.Invalid)
        assertEquals(
            AnimatedWebpRejectionReason.NOT_ANIMATED,
            (resVp8l as AnimatedWebpValidationResult.Invalid).reason,
        )
    }

    @Test
    fun rejectsVp8xWithoutAnimationFlagOrWithoutAnimChunkOrWithSingleFrame() {
        // VP8X present with 512x512, alpha flag only (no animation bit 0x02)
        val noAnimFlag = buildRiffWebp(
            listOf(
                vp8xChunk(width = 512, height = 512, flags = AnimatedWebpValidator.VP8X_ALPHA_FLAG),
                animChunk(),
                anmfChunk(durationMs = 500),
                anmfChunk(durationMs = 500),
            ),
        )
        val resNoFlag = AnimatedWebpValidator.validate(noAnimFlag)
        assertTrue(resNoFlag is AnimatedWebpValidationResult.Invalid)
        assertEquals(
            AnimatedWebpRejectionReason.NOT_ANIMATED,
            (resNoFlag as AnimatedWebpValidationResult.Invalid).reason,
        )

        // VP8X animation flag set, 2 ANMF frames, but no ANIM chunk
        val missingAnim = buildRiffWebp(
            listOf(
                vp8xChunk(width = 512, height = 512, flags = AnimatedWebpValidator.VP8X_ANIMATION_FLAG),
                anmfChunk(durationMs = 500),
                anmfChunk(durationMs = 500),
            ),
        )
        val resMissingAnim = AnimatedWebpValidator.validate(missingAnim)
        assertTrue(resMissingAnim is AnimatedWebpValidationResult.Invalid)
        assertEquals(
            AnimatedWebpRejectionReason.MISSING_ANIM_CHUNK,
            (resMissingAnim as AnimatedWebpValidationResult.Invalid).reason,
        )

        // Single ANMF frame
        val singleFrame = buildAnimatedWebp(
            width = 512,
            height = 512,
            frameDurationsMs = listOf(1_000),
        )
        val resSingle = AnimatedWebpValidator.validate(singleFrame)
        assertTrue(resSingle is AnimatedWebpValidationResult.Invalid)
        val invalidSingle = resSingle as AnimatedWebpValidationResult.Invalid
        assertEquals(AnimatedWebpRejectionReason.TOO_FEW_FRAMES, invalidSingle.reason)
        assertEquals(1, invalidSingle.frameCount)

        // Zero ANMF frames
        val zeroFrames = buildAnimatedWebp(
            width = 512,
            height = 512,
            frameDurationsMs = emptyList(),
        )
        val resZero = AnimatedWebpValidator.validate(zeroFrames)
        assertTrue(resZero is AnimatedWebpValidationResult.Invalid)
        assertEquals(
            AnimatedWebpRejectionReason.TOO_FEW_FRAMES,
            (resZero as AnimatedWebpValidationResult.Invalid).reason,
        )
    }

    // -------------------------------------------------------------------------
    // Duration, dimension, and file size rejections
    // -------------------------------------------------------------------------

    @Test
    fun rejectsDurationExceeding10000MsIncluding241FramesAt24Fps() {
        // 241 frames * 42 ms = 10,122 ms
        val frames241x42 = buildAnimatedWebp(
            width = 512,
            height = 512,
            frameDurationsMs = List(241) { 42 },
        )
        val res42 = AnimatedWebpValidator.validate(frames241x42)
        assertTrue(res42 is AnimatedWebpValidationResult.Invalid)
        val inv42 = res42 as AnimatedWebpValidationResult.Invalid
        assertEquals(AnimatedWebpRejectionReason.INVALID_DURATION, inv42.reason)
        assertEquals(241, inv42.frameCount)
        assertEquals(10_122L, inv42.totalDurationMs)

        // 241 frames totaling 10,041 ms (typical 24 fps -t 10.00 rounding overshoot: 160*42 + 81*41 = 10,041 ms)
        val frames10041 = buildAnimatedWebp(
            width = 512,
            height = 512,
            frameDurationsMs = List(160) { 42 } + List(81) { 41 },
        )
        val res10041 = AnimatedWebpValidator.validate(frames10041)
        assertTrue(res10041 is AnimatedWebpValidationResult.Invalid)
        val inv10041 = res10041 as AnimatedWebpValidationResult.Invalid
        assertEquals(AnimatedWebpRejectionReason.INVALID_DURATION, inv10041.reason)
        assertEquals(241, inv10041.frameCount)
        assertEquals(10_041L, inv10041.totalDurationMs)

        // Boundary + 1 ms (10,001 ms)
        val overByOneMs = buildAnimatedWebp(
            width = 512,
            height = 512,
            frameDurationsMs = listOf(5_000, 5_001),
        )
        val resOver1 = AnimatedWebpValidator.validate(overByOneMs)
        assertTrue(resOver1 is AnimatedWebpValidationResult.Invalid)
        assertEquals(
            AnimatedWebpRejectionReason.INVALID_DURATION,
            (resOver1 as AnimatedWebpValidationResult.Invalid).reason,
        )
    }

    @Test
    fun rejectsZeroTotalDuration() {
        val zeroDur = buildAnimatedWebp(
            width = 512,
            height = 512,
            frameDurationsMs = listOf(0, 0),
        )
        val result = AnimatedWebpValidator.validate(zeroDur)
        assertTrue(result is AnimatedWebpValidationResult.Invalid)
        val invalid = result as AnimatedWebpValidationResult.Invalid
        assertEquals(AnimatedWebpRejectionReason.INVALID_DURATION, invalid.reason)
        assertEquals(0L, invalid.totalDurationMs)
    }

    @Test
    fun rejectsDimensionsOtherThan512x512() {
        val wrongSizes = listOf(
            256 to 256,
            512 to 511,
            511 to 512,
            512 to 513,
            1024 to 1024,
        )
        for ((w, h) in wrongSizes) {
            val bytes = buildAnimatedWebp(width = w, height = h, frameDurationsMs = listOf(500, 500))
            val result = AnimatedWebpValidator.validate(bytes)
            assertTrue("Expected Invalid for ${w}x$h", result is AnimatedWebpValidationResult.Invalid)
            val invalid = result as AnimatedWebpValidationResult.Invalid
            assertEquals("Wrong reason for ${w}x$h", AnimatedWebpRejectionReason.INVALID_DIMENSIONS, invalid.reason)
            assertEquals(w, invalid.width)
            assertEquals(h, invalid.height)
        }
    }

    @Test
    fun rejectsFileExceeding500KbLimitInMemoryAndOnDisk() {
        val tempDir = Files.createTempDirectory("download-any-webp-oversize").toFile()
        try {
            val overLimitBytes = ByteArray(AnimatedWebpValidator.WHATSAPP_MAX_FILE_BYTES.toInt() + 1)
            val memRes = AnimatedWebpValidator.validate(overLimitBytes)
            assertTrue(memRes is AnimatedWebpValidationResult.Invalid)
            assertEquals(
                AnimatedWebpRejectionReason.FILE_TOO_LARGE,
                (memRes as AnimatedWebpValidationResult.Invalid).reason,
            )

            val file = File(tempDir, "too_large.webp").apply { writeBytes(overLimitBytes) }
            val fileRes = AnimatedWebpValidator.validate(file)
            assertTrue(fileRes is AnimatedWebpValidationResult.Invalid)
            assertEquals(
                AnimatedWebpRejectionReason.FILE_TOO_LARGE,
                (fileRes as AnimatedWebpValidationResult.Invalid).reason,
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Empty, truncated, corrupt, and non-WEBP safety tests (never throws)
    // -------------------------------------------------------------------------

    @Test
    fun safelyRejectsEmptyMissingNonWebpTruncatedAndCorruptInputsWithoutThrowing() {
        val tempDir = Files.createTempDirectory("download-any-webp-corrupt").toFile()
        try {
            // Missing file
            val missingRes = AnimatedWebpValidator.validate(File(tempDir, "does_not_exist.webp"))
            assertTrue(missingRes is AnimatedWebpValidationResult.Invalid)
            assertEquals(
                AnimatedWebpRejectionReason.FILE_MISSING_OR_EMPTY,
                (missingRes as AnimatedWebpValidationResult.Invalid).reason,
            )

            // Empty file & empty array
            val emptyFile = File(tempDir, "empty.webp").apply { writeBytes(ByteArray(0)) }
            assertEquals(
                AnimatedWebpRejectionReason.FILE_MISSING_OR_EMPTY,
                (AnimatedWebpValidator.validate(emptyFile) as AnimatedWebpValidationResult.Invalid).reason,
            )
            assertEquals(
                AnimatedWebpRejectionReason.FILE_MISSING_OR_EMPTY,
                (AnimatedWebpValidator.validate(ByteArray(0)) as AnimatedWebpValidationResult.Invalid).reason,
            )

            // Too short & non-WEBP headers (PNG, plain text, RIFF/WAVE)
            val badHeaders = listOf(
                byteArrayOf(0x52, 0x49, 0x46, 0x46),
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0),
                "Not a WebP file at all!".toByteArray(Charsets.UTF_8),
                "RIFF\u0010\u0000\u0000\u0000WAVEfmt ".toByteArray(Charsets.ISO_8859_1),
            )
            for (bad in badHeaders) {
                val res = AnimatedWebpValidator.validate(bad)
                assertTrue("Expected Invalid for non-WEBP", res is AnimatedWebpValidationResult.Invalid)
                assertEquals(
                    AnimatedWebpRejectionReason.INVALID_HEADER,
                    (res as AnimatedWebpValidationResult.Invalid).reason,
                )
            }

            // Truncated RIFF container (declares 100 bytes, only 16 present)
            val truncatedRiff = ByteArrayOutputStream().apply {
                writeAscii("RIFF")
                writeUInt32LE(100L)
                writeAscii("WEBP")
                write(byteArrayOf(1, 2, 3, 4))
            }.toByteArray()
            assertEquals(
                AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                (AnimatedWebpValidator.validate(truncatedRiff) as AnimatedWebpValidationResult.Invalid).reason,
            )

            // RIFF size smaller than 4 ("WEBP")
            val tinyRiffSize = ByteArrayOutputStream().apply {
                writeAscii("RIFF")
                writeUInt32LE(2L)
                writeAscii("WEBP")
            }.toByteArray()
            assertEquals(
                AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                (AnimatedWebpValidator.validate(tinyRiffSize) as AnimatedWebpValidationResult.Invalid).reason,
            )

            // Malicious uint32 max chunk size (0xFFFF_FFFF) — must not overflow or loop forever
            val overflowChunk = ByteArrayOutputStream().apply {
                writeAscii("RIFF")
                writeUInt32LE(20L)
                writeAscii("WEBP")
                writeAscii("VP8X")
                writeUInt32LE(0xFFFF_FFFFL)
                write(ByteArray(8))
            }.toByteArray()
            assertEquals(
                AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                (AnimatedWebpValidator.validate(overflowChunk) as AnimatedWebpValidationResult.Invalid).reason,
            )

            // Odd-length chunk missing its trailing RIFF padding byte
            val missingPadByte = ByteArrayOutputStream().apply {
                writeAscii("RIFF")
                writeUInt32LE(4L + 8L + 3L) // declares 3-byte odd payload without 1-byte pad
                writeAscii("WEBP")
                writeAscii("JUNK")
                writeUInt32LE(3L)
                write(byteArrayOf(1, 2, 3))
            }.toByteArray()
            assertEquals(
                AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                (AnimatedWebpValidator.validate(missingPadByte) as AnimatedWebpValidationResult.Invalid).reason,
            )

            // Truncated ANMF chunk (< 16 bytes)
            val truncatedAnmf = buildRiffWebp(
                listOf(
                    vp8xChunk(width = 512, height = 512, flags = AnimatedWebpValidator.VP8X_ANIMATION_FLAG),
                    animChunk(),
                    rawChunk("ANMF", ByteArray(10)),
                ),
            )
            assertEquals(
                AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                (AnimatedWebpValidator.validate(truncatedAnmf) as AnimatedWebpValidationResult.Invalid).reason,
            )

            // Truncated VP8X chunk (size != 10)
            val badVp8xSize = buildRiffWebp(
                listOf(
                    rawChunk("VP8X", ByteArray(8)),
                    animChunk(),
                    anmfChunk(500),
                    anmfChunk(500),
                ),
            )
            assertEquals(
                AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                (AnimatedWebpValidator.validate(badVp8xSize) as AnimatedWebpValidationResult.Invalid).reason,
            )

            // Truncated ANIM chunk (size != 6)
            val badAnimSize = buildRiffWebp(
                listOf(
                    vp8xChunk(width = 512, height = 512, flags = AnimatedWebpValidator.VP8X_ANIMATION_FLAG),
                    rawChunk("ANIM", ByteArray(4)),
                    anmfChunk(500),
                    anmfChunk(500),
                ),
            )
            assertEquals(
                AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                (AnimatedWebpValidator.validate(badAnimSize) as AnimatedWebpValidationResult.Invalid).reason,
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Single-frame promotion (static images / 1-frame GIFs -> valid animated WebP)
    // -------------------------------------------------------------------------

    @Test
    fun promotesStaticVp8Vp8lExtendedAndSingleFrameAnmfToValidAnimatedWebp() {
        val tempDir = Files.createTempDirectory("download-any-webp-promote").toFile()
        try {
            // 1. Simple static VP8 512x512
            val vp8File = File(tempDir, "static_vp8.webp").apply {
                writeBytes(buildStaticVp8Webp(width = 512, height = 512))
            }
            val vp8Eval = StickerConverter.validateOrPromoteStickerWebp(vp8File)
            assertTrue("Expected Valid after promotion, got $vp8Eval", vp8Eval is StickerConverter.StickerWebpEvaluation.Valid)
            val vp8Info = (vp8Eval as StickerConverter.StickerWebpEvaluation.Valid).info
            assertEquals(512, vp8Info.width)
            assertEquals(512, vp8Info.height)
            assertEquals(2, vp8Info.frameCount)
            assertEquals(1_000L, vp8Info.totalDurationMs)
            assertTrue(AnimatedWebpValidator.validate(vp8File) is AnimatedWebpValidationResult.Valid)

            // 2. Simple static VP8L 512x512 with alpha
            val vp8lFile = File(tempDir, "static_vp8l.webp").apply {
                writeBytes(buildStaticVp8lWebp(width = 512, height = 512, hasAlpha = true))
            }
            val vp8lEval = StickerConverter.validateOrPromoteStickerWebp(vp8lFile)
            assertTrue("Expected Valid after VP8L promotion, got $vp8lEval", vp8lEval is StickerConverter.StickerWebpEvaluation.Valid)
            val vp8lRecheck = AnimatedWebpValidator.validate(vp8lFile)
            assertTrue(vp8lRecheck is AnimatedWebpValidationResult.Valid)
            assertEquals(2, (vp8lRecheck as AnimatedWebpValidationResult.Valid).info.frameCount)

            // 3. Extended VP8X + ALPH + VP8 static 512x512
            val extendedStatic = buildRiffWebp(
                listOf(
                    vp8xChunk(width = 512, height = 512, flags = AnimatedWebpValidator.VP8X_ALPHA_FLAG),
                    rawChunk("ALPH", byteArrayOf(0x00, 0xFF.toByte(), 0x80.toByte())),
                    rawChunk("VP8 ", buildVp8KeyframePayload(512, 512)),
                ),
            )
            val extFile = File(tempDir, "extended_static.webp").apply { writeBytes(extendedStatic) }
            val extEval = StickerConverter.validateOrPromoteStickerWebp(extFile)
            assertTrue("Expected Valid after extended static promotion, got $extEval", extEval is StickerConverter.StickerWebpEvaluation.Valid)
            assertTrue(AnimatedWebpValidator.validate(extFile) is AnimatedWebpValidationResult.Valid)

            // 4. Single-frame ANMF (800 ms) -> splits into 2 frames (400 + 400 = 800 ms)
            val singleAnmf = buildAnimatedWebp(
                width = 512,
                height = 512,
                frameDurationsMs = listOf(800),
            )
            val singleAnmfFile = File(tempDir, "single_anmf.webp").apply { writeBytes(singleAnmf) }
            val singleEval = StickerConverter.validateOrPromoteStickerWebp(singleAnmfFile)
            assertTrue("Expected Valid after single-ANMF promotion, got $singleEval", singleEval is StickerConverter.StickerWebpEvaluation.Valid)
            val singleInfo = (singleEval as StickerConverter.StickerWebpEvaluation.Valid).info
            assertEquals(2, singleInfo.frameCount)
            assertEquals(800L, singleInfo.totalDurationMs)

            // 5. Wrong-dimension static WebP must be rejected, never promoted
            val wrongDimFile = File(tempDir, "wrong_dim_static.webp").apply {
                writeBytes(buildStaticVp8Webp(width = 256, height = 256))
            }
            val wrongDimEval = StickerConverter.validateOrPromoteStickerWebp(wrongDimFile)
            assertTrue("Expected Rejected for 256x256 static WebP, got $wrongDimEval", wrongDimEval is StickerConverter.StickerWebpEvaluation.Rejected)

            // 6. Single-frame static WebP whose 2-frame expansion exceeds MAX_WEBP_BYTES returns TooLarge
            val hugeStaticFrame = buildRiffWebp(
                listOf(
                    rawChunk("VP8 ", buildVp8KeyframePayload(512, 512, extraPaddingBytes = 300_000)),
                ),
            )
            val hugeFile = File(tempDir, "huge_static.webp").apply { writeBytes(hugeStaticFrame) }
            val hugeEval = StickerConverter.validateOrPromoteStickerWebp(hugeFile, maxBytes = StickerConverter.MAX_WEBP_BYTES)
            assertTrue("Expected TooLarge when 2-frame promotion exceeds cap, got $hugeEval", hugeEval is StickerConverter.StickerWebpEvaluation.TooLarge)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Duration & -frames:v cap helpers for all StickerConverter presets
    // -------------------------------------------------------------------------

    @Test
    fun durationAndFrameCapHelpersNeverExceed10000MsOrDropBelow2FramesAcrossAllPresets() {
        val requestedDurations = listOf(
            -5f,
            0f,
            0.1f,
            0.5f,
            1f,
            3.5f,
            6f,
            8f,
            9.8f,
            10f,
            15f,
            Float.NaN,
            Float.POSITIVE_INFINITY,
        )

        for (preset in StickerConverter.presets) {
            val worstFrameMs = StickerConverter.maxFrameDurationMsForFps(preset.fps)
            assertTrue("Worst-case frame duration must be positive", worstFrameMs > 0L)

            for (requested in requestedDurations) {
                val effectiveDur = StickerConverter.computeEffectiveDurationSeconds(
                    requestedDurationSeconds = requested,
                    presetMaxDurationSeconds = preset.maxDurationSec,
                )
                assertTrue(
                    "effectiveDur=$effectiveDur must be <= MAX_EFFECTIVE_DURATION_SECONDS",
                    effectiveDur <= StickerConverter.MAX_EFFECTIVE_DURATION_SECONDS,
                )
                assertTrue(
                    "effectiveDur=$effectiveDur must be <= preset.maxDurationSec=${preset.maxDurationSec}",
                    effectiveDur <= preset.maxDurationSec.toFloat(),
                )

                val maxFrames = StickerConverter.computeMaxVideoFrames(
                    effectiveDurationSeconds = effectiveDur,
                    fps = preset.fps,
                )
                assertTrue(
                    "maxFrames=$maxFrames must be >= 2 for fps=${preset.fps}, req=$requested",
                    maxFrames >= AnimatedWebpValidator.MIN_FRAME_COUNT,
                )
                val worstTotalDurationMs = maxFrames.toLong() * worstFrameMs
                assertTrue(
                    "Worst-case duration $worstTotalDurationMs ms ($maxFrames frames * $worstFrameMs ms at ${preset.fps} fps, req=$requested) must be <= 10,000 ms",
                    worstTotalDurationMs <= AnimatedWebpValidator.MAX_DURATION_MS,
                )
            }
        }

        // Verify 24 fps at 10s requested specifically avoids the 241-frame / 10,041 ms bug
        val eff24 = StickerConverter.computeEffectiveDurationSeconds(10f, presetMaxDurationSeconds = 10)
        assertEquals(9.8f, eff24, 0.0001f)
        val frames24 = StickerConverter.computeMaxVideoFrames(eff24, fps = 24)
        assertEquals(235, frames24)
        assertEquals(42L, StickerConverter.maxFrameDurationMsForFps(24))
        assertTrue(frames24 * 42L <= 10_000L)

        // Edge FPS values (including invalid <= 0 and high FPS)
        for (fps in listOf(-10, 0, 1, 2, 10, 12, 15, 18, 20, 24, 30, 60)) {
            val frames = StickerConverter.computeMaxVideoFrames(10f, fps = fps)
            val frameMs = StickerConverter.maxFrameDurationMsForFps(fps)
            assertTrue("frames >= 2 for fps=$fps", frames >= 2)
            assertTrue("total <= 10,000 ms for fps=$fps", frames.toLong() * frameMs <= 10_000L)
        }
    }

    // -------------------------------------------------------------------------
    // Binary WebP test builders (RFC 9649)
    // -------------------------------------------------------------------------

    private class ChunkSpec(
        val fourCc: String,
        val payload: ByteArray,
    )

    private fun rawChunk(fourCc: String, payload: ByteArray): ChunkSpec = ChunkSpec(fourCc, payload)

    private fun vp8xChunk(width: Int, height: Int, flags: Int): ChunkSpec {
        val out = ByteArrayOutputStream(10)
        out.write(flags and 0xFF)
        out.write(0)
        out.write(0)
        out.write(0)
        out.writeUInt24LE(width - 1)
        out.writeUInt24LE(height - 1)
        return ChunkSpec("VP8X", out.toByteArray())
    }

    private fun animChunk(bgColor: Long = 0L, loopCount: Int = 0): ChunkSpec {
        val out = ByteArrayOutputStream(6)
        out.writeUInt32LE(bgColor)
        out.write(loopCount and 0xFF)
        out.write((loopCount ushr 8) and 0xFF)
        return ChunkSpec("ANIM", out.toByteArray())
    }

    private fun anmfChunk(
        durationMs: Int,
        frameWidth: Int = 512,
        frameHeight: Int = 512,
        frameXDiv2: Int = 0,
        frameYDiv2: Int = 0,
        flags: Int = 0x02,
        frameData: ByteArray = byteArrayOf(
            // Minimal dummy sub-chunk payload
            'V'.code.toByte(), 'P'.code.toByte(), '8'.code.toByte(), ' '.code.toByte(),
            4, 0, 0, 0,
            1, 2, 3, 4,
        ),
    ): ChunkSpec {
        val out = ByteArrayOutputStream(16 + frameData.size)
        out.writeUInt24LE(frameXDiv2)
        out.writeUInt24LE(frameYDiv2)
        out.writeUInt24LE(frameWidth - 1)
        out.writeUInt24LE(frameHeight - 1)
        out.writeUInt24LE(durationMs)
        out.write(flags and 0xFF)
        out.write(frameData)
        return ChunkSpec("ANMF", out.toByteArray())
    }

    private fun buildAnimatedWebp(
        width: Int,
        height: Int,
        frameDurationsMs: List<Int>,
    ): ByteArray {
        val chunks = mutableListOf(
            vp8xChunk(width = width, height = height, flags = AnimatedWebpValidator.VP8X_ANIMATION_FLAG),
            animChunk(),
        )
        for (duration in frameDurationsMs) {
            chunks.add(anmfChunk(durationMs = duration, frameWidth = width, frameHeight = height))
        }
        return buildRiffWebp(chunks)
    }

    private fun buildVp8KeyframePayload(
        width: Int,
        height: Int,
        extraPaddingBytes: Int = 0,
    ): ByteArray {
        val out = ByteArrayOutputStream(10 + extraPaddingBytes)
        // Frame tag (3 bytes): bit 0 = 0 (keyframe)
        out.write(0x10)
        out.write(0x00)
        out.write(0x00)
        // VP8 keyframe sync code: 0x9D 0x01 0x2A
        out.write(0x9D)
        out.write(0x01)
        out.write(0x2A)
        // 16-bit LE width & height (low 14 bits)
        out.write(width and 0xFF)
        out.write((width ushr 8) and 0x3F)
        out.write(height and 0xFF)
        out.write((height ushr 8) and 0x3F)
        if (extraPaddingBytes > 0) {
            out.write(ByteArray(extraPaddingBytes) { 0x5A })
        }
        return out.toByteArray()
    }

    private fun buildStaticVp8Webp(width: Int, height: Int): ByteArray {
        return buildRiffWebp(
            listOf(rawChunk("VP8 ", buildVp8KeyframePayload(width, height))),
        )
    }

    private fun buildStaticVp8lWebp(width: Int, height: Int, hasAlpha: Boolean): ByteArray {
        val out = ByteArrayOutputStream(8)
        out.write(0x2F) // VP8L signature
        val wMinus1 = (width - 1).toLong() and 0x3FFFL
        val hMinus1 = (height - 1).toLong() and 0x3FFFL
        val alphaBit = if (hasAlpha) 1L else 0L
        val bits = wMinus1 or (hMinus1 shl 14) or (alphaBit shl 28)
        out.writeUInt32LE(bits)
        out.write(byteArrayOf(0x00, 0x00, 0x00))
        return buildRiffWebp(
            listOf(rawChunk("VP8L", out.toByteArray())),
        )
    }

    private fun buildRiffWebp(chunks: List<ChunkSpec>): ByteArray {
        val body = ByteArrayOutputStream()
        for (chunk in chunks) {
            body.writeAscii(chunk.fourCc)
            body.writeUInt32LE(chunk.payload.size.toLong())
            body.write(chunk.payload)
            if ((chunk.payload.size and 1) == 1) {
                body.write(0)
            }
        }
        val bodyBytes = body.toByteArray()
        val riff = ByteArrayOutputStream(12 + bodyBytes.size)
        riff.writeAscii("RIFF")
        riff.writeUInt32LE(4L + bodyBytes.size.toLong())
        riff.writeAscii("WEBP")
        riff.write(bodyBytes)
        return riff.toByteArray()
    }

    private fun ByteArrayOutputStream.writeAscii(text: String) {
        for (ch in text) {
            write(ch.code and 0xFF)
        }
    }

    private fun ByteArrayOutputStream.writeUInt32LE(value: Long) {
        write((value and 0xFFL).toInt())
        write(((value ushr 8) and 0xFFL).toInt())
        write(((value ushr 16) and 0xFFL).toInt())
        write(((value ushr 24) and 0xFFL).toInt())
    }

    private fun ByteArrayOutputStream.writeUInt24LE(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
        write((value ushr 16) and 0xFF)
    }
}
