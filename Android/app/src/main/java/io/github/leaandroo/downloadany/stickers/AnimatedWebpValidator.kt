package io.github.leaandroo.downloadany.stickers

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException

data class AnimatedWebpInfo(
    val width: Int,
    val height: Int,
    val frameCount: Int,
    val totalDurationMs: Long,
    val fileSizeBytes: Long,
)

enum class AnimatedWebpRejectionReason {
    FILE_MISSING_OR_EMPTY,
    FILE_TOO_LARGE,
    INVALID_HEADER,
    TRUNCATED_OR_CORRUPT,
    NOT_ANIMATED,
    INVALID_DIMENSIONS,
    MISSING_ANIM_CHUNK,
    TOO_FEW_FRAMES,
    INVALID_DURATION,
}

sealed class AnimatedWebpValidationResult {
    data class Valid(val info: AnimatedWebpInfo) : AnimatedWebpValidationResult()

    data class Invalid(
        val reason: AnimatedWebpRejectionReason,
        val message: String,
        val width: Int? = null,
        val height: Int? = null,
        val frameCount: Int = 0,
        val totalDurationMs: Long = 0L,
        val fileSizeBytes: Long = 0L,
    ) : AnimatedWebpValidationResult()
}

internal sealed class SingleFramePromotionResult {
    class Promoted(
        val bytes: ByteArray,
        val info: AnimatedWebpInfo,
    ) : SingleFramePromotionResult()

    data class TooLarge(val estimatedSizeBytes: Long) : SingleFramePromotionResult()

    data class Unsupported(val reason: String) : SingleFramePromotionResult()
}

/**
 * Pure-JVM binary validator (and single-frame promoter) for WhatsApp animated WebP stickers.
 *
 * Enforces WhatsApp's `animated_sticker_pack = 1` constraints according to RFC 9649 (WebP):
 * - Valid `RIFF` + size + `WEBP` container with safe bounds & odd-length RIFF padding handling
 * - `VP8X` extended header with animation flag (`0x02`) and exact `512x512` canvas dimensions
 * - `ANIM` animation parameters chunk
 * - At least 2 `ANMF` frame chunks
 * - Total animation duration in `1..10_000` ms (sum of 24-bit LE durations at `ANMF` offset `12..14`)
 * - Total file size `<= 500 * 1024` bytes (or caller-supplied stricter cap)
 */
object AnimatedWebpValidator {

    const val WHATSAPP_MAX_FILE_BYTES: Long = 500L * 1024L
    const val REQUIRED_CANVAS_WIDTH_PX: Int = 512
    const val REQUIRED_CANVAS_HEIGHT_PX: Int = 512
    const val MIN_FRAME_COUNT: Int = 2
    const val MIN_DURATION_MS: Long = 1L
    const val MAX_DURATION_MS: Long = 10_000L

    internal const val DEFAULT_PROMOTED_FRAME_DURATION_MS: Int = 500
    internal const val VP8X_ANIMATION_FLAG: Int = 0x02
    internal const val VP8X_ALPHA_FLAG: Int = 0x10

    private const val RIFF_HEADER_SIZE: Int = 12
    private const val CHUNK_HEADER_SIZE: Int = 8
    private const val VP8X_PAYLOAD_SIZE: Long = 10L
    private const val ANIM_PAYLOAD_SIZE: Long = 6L
    private const val ANMF_HEADER_SIZE: Long = 16L
    private const val ANMF_FLAGS_DO_NOT_BLEND: Int = 0x02

    fun validate(
        file: File,
        maxFileSizeBytes: Long = WHATSAPP_MAX_FILE_BYTES,
    ): AnimatedWebpValidationResult {
        if (!file.isFile) {
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.FILE_MISSING_OR_EMPTY,
                message = "El archivo del sticker no existe.",
            )
        }
        val fileLength = file.length()
        if (fileLength <= 0L) {
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.FILE_MISSING_OR_EMPTY,
                message = "El archivo del sticker está vacío.",
            )
        }
        val effectiveLimit = maxFileSizeBytes.coerceAtLeast(1L)
        if (fileLength > effectiveLimit) {
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.FILE_TOO_LARGE,
                message = "El sticker supera el límite permitido (${fileLength / 1024} KB > ${effectiveLimit / 1024} KB).",
                fileSizeBytes = fileLength,
            )
        }

        val bytes = try {
            readBoundedBytes(file, effectiveLimit)
        } catch (_: IOException) {
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                message = "No se pudo leer el archivo del sticker.",
                fileSizeBytes = fileLength,
            )
        } ?: return AnimatedWebpValidationResult.Invalid(
            reason = AnimatedWebpRejectionReason.FILE_TOO_LARGE,
            message = "El sticker supera el límite permitido (${effectiveLimit / 1024} KB).",
            fileSizeBytes = effectiveLimit + 1L,
        )

        return validate(bytes, maxFileSizeBytes = effectiveLimit)
    }

    fun validate(
        bytes: ByteArray,
        maxFileSizeBytes: Long = WHATSAPP_MAX_FILE_BYTES,
    ): AnimatedWebpValidationResult {
        val fileSize = bytes.size.toLong()
        if (bytes.isEmpty()) {
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.FILE_MISSING_OR_EMPTY,
                message = "El archivo del sticker está vacío.",
            )
        }
        val effectiveLimit = maxFileSizeBytes.coerceAtLeast(1L)
        if (fileSize > effectiveLimit) {
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.FILE_TOO_LARGE,
                message = "El sticker supera el límite permitido (${fileSize / 1024} KB > ${effectiveLimit / 1024} KB).",
                fileSizeBytes = fileSize,
            )
        }
        if (bytes.size < RIFF_HEADER_SIZE) {
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.INVALID_HEADER,
                message = "El archivo no tiene una cabecera RIFF/WEBP válida.",
                fileSizeBytes = fileSize,
            )
        }
        if (!matchesAscii(bytes, 0, "RIFF") || !matchesAscii(bytes, 8, "WEBP")) {
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.INVALID_HEADER,
                message = "El archivo no es un contenedor WebP válido.",
                fileSizeBytes = fileSize,
            )
        }

        val riffSize = readUInt32LE(bytes, 4)
        if (riffSize < 4L) {
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                message = "Tamaño de contenedor RIFF inválido.",
                fileSizeBytes = fileSize,
            )
        }
        val riffEnd = 8L + riffSize
        if (riffEnd > fileSize) {
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                message = "El archivo WebP está truncado.",
                fileSizeBytes = fileSize,
            )
        }

        var offset = RIFF_HEADER_SIZE.toLong()
        var isFirstChunk = true
        var hasVp8x = false
        var vp8xHasAnimFlag = false
        var canvasWidth = -1
        var canvasHeight = -1
        var hasAnimChunk = false
        var hasSimpleStaticChunk = false
        var frameCount = 0
        var totalDurationMs = 0L

        while (offset < riffEnd) {
            if (offset + CHUNK_HEADER_SIZE > riffEnd) {
                return AnimatedWebpValidationResult.Invalid(
                    reason = AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                    message = "Cabecera de chunk RIFF truncada en el archivo WebP.",
                    fileSizeBytes = fileSize,
                )
            }
            val headerOffset = offset.toInt()
            val fourCc = readFourCc(bytes, headerOffset)
            val chunkSize = readUInt32LE(bytes, headerOffset + 4)
            val payloadStart = offset + CHUNK_HEADER_SIZE
            val payloadEnd = payloadStart + chunkSize
            val padding = chunkSize and 1L
            val nextOffset = payloadEnd + padding

            if (payloadEnd > riffEnd || nextOffset > riffEnd) {
                return AnimatedWebpValidationResult.Invalid(
                    reason = AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                    message = "Chunk '$fourCc' truncado o con tamaño inválido en el archivo WebP.",
                    fileSizeBytes = fileSize,
                )
            }

            val payloadOffset = payloadStart.toInt()
            when (fourCc) {
                "VP8X" -> {
                    if (!isFirstChunk || hasVp8x) {
                        return AnimatedWebpValidationResult.Invalid(
                            reason = AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                            message = "Chunk VP8X duplicado o fuera de posición.",
                            fileSizeBytes = fileSize,
                        )
                    }
                    if (chunkSize != VP8X_PAYLOAD_SIZE) {
                        return AnimatedWebpValidationResult.Invalid(
                            reason = AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                            message = "Tamaño inválido del chunk VP8X ($chunkSize bytes).",
                            fileSizeBytes = fileSize,
                        )
                    }
                    val flags = bytes[payloadOffset].toInt() and 0xFF
                    vp8xHasAnimFlag = (flags and VP8X_ANIMATION_FLAG) != 0
                    canvasWidth = readUInt24LE(bytes, payloadOffset + 4) + 1
                    canvasHeight = readUInt24LE(bytes, payloadOffset + 7) + 1
                    hasVp8x = true
                }

                "VP8 ", "VP8L" -> {
                    hasSimpleStaticChunk = true
                }

                "ANIM" -> {
                    if (chunkSize != ANIM_PAYLOAD_SIZE) {
                        return AnimatedWebpValidationResult.Invalid(
                            reason = AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                            message = "Tamaño inválido del chunk ANIM ($chunkSize bytes).",
                            fileSizeBytes = fileSize,
                        )
                    }
                    hasAnimChunk = true
                }

                "ANMF" -> {
                    if (chunkSize < ANMF_HEADER_SIZE) {
                        return AnimatedWebpValidationResult.Invalid(
                            reason = AnimatedWebpRejectionReason.TRUNCATED_OR_CORRUPT,
                            message = "Chunk ANMF truncado ($chunkSize bytes).",
                            fileSizeBytes = fileSize,
                        )
                    }
                    val frameDurationMs = readUInt24LE(bytes, payloadOffset + 12)
                    frameCount++
                    totalDurationMs += frameDurationMs.toLong()
                }
            }

            isFirstChunk = false
            offset = nextOffset
        }

        if (!hasVp8x || !vp8xHasAnimFlag) {
            val detail = if (hasSimpleStaticChunk) {
                "El archivo WebP es estático (sin animación) y WhatsApp requiere stickers animados."
            } else {
                "El archivo WebP no declara el indicador de animación en VP8X."
            }
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.NOT_ANIMATED,
                message = detail,
                width = canvasWidth.takeIf { it > 0 },
                height = canvasHeight.takeIf { it > 0 },
                frameCount = frameCount,
                totalDurationMs = totalDurationMs,
                fileSizeBytes = fileSize,
            )
        }

        if (canvasWidth != REQUIRED_CANVAS_WIDTH_PX || canvasHeight != REQUIRED_CANVAS_HEIGHT_PX) {
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.INVALID_DIMENSIONS,
                message = "Dimensiones inválidas (${canvasWidth}x${canvasHeight}); WhatsApp exige ${REQUIRED_CANVAS_WIDTH_PX}x${REQUIRED_CANVAS_HEIGHT_PX}.",
                width = canvasWidth,
                height = canvasHeight,
                frameCount = frameCount,
                totalDurationMs = totalDurationMs,
                fileSizeBytes = fileSize,
            )
        }

        if (!hasAnimChunk) {
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.MISSING_ANIM_CHUNK,
                message = "El archivo WebP animado no contiene el chunk ANIM requerido.",
                width = canvasWidth,
                height = canvasHeight,
                frameCount = frameCount,
                totalDurationMs = totalDurationMs,
                fileSizeBytes = fileSize,
            )
        }

        if (frameCount < MIN_FRAME_COUNT) {
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.TOO_FEW_FRAMES,
                message = "El sticker animado tiene solo $frameCount frame(s); WhatsApp exige al menos $MIN_FRAME_COUNT.",
                width = canvasWidth,
                height = canvasHeight,
                frameCount = frameCount,
                totalDurationMs = totalDurationMs,
                fileSizeBytes = fileSize,
            )
        }

        if (totalDurationMs !in MIN_DURATION_MS..MAX_DURATION_MS) {
            return AnimatedWebpValidationResult.Invalid(
                reason = AnimatedWebpRejectionReason.INVALID_DURATION,
                message = "Duración total inválida (${totalDurationMs} ms); WhatsApp exige entre $MIN_DURATION_MS y $MAX_DURATION_MS ms.",
                width = canvasWidth,
                height = canvasHeight,
                frameCount = frameCount,
                totalDurationMs = totalDurationMs,
                fileSizeBytes = fileSize,
            )
        }

        return AnimatedWebpValidationResult.Valid(
            AnimatedWebpInfo(
                width = canvasWidth,
                height = canvasHeight,
                frameCount = frameCount,
                totalDurationMs = totalDurationMs,
                fileSizeBytes = fileSize,
            ),
        )
    }

    /**
     * Promotes a valid single-frame `512x512` WebP (simple `VP8 `/`VP8L`, extended `VP8X`
     * static image, or 1-frame `ANMF` container) into a RFC 9649 compliant 2-frame animated
     * WebP (`VP8X` + `ANIM` + 2 `ANMF` chunks) within `1..10_000` ms and `maxOutputBytes`.
     */
    internal fun promoteSingleFrameToAnimatedWebp(
        bytes: ByteArray,
        maxOutputBytes: Long = WHATSAPP_MAX_FILE_BYTES,
    ): SingleFramePromotionResult {
        val fileSize = bytes.size.toLong()
        if (bytes.size < RIFF_HEADER_SIZE || !matchesAscii(bytes, 0, "RIFF") || !matchesAscii(bytes, 8, "WEBP")) {
            return SingleFramePromotionResult.Unsupported("El archivo no tiene una cabecera WebP válida.")
        }
        val riffSize = readUInt32LE(bytes, 4)
        if (riffSize < 4L) {
            return SingleFramePromotionResult.Unsupported("Tamaño de contenedor RIFF inválido.")
        }
        val riffEnd = 8L + riffSize
        if (riffEnd > fileSize) {
            return SingleFramePromotionResult.Unsupported("El archivo WebP está truncado.")
        }

        var offset = RIFF_HEADER_SIZE.toLong()
        var isFirstChunk = true
        var hasVp8x = false
        var vp8xWidth = -1
        var vp8xHeight = -1
        var vp8xHasAlpha = false
        var alphOffset = -1
        var alphSize = 0
        var bitstreamFourCc: String? = null
        var bitstreamOffset = -1
        var bitstreamSize = 0
        var anmfCount = 0
        var singleAnmfOffset = -1
        var singleAnmfSize = 0

        while (offset < riffEnd) {
            if (offset + CHUNK_HEADER_SIZE > riffEnd) {
                return SingleFramePromotionResult.Unsupported("Cabecera de chunk RIFF truncada.")
            }
            val headerOffset = offset.toInt()
            val fourCc = readFourCc(bytes, headerOffset)
            val chunkSize = readUInt32LE(bytes, headerOffset + 4)
            val payloadStart = offset + CHUNK_HEADER_SIZE
            val payloadEnd = payloadStart + chunkSize
            val padding = chunkSize and 1L
            val nextOffset = payloadEnd + padding
            if (payloadEnd > riffEnd || nextOffset > riffEnd) {
                return SingleFramePromotionResult.Unsupported("Chunk '$fourCc' truncado.")
            }

            val payloadOffset = payloadStart.toInt()
            when (fourCc) {
                "VP8X" -> {
                    if (!isFirstChunk || hasVp8x || chunkSize != VP8X_PAYLOAD_SIZE) {
                        return SingleFramePromotionResult.Unsupported("Chunk VP8X inválido.")
                    }
                    val flags = bytes[payloadOffset].toInt() and 0xFF
                    vp8xHasAlpha = (flags and VP8X_ALPHA_FLAG) != 0
                    vp8xWidth = readUInt24LE(bytes, payloadOffset + 4) + 1
                    vp8xHeight = readUInt24LE(bytes, payloadOffset + 7) + 1
                    hasVp8x = true
                }

                "ALPH" -> {
                    alphOffset = payloadOffset
                    alphSize = chunkSize.toInt()
                }

                "VP8 ", "VP8L" -> {
                    if (bitstreamFourCc != null) {
                        return SingleFramePromotionResult.Unsupported("El archivo WebP contiene múltiples imágenes estáticas.")
                    }
                    bitstreamFourCc = fourCc
                    bitstreamOffset = payloadOffset
                    bitstreamSize = chunkSize.toInt()
                }

                "ANMF" -> {
                    if (chunkSize < ANMF_HEADER_SIZE) {
                        return SingleFramePromotionResult.Unsupported("Chunk ANMF truncado.")
                    }
                    anmfCount++
                    if (anmfCount == 1) {
                        singleAnmfOffset = payloadOffset
                        singleAnmfSize = chunkSize.toInt()
                    }
                }
            }

            isFirstChunk = false
            offset = nextOffset
        }

        val frameXDiv2: Int
        val frameYDiv2: Int
        val frameWMinus1: Int
        val frameHMinus1: Int
        val frameFlags: Int
        val frameData: ByteArray
        val hasAlpha: Boolean
        val duration1Ms: Int
        val duration2Ms: Int

        if (anmfCount == 1) {
            if (!hasVp8x || vp8xWidth != REQUIRED_CANVAS_WIDTH_PX || vp8xHeight != REQUIRED_CANVAS_HEIGHT_PX) {
                return SingleFramePromotionResult.Unsupported(
                    "Dimensiones inválidas (${vp8xWidth}x${vp8xHeight}); WhatsApp exige ${REQUIRED_CANVAS_WIDTH_PX}x${REQUIRED_CANVAS_HEIGHT_PX}.",
                )
            }
            if (singleAnmfSize <= ANMF_HEADER_SIZE.toInt()) {
                return SingleFramePromotionResult.Unsupported("Chunk ANMF sin datos de imagen.")
            }
            frameXDiv2 = readUInt24LE(bytes, singleAnmfOffset)
            frameYDiv2 = readUInt24LE(bytes, singleAnmfOffset + 3)
            frameWMinus1 = readUInt24LE(bytes, singleAnmfOffset + 6)
            frameHMinus1 = readUInt24LE(bytes, singleAnmfOffset + 9)
            val origDuration = readUInt24LE(bytes, singleAnmfOffset + 12)
            frameFlags = bytes[singleAnmfOffset + 15].toInt() and 0x03

            val frameRight = frameXDiv2.toLong() * 2L + (frameWMinus1.toLong() + 1L)
            val frameBottom = frameYDiv2.toLong() * 2L + (frameHMinus1.toLong() + 1L)
            if (frameRight > REQUIRED_CANVAS_WIDTH_PX.toLong() || frameBottom > REQUIRED_CANVAS_HEIGHT_PX.toLong()) {
                return SingleFramePromotionResult.Unsupported("El frame ANMF excede el lienzo de ${REQUIRED_CANVAS_WIDTH_PX}x${REQUIRED_CANVAS_HEIGHT_PX}.")
            }

            frameData = bytes.copyOfRange(
                singleAnmfOffset + ANMF_HEADER_SIZE.toInt(),
                singleAnmfOffset + singleAnmfSize,
            )
            hasAlpha = vp8xHasAlpha
            if (origDuration.toLong() in 2L..MAX_DURATION_MS) {
                duration1Ms = origDuration / 2
                duration2Ms = origDuration - duration1Ms
            } else {
                duration1Ms = DEFAULT_PROMOTED_FRAME_DURATION_MS
                duration2Ms = DEFAULT_PROMOTED_FRAME_DURATION_MS
            }
        } else if (anmfCount == 0 && bitstreamFourCc != null) {
            val resolvedWidth: Int
            val resolvedHeight: Int
            val resolvedAlpha: Boolean

            if (hasVp8x) {
                resolvedWidth = vp8xWidth
                resolvedHeight = vp8xHeight
                val vp8lAlpha = if (bitstreamFourCc == "VP8L") {
                    parseVp8lHeader(bytes, bitstreamOffset, bitstreamSize)?.hasAlpha == true
                } else {
                    false
                }
                resolvedAlpha = vp8xHasAlpha || alphOffset >= 0 || vp8lAlpha
            } else if (bitstreamFourCc == "VP8 ") {
                val vp8 = parseVp8KeyframeHeader(bytes, bitstreamOffset, bitstreamSize)
                    ?: return SingleFramePromotionResult.Unsupported("Cabecera VP8 inválida.")
                resolvedWidth = vp8.width
                resolvedHeight = vp8.height
                resolvedAlpha = false
            } else {
                val vp8l = parseVp8lHeader(bytes, bitstreamOffset, bitstreamSize)
                    ?: return SingleFramePromotionResult.Unsupported("Cabecera VP8L inválida.")
                resolvedWidth = vp8l.width
                resolvedHeight = vp8l.height
                resolvedAlpha = vp8l.hasAlpha
            }

            if (resolvedWidth != REQUIRED_CANVAS_WIDTH_PX || resolvedHeight != REQUIRED_CANVAS_HEIGHT_PX) {
                return SingleFramePromotionResult.Unsupported(
                    "Dimensiones inválidas (${resolvedWidth}x${resolvedHeight}); WhatsApp exige ${REQUIRED_CANVAS_WIDTH_PX}x${REQUIRED_CANVAS_HEIGHT_PX}.",
                )
            }

            val estimatedFrameData = (if (alphOffset >= 0) CHUNK_HEADER_SIZE + alphSize + 1 else 0) +
                CHUNK_HEADER_SIZE + bitstreamSize + 1
            val frameDataOut = ByteArrayOutputStream(estimatedFrameData)
            if (alphOffset >= 0) {
                writeRiffChunk(frameDataOut, "ALPH", bytes, alphOffset, alphSize)
            }
            writeRiffChunk(frameDataOut, bitstreamFourCc, bytes, bitstreamOffset, bitstreamSize)

            frameXDiv2 = 0
            frameYDiv2 = 0
            frameWMinus1 = REQUIRED_CANVAS_WIDTH_PX - 1
            frameHMinus1 = REQUIRED_CANVAS_HEIGHT_PX - 1
            frameFlags = ANMF_FLAGS_DO_NOT_BLEND
            frameData = frameDataOut.toByteArray()
            hasAlpha = resolvedAlpha
            duration1Ms = DEFAULT_PROMOTED_FRAME_DURATION_MS
            duration2Ms = DEFAULT_PROMOTED_FRAME_DURATION_MS
        } else {
            return SingleFramePromotionResult.Unsupported(
                "El archivo WebP no contiene un frame único convertible a animación.",
            )
        }

        val anmfPayloadSize = ANMF_HEADER_SIZE + frameData.size.toLong()
        val anmfDiskSize = CHUNK_HEADER_SIZE.toLong() + anmfPayloadSize + (anmfPayloadSize and 1L)
        val vp8xDiskSize = CHUNK_HEADER_SIZE.toLong() + VP8X_PAYLOAD_SIZE
        val animDiskSize = CHUNK_HEADER_SIZE.toLong() + ANIM_PAYLOAD_SIZE
        val totalOutputSize = RIFF_HEADER_SIZE.toLong() + vp8xDiskSize + animDiskSize + 2L * anmfDiskSize

        val effectiveLimit = minOf(maxOutputBytes.coerceAtLeast(1L), WHATSAPP_MAX_FILE_BYTES)
        if (totalOutputSize > effectiveLimit) {
            return SingleFramePromotionResult.TooLarge(totalOutputSize)
        }

        val out = ByteArrayOutputStream(totalOutputSize.toInt())
        writeAscii(out, "RIFF")
        writeUInt32LE(out, totalOutputSize - 8L)
        writeAscii(out, "WEBP")

        // VP8X chunk (10 bytes)
        writeAscii(out, "VP8X")
        writeUInt32LE(out, VP8X_PAYLOAD_SIZE)
        val vp8xFlags = VP8X_ANIMATION_FLAG or (if (hasAlpha) VP8X_ALPHA_FLAG else 0)
        out.write(vp8xFlags)
        out.write(0)
        out.write(0)
        out.write(0)
        writeUInt24LE(out, REQUIRED_CANVAS_WIDTH_PX - 1)
        writeUInt24LE(out, REQUIRED_CANVAS_HEIGHT_PX - 1)

        // ANIM chunk (6 bytes: transparent background + infinite loop)
        writeAscii(out, "ANIM")
        writeUInt32LE(out, ANIM_PAYLOAD_SIZE)
        out.write(0)
        out.write(0)
        out.write(0)
        out.write(0)
        out.write(0)
        out.write(0)

        // Two ANMF frames summing to 1..10_000 ms
        writeAnmfChunk(
            out = out,
            frameXDiv2 = frameXDiv2,
            frameYDiv2 = frameYDiv2,
            frameWMinus1 = frameWMinus1,
            frameHMinus1 = frameHMinus1,
            durationMs = duration1Ms,
            flags = frameFlags,
            frameData = frameData,
        )
        writeAnmfChunk(
            out = out,
            frameXDiv2 = frameXDiv2,
            frameYDiv2 = frameYDiv2,
            frameWMinus1 = frameWMinus1,
            frameHMinus1 = frameHMinus1,
            durationMs = duration2Ms,
            flags = frameFlags,
            frameData = frameData,
        )

        val resultBytes = out.toByteArray()
        return when (val recheck = validate(resultBytes, maxFileSizeBytes = effectiveLimit)) {
            is AnimatedWebpValidationResult.Valid -> {
                SingleFramePromotionResult.Promoted(resultBytes, recheck.info)
            }

            is AnimatedWebpValidationResult.Invalid -> {
                if (recheck.reason == AnimatedWebpRejectionReason.FILE_TOO_LARGE) {
                    SingleFramePromotionResult.TooLarge(recheck.fileSizeBytes)
                } else {
                    SingleFramePromotionResult.Unsupported(recheck.message)
                }
            }
        }
    }

    private data class Vp8KeyframeHeader(
        val width: Int,
        val height: Int,
    )

    private data class Vp8lHeader(
        val width: Int,
        val height: Int,
        val hasAlpha: Boolean,
    )

    private fun parseVp8KeyframeHeader(bytes: ByteArray, offset: Int, size: Int): Vp8KeyframeHeader? {
        if (size < 10) return null
        val isKeyframe = (bytes[offset].toInt() and 0x01) == 0
        if (!isKeyframe) return null
        val sync0 = bytes[offset + 3].toInt() and 0xFF
        val sync1 = bytes[offset + 4].toInt() and 0xFF
        val sync2 = bytes[offset + 5].toInt() and 0xFF
        if (sync0 != 0x9D || sync1 != 0x01 || sync2 != 0x2A) return null
        val rawWidth = (bytes[offset + 6].toInt() and 0xFF) or ((bytes[offset + 7].toInt() and 0xFF) shl 8)
        val rawHeight = (bytes[offset + 8].toInt() and 0xFF) or ((bytes[offset + 9].toInt() and 0xFF) shl 8)
        val width = rawWidth and 0x3FFF
        val height = rawHeight and 0x3FFF
        if (width <= 0 || height <= 0) return null
        return Vp8KeyframeHeader(width = width, height = height)
    }

    private fun parseVp8lHeader(bytes: ByteArray, offset: Int, size: Int): Vp8lHeader? {
        if (size < 5) return null
        if ((bytes[offset].toInt() and 0xFF) != 0x2F) return null
        val bits = readUInt32LE(bytes, offset + 1)
        val version = (bits ushr 29) and 0x07L
        if (version != 0L) return null
        val width = (bits and 0x3FFFL).toInt() + 1
        val height = ((bits ushr 14) and 0x3FFFL).toInt() + 1
        val hasAlpha = ((bits ushr 28) and 0x01L) != 0L
        return Vp8lHeader(width = width, height = height, hasAlpha = hasAlpha)
    }

    private fun readBoundedBytes(file: File, maxBytes: Long): ByteArray? {
        if (maxBytes <= 0L) return null
        val cap = maxBytes.coerceAtMost((Int.MAX_VALUE - 1).toLong()).toInt()
        FileInputStream(file).use { input ->
            val out = ByteArrayOutputStream(minOf(cap, 16 * 1024))
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                if (read > 0) {
                    if (read > cap - total) {
                        return null
                    }
                    out.write(buffer, 0, read)
                    total += read
                }
            }
            return out.toByteArray()
        }
    }

    private fun matchesAscii(bytes: ByteArray, offset: Int, expected: String): Boolean {
        if (offset < 0 || offset + expected.length > bytes.size) return false
        for (i in expected.indices) {
            if ((bytes[offset + i].toInt() and 0xFF) != expected[i].code) return false
        }
        return true
    }

    private fun readFourCc(bytes: ByteArray, offset: Int): String {
        return String(bytes, offset, 4, Charsets.US_ASCII)
    }

    private fun readUInt32LE(bytes: ByteArray, offset: Int): Long {
        val b0 = bytes[offset].toLong() and 0xFFL
        val b1 = bytes[offset + 1].toLong() and 0xFFL
        val b2 = bytes[offset + 2].toLong() and 0xFFL
        val b3 = bytes[offset + 3].toLong() and 0xFFL
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }

    private fun readUInt24LE(bytes: ByteArray, offset: Int): Int {
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        val b2 = bytes[offset + 2].toInt() and 0xFF
        return b0 or (b1 shl 8) or (b2 shl 16)
    }

    private fun writeAscii(out: ByteArrayOutputStream, text: String) {
        for (ch in text) {
            out.write(ch.code and 0xFF)
        }
    }

    private fun writeUInt32LE(out: ByteArrayOutputStream, value: Long) {
        out.write((value and 0xFFL).toInt())
        out.write(((value ushr 8) and 0xFFL).toInt())
        out.write(((value ushr 16) and 0xFFL).toInt())
        out.write(((value ushr 24) and 0xFFL).toInt())
    }

    private fun writeUInt24LE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
    }

    private fun writeRiffChunk(
        out: ByteArrayOutputStream,
        fourCc: String,
        src: ByteArray,
        offset: Int,
        size: Int,
    ) {
        writeAscii(out, fourCc)
        writeUInt32LE(out, size.toLong())
        out.write(src, offset, size)
        if ((size and 1) == 1) {
            out.write(0)
        }
    }

    private fun writeAnmfChunk(
        out: ByteArrayOutputStream,
        frameXDiv2: Int,
        frameYDiv2: Int,
        frameWMinus1: Int,
        frameHMinus1: Int,
        durationMs: Int,
        flags: Int,
        frameData: ByteArray,
    ) {
        val payloadSize = ANMF_HEADER_SIZE + frameData.size.toLong()
        writeAscii(out, "ANMF")
        writeUInt32LE(out, payloadSize)
        writeUInt24LE(out, frameXDiv2)
        writeUInt24LE(out, frameYDiv2)
        writeUInt24LE(out, frameWMinus1)
        writeUInt24LE(out, frameHMinus1)
        writeUInt24LE(out, durationMs)
        out.write(flags and 0xFF)
        out.write(frameData)
        if ((payloadSize and 1L) == 1L) {
            out.write(0)
        }
    }
}
