package com.wmods.wppenhacer.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Movie
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Shader
import android.graphics.Typeface
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * High-quality 512x512 static & animated WebP sticker encoder powered by native C `libwebp 1.5.0`
 * (`WebPEncode` + `WebPAnimEncoder` + ARM NEON + `hqdn3d`-style spatial-temporal 3D denoising),
 * streaming frames one-by-one with a single reusable `Bitmap` (~2 MB flat Java heap even for 60s @ 30 FPS),
 * binary-searching 22 monotonic quality tiers within WhatsApp's true 1 MB (`990 KB` payload) animated
 * sticker budget, and injecting WhatsApp EXIF (`0x5741`) pack/author/`sound-sha256` metadata.
 */
object WebpStickerEncoder {

    const val STICKER_SIZE = 512
    const val MAX_STATIC_BYTES = 99_000

    // Standard 500 KB budget (legacy third-party Android sticker pack limit)
    const val STANDARD_ANIMATED_PAYLOAD_BYTES = 485 * 1024
    const val STANDARD_MAX_ANIMATED_BYTES = 500 * 1024

    // True WhatsApp Web / Baileys High-Quality Animated Sticker budget (1 MB total / 990 KB WebP payload)
    const val HIGH_QUALITY_PAYLOAD_BYTES = 990 * 1024
    const val HIGH_QUALITY_MAX_ANIMATED_BYTES = 1024 * 1024
    const val MAX_ANIMATED_BYTES = HIGH_QUALITY_MAX_ANIMATED_BYTES

    // Up to full 60 seconds (1 minute) for animated & sound stickers (matching nickzzap / zapfast)
    const val DEFAULT_ANIM_DURATION_MS = 10_000L
    const val MAX_ANIM_DURATION_MS = 60_000L
    const val DEFAULT_SOUND_ANIM_DURATION_MS = 60_000L
    const val MAX_SOUND_STILL_DURATION_MS = 60_000L
    const val MAX_SOUND_LONG_ANIM_DURATION_MS = 60_000L
    const val MAX_SOUND_LONG_STILL_DURATION_MS = 60_000L

    private const val MAX_STREAM_FRAMES = 1850 // 60s @ 30 fps

    private data class NativeAnimTier(
        val fps: Int,
        val quality: Float,
        val innerSide: Int,
        val denoise: Boolean,
        val method: Int
    )

    /**
     * 22 monotonically decreasing bitrate tiers (modeled after `nickzzap`'s `ANIMATED_WEBP_TIERS`).
     * Binary search finds the highest-quality tier fitting inside `990 KB` (or `485 KB` compact mode)
     * in at most 1–5 streaming passes.
     */
    private val NATIVE_ANIM_TIERS = arrayOf(
        NativeAnimTier(fps = 30, quality = 75f, innerSide = 512, denoise = false, method = 3),
        NativeAnimTier(fps = 30, quality = 62f, innerSide = 512, denoise = false, method = 3),
        NativeAnimTier(fps = 24, quality = 58f, innerSide = 512, denoise = false, method = 3),
        NativeAnimTier(fps = 24, quality = 48f, innerSide = 512, denoise = true,  method = 3),
        NativeAnimTier(fps = 20, quality = 48f, innerSide = 512, denoise = true,  method = 3),
        NativeAnimTier(fps = 18, quality = 42f, innerSide = 512, denoise = true,  method = 3),
        NativeAnimTier(fps = 15, quality = 42f, innerSide = 512, denoise = true,  method = 4),
        NativeAnimTier(fps = 15, quality = 34f, innerSide = 448, denoise = true,  method = 4),
        NativeAnimTier(fps = 15, quality = 28f, innerSide = 384, denoise = true,  method = 4),
        NativeAnimTier(fps = 12, quality = 34f, innerSide = 384, denoise = true,  method = 4),
        NativeAnimTier(fps = 12, quality = 26f, innerSide = 320, denoise = true,  method = 4),
        NativeAnimTier(fps = 10, quality = 28f, innerSide = 320, denoise = true,  method = 4),
        NativeAnimTier(fps = 10, quality = 20f, innerSide = 256, denoise = true,  method = 4),
        NativeAnimTier(fps = 8,  quality = 22f, innerSide = 256, denoise = true,  method = 4),
        NativeAnimTier(fps = 8,  quality = 16f, innerSide = 224, denoise = true,  method = 4),
        NativeAnimTier(fps = 6,  quality = 18f, innerSide = 224, denoise = true,  method = 4),
        NativeAnimTier(fps = 6,  quality = 12f, innerSide = 192, denoise = true,  method = 4),
        NativeAnimTier(fps = 5,  quality = 10f, innerSide = 160, denoise = true,  method = 4),
        NativeAnimTier(fps = 4,  quality = 8f,  innerSide = 160, denoise = true,  method = 4),
        NativeAnimTier(fps = 3,  quality = 6f,  innerSide = 144, denoise = true,  method = 4),
        NativeAnimTier(fps = 2,  quality = 5f,  innerSide = 128, denoise = true,  method = 4),
        NativeAnimTier(fps = 1,  quality = 3f,  innerSide = 128, denoise = true,  method = 4),
        NativeAnimTier(fps = 1,  quality = 2f,  innerSide = 96,  denoise = true,  method = 4),
        NativeAnimTier(fps = 1,  quality = 1f,  innerSide = 64,  denoise = true,  method = 4)
    )

    enum class FitMode {
        CROP,     // cortar (padrão): preenche 512x512 cortando sobras sem distorcer
        CONTAIN,  // inteiro / ajustar: mantém imagem toda com bordas transparentes
        STRETCH,  // esticar: estica para 512x512
        CIRCLE    // redondo: recorte circular 512x512 com cantos transparentes
    }

    data class StickerOptions(
        val fitMode: FitMode = FitMode.CROP,
        val startMs: Long = 0L,
        val durationMs: Long = DEFAULT_ANIM_DURATION_MS,
        val keepDuration: Boolean = false,
        val stillFromVideo: Boolean = false,
        val longSound: Boolean = false,
        val separateAudio: Boolean = false,
        val caption: String = "",
        val captionColor: Int = Color.WHITE,
        val soundSha256Base64: String? = null,
        val highQuality: Boolean = true
    )

    data class EncodedSticker(
        val webpBytes: ByteArray,
        val isAnimated: Boolean,
        val durationMs: Long,
        val frameCount: Int
    )

    private class TierAttemptResult(
        val tempFile: File?,
        val byteSize: Int,
        val frameCount: Int,
        val durationMs: Long,
        val fps: Int,
        val quality: Int,
        val singleStaticBitmap: Bitmap? = null
    )

    @JvmStatic
    @JvmOverloads
    fun createStaticSticker(
        imageFile: File,
        fullFrame: Boolean,
        packName: String,
        author: String,
        options: StickerOptions? = null,
        onLog: ((String) -> Unit)? = null
    ): EncodedSticker {
        val opts = options ?: StickerOptions(
            fitMode = if (fullFrame) FitMode.CONTAIN else FitMode.CROP
        )
        onLog?.invoke("Lendo imagem: ${imageFile.name} (${imageFile.length() / 1024} KB)")
        val sourceBitmap = decodeOrientedBitmap(imageFile)
            ?: throw IllegalArgumentException("Não foi possível decodificar a imagem.")

        val framed = frameBitmap512(
            source = sourceBitmap,
            fitMode = opts.fitMode,
            isOpaqueVideo = false,
            caption = opts.caption,
            captionColor = opts.captionColor
        )
        if (framed !== sourceBitmap) sourceBitmap.recycle()

        return encodeSingleBitmapToSticker(framed, packName, author, opts.soundSha256Base64, onLog)
    }

    /**
     * Extracts a single frame from a video at [options.startMs] and encodes it as a static 512x512 sticker
     * (used by `/figsom parada`, which allows up to 60s of audio on a static video frame).
     */
    @JvmStatic
    fun createVideoFrameSticker(
        videoFile: File,
        packName: String,
        author: String,
        options: StickerOptions,
        onLog: ((String) -> Unit)? = null
    ): EncodedSticker {
        val retriever = MediaMetadataRetriever()
        val rawFrame = try {
            setRetrieverDataSource(retriever, videoFile)
            val timeUs = options.startMs.coerceAtLeast(0L) * 1000L
            decodeRetrieverFrameAt(retriever, timeUs)
                ?: retriever.getFrameAtTime(0L)
        } finally {
            runCatching { retriever.release() }
        } ?: throw IllegalStateException("Não foi possível extrair quadro do vídeo.")

        val framed = frameBitmap512(
            source = rawFrame,
            fitMode = options.fitMode,
            isOpaqueVideo = true,
            caption = options.caption,
            captionColor = options.captionColor
        )
        if (framed !== rawFrame) rawFrame.recycle()

        return encodeSingleBitmapToSticker(framed, packName, author, options.soundSha256Base64, onLog)
    }

    private fun encodeSingleBitmapToSticker(
        framed: Bitmap,
        packName: String,
        author: String,
        soundSha256Base64: String?,
        onLog: ((String) -> Unit)?
    ): EncodedSticker {
        val nativeReady = NativeWebpBridge.ensureLoaded()
        val directBuf = if (nativeReady) {
            ByteBuffer.allocateDirect(STICKER_SIZE * STICKER_SIZE * 4).also { buf ->
                framed.copyPixelsToBuffer(buf)
                buf.rewind()
            }
        } else {
            null
        }
        val hasAlpha = framed.hasAlpha()

        try {
            val qualities = intArrayOf(92, 84, 74, 62, 48, 34, 20)
            for (quality in qualities) {
                val singleWebp = if (directBuf != null) {
                    directBuf.rewind()
                    NativeWebpBridge.nativeEncodeStaticRgba(
                        rgbaDirectBuf = directBuf,
                        width = STICKER_SIZE,
                        height = STICKER_SIZE,
                        quality = quality.toFloat(),
                        hasAlpha = hasAlpha,
                        method = 4
                    ) ?: compressSingleWebpFallback(framed, quality)
                } else {
                    compressSingleWebpFallback(framed, quality)
                }
                val withExif = injectWhatsAppExif(singleWebp, packName, author, soundSha256Base64)
                if (withExif.size <= MAX_STATIC_BYTES || quality == qualities.last()) {
                    onLog?.invoke("Figurinha estática pronta: ${withExif.size / 1024} KB (qualidade $quality)")
                    return EncodedSticker(
                        webpBytes = withExif,
                        isAnimated = false,
                        durationMs = 0L,
                        frameCount = 1
                    )
                }
            }
            throw IllegalStateException("Não foi possível comprimir a imagem abaixo de 100 KB.")
        } finally {
            runCatching { framed.recycle() }
        }
    }

    @JvmStatic
    @JvmOverloads
    fun createAnimatedSticker(
        videoFile: File,
        fullFrame: Boolean,
        packName: String,
        author: String,
        options: StickerOptions? = null,
        onLog: ((String) -> Unit)? = null
    ): EncodedSticker {
        val opts = options ?: StickerOptions(
            fitMode = if (fullFrame) FitMode.CONTAIN else FitMode.CROP
        )
        if (opts.stillFromVideo) {
            return createVideoFrameSticker(videoFile, packName, author, opts, onLog)
        }

        if (!NativeWebpBridge.ensureLoaded()) {
            return encodeAnimatedFallbackWithoutJni(videoFile, packName, author, opts, onLog)
        }

        val isGif = isGifFileHeader(videoFile)
        val requestedMaxMs = opts.durationMs.coerceIn(300L, MAX_ANIM_DURATION_MS)
        val probedMs = if (isGif) probeGifDurationMs(videoFile) else HardwareVideoFrameDecoder.probeVideoDurationMs(videoFile)
        val startMs = opts.startMs.coerceAtLeast(0L)
        val estClipMs = if (probedMs > startMs + 200L) {
            min(requestedMaxMs, probedMs - startMs)
        } else {
            requestedMaxMs
        }.coerceAtLeast(300L)

        val payloadBudget = if (opts.highQuality) HIGH_QUALITY_PAYLOAD_BYTES else STANDARD_ANIMATED_PAYLOAD_BYTES
        val maxFinalBytes = if (opts.highQuality) HIGH_QUALITY_MAX_ANIMATED_BYTES else STANDARD_MAX_ANIMATED_BYTES
        val hasAlpha = isGif || opts.fitMode == FitMode.CONTAIN || opts.fitMode == FitMode.CIRCLE

        val tempWorkDir = File(
            videoFile.parentFile ?: File(System.getProperty("java.io.tmpdir", "/data/local/tmp")),
            "webp_anim_${UUID.randomUUID().toString().take(8)}"
        ).apply { mkdirs() }

        // Single reusable 512x512 canvas + DirectByteBuffer across all passes (~2 MB total Java/native buffer!)
        val framedBmp = Bitmap.createBitmap(STICKER_SIZE, STICKER_SIZE, Bitmap.Config.ARGB_8888)
        val framedCanvas = Canvas(framedBmp)
        val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val drawMatrix = Matrix()
        val rgbaDirectBuf = ByteBuffer.allocateDirect(STICKER_SIZE * STICKER_SIZE * 4)

        var bestAttempt: TierAttemptResult? = null
        var fallbackSmallest: TierAttemptResult? = null
        var loggedDecodeSummary = false

        fun runTierPass(tierIdx: Int): TierAttemptResult? {
            val tier = NATIVE_ANIM_TIERS[tierIdx]
            val outFile = File(tempWorkDir, "tier_$tierIdx.webp")
            val handle = NativeWebpBridge.nativeAnimCreate(
                width = STICKER_SIZE,
                height = STICKER_SIZE,
                quality = tier.quality,
                method = tier.method,
                innerSide = tier.innerSide,
                denoise = tier.denoise,
                hasAlpha = hasAlpha
            )
            if (handle == 0L) return null

            var addedFrames = 0
            var lastTsMs = 0
            var firstFrameCopy: Bitmap? = null
            var streamSuccess = true

            val onDecodedFrame: (Bitmap, Int, Boolean) -> Boolean = { rawBmp, ptsMs, opaqueSource ->
                drawFrameInto512(
                    source = rawBmp,
                    target = framedBmp,
                    canvas = framedCanvas,
                    paint = drawPaint,
                    matrix = drawMatrix,
                    fitMode = opts.fitMode,
                    isOpaqueVideo = opaqueSource,
                    caption = opts.caption,
                    captionColor = opts.captionColor
                )
                if (addedFrames == 0) {
                    // Keep 1 copy only until frame #2 arrives in case input turns out to be a 1-frame still
                    firstFrameCopy = framedBmp.copy(Bitmap.Config.ARGB_8888, false)
                } else if (addedFrames == 1) {
                    firstFrameCopy?.recycle()
                    firstFrameCopy = null
                }

                rgbaDirectBuf.rewind()
                framedBmp.copyPixelsToBuffer(rgbaDirectBuf)
                rgbaDirectBuf.rewind()

                val ok = NativeWebpBridge.nativeAnimAddFrame(handle, rgbaDirectBuf, ptsMs)
                if (ok) {
                    addedFrames++
                    lastTsMs = max(lastTsMs, ptsMs)
                } else {
                    streamSuccess = false
                }
                ok
            }

            try {
                var clipSpanMs = 0L
                if (isGif) {
                    clipSpanMs = streamGifFrames(videoFile, startMs, requestedMaxMs, tier.fps) { bmp, ts ->
                        onDecodedFrame(bmp, ts, false)
                    }
                } else {
                    val hwRes = HardwareVideoFrameDecoder.streamSequentialFrames(
                        videoFile = videoFile,
                        startMs = startMs,
                        maxDurationMs = requestedMaxMs,
                        targetFps = tier.fps,
                        maxFrames = MAX_STREAM_FRAMES
                    ) { bmp, ts ->
                        onDecodedFrame(bmp, ts, true)
                    }
                    if (hwRes != null && addedFrames >= 1) {
                        clipSpanMs = hwRes.clipDurationMs
                        if (!loggedDecodeSummary) {
                            loggedDecodeSummary = true
                            onLog?.invoke(
                                "GPU + libwebp 1.5: vídeo de ${String.format(java.util.Locale.US, "%.1f", clipSpanMs / 1000f)}s pronto para compressão HD (${if (opts.highQuality) "1 MB" else "500 KB"})..."
                            )
                        }
                    } else {
                        // Reset encoder if partial frame was pushed before hardware decoder bailed
                        if (addedFrames > 0) {
                            firstFrameCopy?.recycle()
                            firstFrameCopy = null
                            NativeWebpBridge.nativeAnimDestroy(handle)
                            return runRetrieverOrGifTierPass(
                                videoFile = videoFile,
                                tierIdx = tierIdx,
                                startMs = startMs,
                                requestedMaxMs = requestedMaxMs,
                                hasAlpha = hasAlpha,
                                tempWorkDir = tempWorkDir,
                                framedBmp = framedBmp,
                                framedCanvas = framedCanvas,
                                drawPaint = drawPaint,
                                drawMatrix = drawMatrix,
                                rgbaDirectBuf = rgbaDirectBuf,
                                opts = opts
                            )
                        }
                        clipSpanMs = streamRetrieverFrames(videoFile, startMs, requestedMaxMs, tier.fps) { bmp, ts ->
                            onDecodedFrame(bmp, ts, true)
                        }
                        if (addedFrames == 0) {
                            clipSpanMs = streamGifFrames(videoFile, startMs, requestedMaxMs, tier.fps) { bmp, ts ->
                                onDecodedFrame(bmp, ts, false)
                            }
                        }
                    }
                }

                if (!streamSuccess || addedFrames == 0) {
                    firstFrameCopy?.recycle()
                    NativeWebpBridge.nativeAnimDestroy(handle)
                    return null
                }

                if (addedFrames == 1 && firstFrameCopy != null) {
                    NativeWebpBridge.nativeAnimDestroy(handle)
                    return TierAttemptResult(
                        tempFile = null,
                        byteSize = 0,
                        frameCount = 1,
                        durationMs = 0L,
                        fps = tier.fps,
                        quality = tier.quality.roundToInt(),
                        singleStaticBitmap = firstFrameCopy
                    )
                }
                firstFrameCopy?.recycle()
                firstFrameCopy = null

                val minFrameInterval = (1000.0 / tier.fps.coerceAtLeast(1)).roundToInt().coerceAtLeast(33)
                val endTsMs = max(clipSpanMs.toInt(), lastTsMs + minFrameInterval)
                val writtenBytes = NativeWebpBridge.nativeAnimFinalizeToFile(
                    handle = handle,
                    endTimestampMs = endTsMs,
                    outPath = outFile.absolutePath
                )
                if (writtenBytes <= 0 || !outFile.exists()) {
                    outFile.delete()
                    return null
                }

                return TierAttemptResult(
                    tempFile = outFile,
                    byteSize = writtenBytes,
                    frameCount = addedFrames,
                    durationMs = endTsMs.toLong(),
                    fps = tier.fps,
                    quality = tier.quality.roundToInt()
                )
            } catch (t: Throwable) {
                firstFrameCopy?.recycle()
                runCatching { NativeWebpBridge.nativeAnimDestroy(handle) }
                outFile.delete()
                return null
            }
        }

        fun recordAttempt(candidate: TierAttemptResult) {
            if (candidate.byteSize <= payloadBudget) {
                bestAttempt?.tempFile?.takeIf { it != candidate.tempFile }?.delete()
                bestAttempt = candidate
            } else {
                val curFallback = fallbackSmallest
                if (curFallback == null || candidate.byteSize < curFallback.byteSize) {
                    curFallback?.tempFile?.takeIf { it != candidate.tempFile && it != bestAttempt?.tempFile }?.delete()
                    fallbackSmallest = candidate
                } else if (candidate.tempFile != bestAttempt?.tempFile) {
                    candidate.tempFile?.delete()
                }
            }
        }

        try {
            var lo = 0
            var hi = NATIVE_ANIM_TIERS.lastIndex

            // Fast-path: clips <= 14s in 1 MB HQ mode (or <= 6s in 500 KB mode) try Tier 0 (30 FPS @ q=75) directly!
            val tryTierZeroFirst = (opts.highQuality && estClipMs <= 14_000L) || (!opts.highQuality && estClipMs <= 6_000L)
            if (tryTierZeroFirst) {
                val firstTry = runTierPass(0)
                if (firstTry?.singleStaticBitmap != null) {
                    return encodeSingleBitmapToSticker(
                        firstTry.singleStaticBitmap,
                        packName,
                        author,
                        opts.soundSha256Base64,
                        onLog
                    )
                }
                if (firstTry != null) {
                    recordAttempt(firstTry)
                    if (firstTry.byteSize <= payloadBudget) {
                        lo = NATIVE_ANIM_TIERS.size // Done in 1 single pass at maximum 30 FPS quality!
                    } else {
                        lo = 1
                    }
                }
            } else {
                // Smart initial pivot for longer 15s–60s clips: avoids decoding 1800 frames at 30fps/q=75 if heavy,
                // while still allowing binary search to climb up to 24–30 FPS if the video compresses cleanly!
                val initialMid = when {
                    estClipMs <= 28_000L -> if (opts.highQuality) 4 else 8
                    estClipMs <= 45_000L -> if (opts.highQuality) 6 else 10
                    else -> if (opts.highQuality) 8 else 12
                }.coerceIn(0, hi)

                val pivotTry = runTierPass(initialMid)
                if (pivotTry?.singleStaticBitmap != null) {
                    return encodeSingleBitmapToSticker(
                        pivotTry.singleStaticBitmap,
                        packName,
                        author,
                        opts.soundSha256Base64,
                        onLog
                    )
                }
                if (pivotTry != null) {
                    recordAttempt(pivotTry)
                    if (pivotTry.byteSize <= payloadBudget) {
                        hi = initialMid - 1
                    } else {
                        lo = initialMid + 1
                    }
                }
            }

            // Binary search [lo..hi] (at most 4 passes) for the highest-quality tier fitting payloadBudget
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val attempt = runTierPass(mid)
                if (attempt?.singleStaticBitmap != null) {
                    return encodeSingleBitmapToSticker(
                        attempt.singleStaticBitmap,
                        packName,
                        author,
                        opts.soundSha256Base64,
                        onLog
                    )
                }
                if (attempt == null) {
                    // Decoding failed completely -> try single static image fallback
                    break
                }
                recordAttempt(attempt)
                if (attempt.byteSize <= payloadBudget) {
                    hi = mid - 1
                } else {
                    lo = mid + 1
                }
            }

            val chosen = bestAttempt ?: fallbackSmallest
            if (chosen != null && chosen.tempFile != null && chosen.tempFile.exists()) {
                val rawWebp = chosen.tempFile.readBytes()
                val withExif = injectWhatsAppExif(rawWebp, packName, author, opts.soundSha256Base64)

                // Strict 1 MB / 500 KB cap: never send an oversized WebP that WhatsApp turns into a blurred static image
                if (withExif.size > maxFinalBytes) {
                    val startDownIdx = NATIVE_ANIM_TIERS.indexOfFirst {
                        it.fps <= chosen.fps && it.quality.roundToInt() < chosen.quality
                    }.let { if (it >= 0) it else NATIVE_ANIM_TIERS.lastIndex }

                    for (safeIdx in startDownIdx..NATIVE_ANIM_TIERS.lastIndex) {
                        val safer = runTierPass(safeIdx)
                        if (safer?.tempFile != null && safer.tempFile.exists()) {
                            val saferWithExif = injectWhatsAppExif(
                                safer.tempFile.readBytes(),
                                packName,
                                author,
                                opts.soundSha256Base64
                            )
                            safer.tempFile.delete()
                            if (saferWithExif.size <= maxFinalBytes) {
                                onLog?.invoke(
                                    "Figurinha 512×512 HD pronta: ${saferWithExif.size / 1024} KB (${safer.frameCount} quadros @ ${safer.fps} fps, q=${safer.quality}, ${String.format(java.util.Locale.US, "%.1f", safer.durationMs / 1000f)}s)"
                                )
                                return EncodedSticker(
                                    webpBytes = saferWithExif,
                                    isAnimated = true,
                                    durationMs = safer.durationMs,
                                    frameCount = safer.frameCount
                                )
                            }
                        }
                    }
                    throw IllegalStateException(
                        "O vídeo excedeu o limite máximo de ${maxFinalBytes / 1024} KB do WhatsApp (${withExif.size / 1024} KB). Use um trecho um pouco menor (ex.: /ss 0-30)."
                    )
                }

                onLog?.invoke(
                    "Figurinha 512×512 HD pronta: ${withExif.size / 1024} KB (${chosen.frameCount} quadros @ ${chosen.fps} fps, q=${chosen.quality}, ${String.format(java.util.Locale.US, "%.1f", chosen.durationMs / 1000f)}s)"
                )
                return EncodedSticker(
                    webpBytes = withExif,
                    isAnimated = true,
                    durationMs = chosen.durationMs,
                    frameCount = chosen.frameCount
                )
            }

            // Final static image fallback if file was actually a static image disguised with video/gif extension
            decodeOrientedBitmap(videoFile)?.let { bmp ->
                val framed = frameBitmap512(
                    source = bmp,
                    fitMode = opts.fitMode,
                    isOpaqueVideo = false,
                    caption = opts.caption,
                    captionColor = opts.captionColor
                )
                if (framed !== bmp) bmp.recycle()
                return encodeSingleBitmapToSticker(framed, packName, author, opts.soundSha256Base64, onLog)
            }

            throw IllegalStateException("Não foi possível codificar os quadros do vídeo/GIF.")
        } finally {
            runCatching { framedBmp.recycle() }
            runCatching { tempWorkDir.deleteRecursively() }
        }
    }

    private fun runRetrieverOrGifTierPass(
        videoFile: File,
        tierIdx: Int,
        startMs: Long,
        requestedMaxMs: Long,
        hasAlpha: Boolean,
        tempWorkDir: File,
        framedBmp: Bitmap,
        framedCanvas: Canvas,
        drawPaint: Paint,
        drawMatrix: Matrix,
        rgbaDirectBuf: ByteBuffer,
        opts: StickerOptions
    ): TierAttemptResult? {
        val tier = NATIVE_ANIM_TIERS[tierIdx]
        val outFile = File(tempWorkDir, "tier_fb_$tierIdx.webp")
        val handle = NativeWebpBridge.nativeAnimCreate(
            width = STICKER_SIZE,
            height = STICKER_SIZE,
            quality = tier.quality,
            method = tier.method,
            innerSide = tier.innerSide,
            denoise = tier.denoise,
            hasAlpha = hasAlpha
        )
        if (handle == 0L) return null

        var addedFrames = 0
        var lastTsMs = 0
        val pushFrame: (Bitmap, Int, Boolean) -> Boolean = { rawBmp, ptsMs, opaque ->
            drawFrameInto512(
                source = rawBmp,
                target = framedBmp,
                canvas = framedCanvas,
                paint = drawPaint,
                matrix = drawMatrix,
                fitMode = opts.fitMode,
                isOpaqueVideo = opaque,
                caption = opts.caption,
                captionColor = opts.captionColor
            )
            rgbaDirectBuf.rewind()
            framedBmp.copyPixelsToBuffer(rgbaDirectBuf)
            rgbaDirectBuf.rewind()
            val ok = NativeWebpBridge.nativeAnimAddFrame(handle, rgbaDirectBuf, ptsMs)
            if (ok) {
                addedFrames++
                lastTsMs = max(lastTsMs, ptsMs)
            }
            ok
        }

        return try {
            var spanMs = streamRetrieverFrames(videoFile, startMs, requestedMaxMs, tier.fps) { bmp, ts ->
                pushFrame(bmp, ts, true)
            }
            if (addedFrames == 0) {
                spanMs = streamGifFrames(videoFile, startMs, requestedMaxMs, tier.fps) { bmp, ts ->
                    pushFrame(bmp, ts, false)
                }
            }
            if (addedFrames < 2) {
                NativeWebpBridge.nativeAnimDestroy(handle)
                outFile.delete()
                return null
            }
            val minStep = (1000.0 / tier.fps.coerceAtLeast(1)).roundToInt().coerceAtLeast(33)
            val endTsMs = max(spanMs.toInt(), lastTsMs + minStep)
            val written = NativeWebpBridge.nativeAnimFinalizeToFile(handle, endTsMs, outFile.absolutePath)
            if (written <= 0 || !outFile.exists()) {
                outFile.delete()
                null
            } else {
                TierAttemptResult(
                    tempFile = outFile,
                    byteSize = written,
                    frameCount = addedFrames,
                    durationMs = endTsMs.toLong(),
                    fps = tier.fps,
                    quality = tier.quality.roundToInt()
                )
            }
        } catch (_: Throwable) {
            runCatching { NativeWebpBridge.nativeAnimDestroy(handle) }
            outFile.delete()
            null
        }
    }

    /**
     * Streams frames from [MediaMetadataRetriever] one-by-one, immediately recycling each decoded frame
     * after [onFrame] draws it into the single 512×512 canvas (zero `List<Bitmap>` heap accumulation!).
     */
    private fun streamRetrieverFrames(
        file: File,
        startMs: Long,
        maxDurationMs: Long,
        targetFps: Int,
        onFrame: (Bitmap, Int) -> Boolean
    ): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            setRetrieverDataSource(retriever, file)
            val rawDurationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 3_000L
            val safeStartMs = startMs.coerceIn(0L, max(0L, rawDurationMs - 200L))
            val availableMs = max(300L, rawDurationMs - safeStartMs)
            val clipDurationMs = min(maxDurationMs.coerceIn(300L, MAX_ANIM_DURATION_MS), availableMs)

            val clampedFps = targetFps.coerceIn(1, 24)
            val intervalMs = (1000.0 / clampedFps).roundToInt().coerceAtLeast(40)
            val totalFrames = (clipDurationMs / intervalMs).toInt().coerceIn(2, MAX_STREAM_FRAMES)

            var emitted = 0
            for (f in 0 until totalFrames) {
                val relMs = ((f.toLong() * clipDurationMs) / totalFrames).toInt()
                val timeUs = (safeStartMs + relMs) * 1000L
                val rawFrame = decodeRetrieverFrameAt(retriever, timeUs) ?: continue
                val keepGoing = try {
                    onFrame(rawFrame, relMs)
                } finally {
                    runCatching { rawFrame.recycle() }
                }
                emitted++
                if (!keepGoing) break
            }
            if (emitted > 0) clipDurationMs else 0L
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    @Suppress("DEPRECATION")
    private fun probeGifDurationMs(file: File): Long = runCatching {
        val movie = FileInputStream(file).use { Movie.decodeStream(it) } ?: return 0L
        movie.duration().takeIf { it > 0 }?.toLong() ?: 2_000L
    }.getOrDefault(0L)

    /**
     * Streams animated GIF frames using a SINGLE reusable raw `Bitmap` + `Canvas` (zero per-frame allocations!).
     */
    @Suppress("DEPRECATION")
    private fun streamGifFrames(
        file: File,
        startMs: Long,
        maxDurationMs: Long,
        targetFps: Int,
        onFrame: (Bitmap, Int) -> Boolean
    ): Long {
        var rawBmp: Bitmap? = null
        return try {
            val movie = FileInputStream(file).use { Movie.decodeStream(it) } ?: return 0L
            val w = movie.width()
            val h = movie.height()
            if (w <= 0 || h <= 0) return 0L

            val rawDuration = movie.duration().takeIf { it > 0 } ?: 2_000
            val clipDurationMs = min(
                maxDurationMs.coerceIn(300L, MAX_ANIM_DURATION_MS),
                max(400, rawDuration).toLong()
            )
            val effFps = targetFps.coerceIn(1, 20)
            val intervalMs = (1000.0 / effFps).roundToInt().coerceAtLeast(50)
            val totalFrames = (clipDurationMs / intervalMs).toInt().coerceIn(2, MAX_STREAM_FRAMES)

            rawBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val gifCanvas = Canvas(rawBmp)

            for (i in 0 until totalFrames) {
                val relMs = i * intervalMs
                if (relMs >= clipDurationMs) break
                gifCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                val movieTime = ((startMs.toInt() + relMs) % max(1, rawDuration))
                movie.setTime(movieTime)
                movie.draw(gifCanvas, 0f, 0f)
                if (!onFrame(rawBmp, relMs)) break
            }
            clipDurationMs
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { rawBmp?.recycle() }
        }
    }

    /**
     * Draws [source] into the reusable 512×512 [target] via [canvas] without allocating a new `Bitmap`.
     */
    private fun drawFrameInto512(
        source: Bitmap,
        target: Bitmap,
        canvas: Canvas,
        paint: Paint,
        matrix: Matrix,
        fitMode: FitMode,
        isOpaqueVideo: Boolean,
        caption: String,
        captionColor: Int
    ) {
        val srcW = source.width.toFloat().coerceAtLeast(1f)
        val srcH = source.height.toFloat().coerceAtLeast(1f)

        matrix.reset()
        when (fitMode) {
            FitMode.STRETCH -> {
                matrix.postScale(STICKER_SIZE / srcW, STICKER_SIZE / srcH)
            }
            FitMode.CONTAIN -> {
                val scale = min(STICKER_SIZE / srcW, STICKER_SIZE / srcH)
                val dx = (STICKER_SIZE - srcW * scale) / 2f
                val dy = (STICKER_SIZE - srcH * scale) / 2f
                matrix.postScale(scale, scale)
                matrix.postTranslate(dx, dy)
            }
            FitMode.CROP, FitMode.CIRCLE -> {
                val scale = max(STICKER_SIZE / srcW, STICKER_SIZE / srcH)
                val dx = (STICKER_SIZE - srcW * scale) / 2f
                val dy = (STICKER_SIZE - srcH * scale) / 2f
                matrix.postScale(scale, scale)
                matrix.postTranslate(dx, dy)
            }
        }

        val needsAlpha = when (fitMode) {
            FitMode.CIRCLE -> true
            FitMode.CONTAIN -> true
            FitMode.CROP, FitMode.STRETCH -> !isOpaqueVideo && source.hasAlpha()
        }

        paint.shader = null
        if (fitMode == FitMode.CIRCLE) {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            shader.setLocalMatrix(matrix)
            paint.shader = shader
            val radius = STICKER_SIZE / 2f
            canvas.drawCircle(radius, radius, radius, paint)
            paint.shader = null
        } else {
            if (needsAlpha) {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            } else {
                canvas.drawColor(Color.BLACK)
            }
            canvas.drawBitmap(source, matrix, paint)
        }

        if (caption.isNotBlank()) {
            drawMemeCaption(canvas, caption.trim(), captionColor)
        }
        target.setHasAlpha(needsAlpha)
    }

    private fun frameBitmap512(
        source: Bitmap,
        fitMode: FitMode,
        isOpaqueVideo: Boolean,
        caption: String,
        captionColor: Int
    ): Bitmap {
        val target = Bitmap.createBitmap(STICKER_SIZE, STICKER_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(target)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val matrix = Matrix()
        drawFrameInto512(
            source = source,
            target = target,
            canvas = canvas,
            paint = paint,
            matrix = matrix,
            fitMode = fitMode,
            isOpaqueVideo = isOpaqueVideo,
            caption = caption,
            captionColor = captionColor
        )
        return target
    }

    /**
     * Compact non-JNI streaming fallback in case native `.so` is unavailable on a non-ARM emulator.
     */
    private fun encodeAnimatedFallbackWithoutJni(
        videoFile: File,
        packName: String,
        author: String,
        opts: StickerOptions,
        onLog: ((String) -> Unit)?
    ): EncodedSticker {
        val payloadBudget = if (opts.highQuality) HIGH_QUALITY_PAYLOAD_BYTES else STANDARD_ANIMATED_PAYLOAD_BYTES
        val requestedMaxMs = opts.durationMs.coerceIn(300L, MAX_ANIM_DURATION_MS)
        val startMs = opts.startMs.coerceAtLeast(0L)
        val framedBmp = Bitmap.createBitmap(STICKER_SIZE, STICKER_SIZE, Bitmap.Config.ARGB_8888)
        val framedCanvas = Canvas(framedBmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val matrix = Matrix()

        try {
            val steps = arrayOf(15 to 70, 12 to 45, 10 to 28, 6 to 16, 3 to 8)
            for (idx in steps.indices) {
                val (fps, quality) = steps[idx]
                val isLast = idx == steps.lastIndex
                val frames = ArrayList<Pair<ByteArray, Int>>()
                val timestamps = ArrayList<Int>()
                var anyAlpha = false
                var runningBytes = 256
                var exceeded = false

                val push: (Bitmap, Int, Boolean) -> Boolean = { rawBmp, tsMs, opaque ->
                    drawFrameInto512(
                        source = rawBmp,
                        target = framedBmp,
                        canvas = framedCanvas,
                        paint = paint,
                        matrix = matrix,
                        fitMode = opts.fitMode,
                        isOpaqueVideo = opaque,
                        caption = opts.caption,
                        captionColor = opts.captionColor
                    )
                    val single = compressSingleWebpFallback(framedBmp, quality)
                    val bit = extractFrameBitstream(single)
                    if (bit != null) {
                        if (bit.hasAlpha) anyAlpha = true
                        frames.add(bit.bytes to tsMs)
                        timestamps.add(tsMs)
                        runningBytes += bit.bytes.size + 24
                        if (!isLast && runningBytes > payloadBudget) {
                            exceeded = true
                        }
                    }
                    !exceeded
                }

                val clipMs = if (isGifFileHeader(videoFile)) {
                    streamGifFrames(videoFile, startMs, requestedMaxMs, fps) { b, t -> push(b, t, false) }
                } else {
                    HardwareVideoFrameDecoder.streamSequentialFrames(
                        videoFile = videoFile,
                        startMs = startMs,
                        maxDurationMs = requestedMaxMs,
                        targetFps = fps,
                        maxFrames = MAX_STREAM_FRAMES
                    ) { b, t -> push(b, t, true) }?.clipDurationMs
                        ?: streamRetrieverFrames(videoFile, startMs, requestedMaxMs, fps) { b, t -> push(b, t, true) }
                }

                if (exceeded) continue
                if (frames.size == 1) {
                    return createVideoFrameSticker(videoFile, packName, author, opts, onLog)
                }
                if (frames.size < 2) break

                val body = ByteArrayOutputStream(runningBytes + 512)
                body.write("WEBP".toByteArray(Charsets.US_ASCII))
                val vp8x = ByteArray(10)
                vp8x[0] = (0x02 or 0x08 or (if (anyAlpha) 0x10 else 0)).toByte()
                writeUInt24LE(vp8x, 4, STICKER_SIZE - 1)
                writeUInt24LE(vp8x, 7, STICKER_SIZE - 1)
                writeChunk(body, "VP8X", vp8x)
                writeChunk(body, "ANIM", byteArrayOf(0, 0, 0, 0, 0, 0))

                var totalAnimMs = 0L
                val defaultDelay = (1000 / fps).coerceAtLeast(33)
                for (i in frames.indices) {
                    val (chunkBytes, curTs) = frames[i]
                    val nextTs = if (i + 1 < frames.size) timestamps[i + 1] else max(clipMs.toInt(), curTs + defaultDelay)
                    val delay = (nextTs - curTs).coerceIn(20, 5000)
                    totalAnimMs += delay
                    val header = ByteArray(16)
                    writeUInt24LE(header, 6, STICKER_SIZE - 1)
                    writeUInt24LE(header, 9, STICKER_SIZE - 1)
                    writeUInt24LE(header, 12, delay)
                    header[15] = if (anyAlpha) 0x03 else 0x02
                    val anmf = ByteArray(16 + chunkBytes.size)
                    System.arraycopy(header, 0, anmf, 0, 16)
                    System.arraycopy(chunkBytes, 0, anmf, 16, chunkBytes.size)
                    writeChunk(body, "ANMF", anmf)
                }
                writeChunk(body, "EXIF", buildExifPayload(packName, author, opts.soundSha256Base64))
                val muxed = wrapRiff(body.toByteArray())
                if (muxed.size <= payloadBudget + 32_768 || isLast) {
                    onLog?.invoke("Figurinha 512×512 pronta: ${muxed.size / 1024} KB (${frames.size} quadros @ $fps fps)")
                    return EncodedSticker(muxed, true, totalAnimMs, frames.size)
                }
            }
            throw IllegalStateException("Não foi possível comprimir a figurinha animada.")
        } finally {
            runCatching { framedBmp.recycle() }
        }
    }

    /**
     * Reads the `sound-sha256` tag from a WebP sticker's EXIF block (returns null if absent).
     */
    @JvmStatic
    fun readSoundSha256FromWebp(webpFile: File): String? {
        if (!webpFile.exists() || webpFile.length() < 40L || webpFile.length() > 2_000_000L) return null
        return runCatching {
            val data = webpFile.readBytes()
            if (data.size < 30) return@runCatching null
            var offset = 12
            while (offset + 8 <= data.size) {
                val type = String(data, offset, 4, Charsets.US_ASCII)
                val size = readUInt32LE(data, offset + 4)
                if (size < 0 || offset + 8 + size > data.size) break
                if (type == "EXIF" && size > 24) {
                    val bodyStart = offset + 8
                    val jsonLen = readUInt32LE(data, bodyStart + 14)
                    if (jsonLen in 2..(size - 22)) {
                        val jsonStr = String(data, bodyStart + 22, jsonLen, Charsets.UTF_8)
                        val obj = JSONObject(jsonStr)
                        val sha = obj.optString("sound-sha256", "").trim()
                        if (sha.isNotEmpty()) return@runCatching sha
                    }
                }
                offset += 8 + size + (size and 1)
            }
            null
        }.getOrNull()
    }

    /**
     * Re-tags an existing WebP sticker with the `sound-sha256` hash of the Ogg/Opus audio file
     * and the 🔊 emoji in its EXIF block.
     */
    @JvmStatic
    fun tagSoundSticker(
        webpBytes: ByteArray,
        oggBytes: ByteArray,
        packName: String,
        author: String
    ): ByteArray {
        val sha256 = MessageDigest.getInstance("SHA-256").digest(oggBytes)
        val soundSha = Base64.encodeToString(sha256, Base64.NO_WRAP)
        return injectWhatsAppExif(webpBytes, packName, author, soundSha)
    }

    private fun setRetrieverDataSource(retriever: MediaMetadataRetriever, file: File) {
        if (file.exists()) {
            try {
                FileInputStream(file).use { fis ->
                    retriever.setDataSource(fis.fd)
                }
                return
            } catch (_: Throwable) {
            }
        }
        retriever.setDataSource(file.absolutePath)
    }

    private fun decodeRetrieverFrameAt(retriever: MediaMetadataRetriever, timeUs: Long): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            runCatching {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                    1024,
                    1024
                )
            }.getOrNull()?.let { return it }
        }
        return runCatching {
            retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }.getOrNull()
    }

    private fun isGifFileHeader(file: File): Boolean {
        if (!file.exists() || file.length() < 6) return false
        return runCatching {
            val header = ByteArray(6)
            FileInputStream(file).use { it.read(header) }
            val magic = String(header, Charsets.US_ASCII)
            magic.startsWith("GIF87a") || magic.startsWith("GIF89a")
        }.getOrDefault(false)
    }

    private fun decodeOrientedBitmap(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / sample > 1536 || bounds.outHeight / sample > 1536) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null

        val orientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val rotation = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (rotation == 0f) return decoded

        val matrix = Matrix().apply { postRotate(rotation) }
        val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (rotated !== decoded) decoded.recycle()
        return rotated
    }

    private fun drawMemeCaption(canvas: Canvas, text: String, fillColor: Int) {
        val maxWidth = STICKER_SIZE - 32f
        val maxLines = 3
        val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }

        var chosenSize = 56f
        var chosenLines: List<String> = listOf(text)
        var size = 60f
        while (size >= 26f) {
            basePaint.textSize = size
            val wrapped = wrapTextToWidth(text, basePaint, maxWidth)
            if (wrapped.size <= maxLines) {
                chosenSize = size
                chosenLines = wrapped
                break
            }
            size -= 4f
            if (size < 26f) {
                chosenSize = 26f
                chosenLines = wrapped.take(maxLines)
            }
        }

        basePaint.textSize = chosenSize
        val lineHeight = chosenSize * 1.14f
        val bottomY = STICKER_SIZE - 20f
        val strokeColor = if (fillColor == Color.parseColor("#111111") || fillColor == Color.BLACK) {
            Color.WHITE
        } else {
            Color.BLACK
        }

        val strokePaint = Paint(basePaint).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(5f, chosenSize * 0.18f)
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            color = strokeColor
        }
        val fillPaint = Paint(basePaint).apply {
            style = Paint.Style.FILL
            color = fillColor
        }

        val centerX = STICKER_SIZE / 2f
        for (i in chosenLines.indices) {
            val line = chosenLines[i]
            val y = bottomY - (chosenLines.size - 1 - i) * lineHeight
            canvas.drawText(line, centerX, y, strokePaint)
            canvas.drawText(line, centerX, y, fillPaint)
        }
    }

    private fun wrapTextToWidth(text: String, paint: Paint, maxWidth: Float): List<String> {
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val lines = ArrayList<String>()
        var current = ""
        for (word in words) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (paint.measureText(candidate) <= maxWidth) {
                current = candidate
            } else {
                if (current.isNotEmpty()) {
                    lines.add(current)
                }
                current = word
            }
        }
        if (current.isNotEmpty()) lines.add(current)
        return lines
    }

    private fun compressSingleWebpFallback(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream(32_768)
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        bitmap.compress(format, quality, out)
        return out.toByteArray()
    }

    private class FrameBitstream(val bytes: ByteArray, val hasAlpha: Boolean)

    private fun extractFrameBitstream(singleWebp: ByteArray): FrameBitstream? {
        if (singleWebp.size < 20) return null
        val out = ByteArrayOutputStream(singleWebp.size + 4)
        var hasAlpha = false
        var hasImage = false
        var offset = 12
        while (offset + 8 <= singleWebp.size) {
            val fourCc = String(singleWebp, offset, 4, Charsets.US_ASCII)
            val chunkSize = readUInt32LE(singleWebp, offset + 4)
            if (chunkSize < 0) break
            val payloadEnd = offset + 8 + chunkSize
            if (payloadEnd > singleWebp.size) break

            if (fourCc == "ALPH") {
                hasAlpha = true
            } else if (fourCc == "VP8L" && chunkSize >= 5) {
                val flagsByte = singleWebp[offset + 8 + 4].toInt() and 0xFF
                if ((flagsByte and 0x10) != 0) hasAlpha = true
            }
            if (fourCc == "VP8 " || fourCc == "VP8L") hasImage = true
            if (fourCc == "ALPH" || fourCc == "VP8 " || fourCc == "VP8L") {
                out.write(singleWebp, offset, 8 + chunkSize)
                if ((chunkSize and 1) == 1) {
                    out.write(0)
                }
            }
            offset = payloadEnd + (chunkSize and 1)
        }
        if (!hasImage || out.size() == 0) return null
        return FrameBitstream(out.toByteArray(), hasAlpha)
    }

    @JvmStatic
    @JvmOverloads
    fun injectWhatsAppExif(
        webp: ByteArray,
        packName: String,
        author: String,
        soundSha256Base64: String? = null
    ): ByteArray {
        if (webp.size < 20) return webp
        val chunks = ArrayList<ByteArray>()
        var hasVp8x = false
        var hasAlpha = false
        var offset = 12
        while (offset + 8 <= webp.size) {
            val type = String(webp, offset, 4, Charsets.US_ASCII)
            val size = readUInt32LE(webp, offset + 4)
            if (size < 0) break
            val payloadEnd = offset + 8 + size
            if (payloadEnd > webp.size) break
            if (type == "ALPH") hasAlpha = true
            if (type == "VP8L" && size >= 5) {
                val flagsByte = webp[offset + 8 + 4].toInt() and 0xFF
                if ((flagsByte and 0x10) != 0) hasAlpha = true
            }
            if (type == "VP8X") hasVp8x = true
            if (type != "EXIF") {
                val paddedLen = 8 + size + (size and 1)
                val chunkBytes = ByteArray(paddedLen)
                System.arraycopy(webp, offset, chunkBytes, 0, 8 + size)
                chunks.add(chunkBytes)
            }
            offset = payloadEnd + (size and 1)
        }

        if (chunks.isEmpty()) return webp

        val body = ByteArrayOutputStream(webp.size + 512)
        body.write("WEBP".toByteArray(Charsets.US_ASCII))

        if (!hasVp8x) {
            val vp8x = ByteArray(10)
            vp8x[0] = (0x08 or (if (hasAlpha) 0x10 else 0)).toByte()
            writeUInt24LE(vp8x, 4, STICKER_SIZE - 1)
            writeUInt24LE(vp8x, 7, STICKER_SIZE - 1)
            writeChunk(body, "VP8X", vp8x)
        } else {
            chunks[0][8] = (chunks[0][8].toInt() or 0x08).toByte()
        }

        for (c in chunks) body.write(c)
        writeChunk(body, "EXIF", buildExifPayload(packName, author, soundSha256Base64))

        return wrapRiff(body.toByteArray())
    }

    private fun buildExifPayload(
        packName: String,
        author: String,
        soundSha256Base64: String? = null
    ): ByteArray {
        val emoji = if (!soundSha256Base64.isNullOrBlank()) "🔊" else "✨"
        val json = JSONObject().apply {
            put("sticker-pack-id", UUID.randomUUID().toString())
            put("sticker-pack-name", packName.ifBlank { "WA-NI-ULTRA" })
            put("sticker-pack-publisher", author.ifBlank { "@NickC137" })
            put("emojis", JSONArray().put(emoji))
            if (!soundSha256Base64.isNullOrBlank()) {
                put("sound-sha256", soundSha256Base64)
            }
        }.toString().toByteArray(Charsets.UTF_8)

        val tiff = byteArrayOf(
            0x49, 0x49, 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00,
            0x01, 0x00, 0x41, 0x57, 0x07, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0x16, 0x00, 0x00, 0x00
        )
        ByteBuffer.wrap(tiff, 14, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(json.size)

        val out = ByteArray(tiff.size + json.size)
        System.arraycopy(tiff, 0, out, 0, tiff.size)
        System.arraycopy(json, 0, out, tiff.size, json.size)
        return out
    }

    private fun writeChunk(out: ByteArrayOutputStream, fourCc: String, payload: ByteArray) {
        out.write(fourCc.toByteArray(Charsets.US_ASCII))
        val sizeBytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(payload.size).array()
        out.write(sizeBytes)
        out.write(payload)
        if ((payload.size and 1) == 1) out.write(0)
    }

    private fun wrapRiff(webpBody: ByteArray): ByteArray {
        val out = ByteArray(8 + webpBody.size)
        System.arraycopy("RIFF".toByteArray(Charsets.US_ASCII), 0, out, 0, 4)
        ByteBuffer.wrap(out, 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(webpBody.size)
        System.arraycopy(webpBody, 0, out, 8, webpBody.size)
        return out
    }

    private fun readUInt32LE(data: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int

    private fun writeUInt24LE(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value shr 8) and 0xFF).toByte()
        target[offset + 2] = ((value shr 16) and 0xFF).toByte()
    }
}
