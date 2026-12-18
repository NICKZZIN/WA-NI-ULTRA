package com.wmods.wppenhacer.utils

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Hardware-accelerated sequential video frame decoder.
 *
 * Primary path: direct `MediaCodec` YUV_420_888 `Image` + native C++ `-O3` YUV→RGBA scaler/rotator
 * (zero EGL context, zero `SurfaceTexture` deadlock, zero `glReadPixels` GPU stall, strict monotonic PTS).
 * Secondary fallback: offscreen `EGL14` + `GLES20` PBuffer (for 10-bit HDR or surface-only codecs)
 * with fast timeout abort and strict monotonic PTS.
 *
 * Streams frames sequentially into a SINGLE reusable `Bitmap` (zero `List<Bitmap>` accumulation in RAM!),
 * supporting smooth FPS and full 60-second clips inside WhatsApp's 256 MB Java heap without risking OOM,
 * and anchoring timestamps to `ptsUs - startUs` (`PTS - STARTPTS`) for 0ms A/V sync drift.
 */
object HardwareVideoFrameDecoder {

    class StreamResult(
        val frameCount: Int,
        val clipDurationMs: Long,
        val sourceDurationMs: Long,
        val decoderMode: String = "YUV"
    )

    fun probeVideoDurationMs(videoFile: File): Long {
        if (!videoFile.exists() || videoFile.length() < 64L) return 0L
        val extractor = MediaExtractor()
        return try {
            FileInputStream(videoFile).use { fis -> extractor.setDataSource(fis.fd) }
            var bestUs = 0L
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    val dur = getLongSafe(fmt, MediaFormat.KEY_DURATION, 0L)
                    if (dur > bestUs) bestUs = dur
                }
            }
            (bestUs / 1000L).coerceAtLeast(0L)
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Decodes [videoFile] sequentially from [startMs] for up to [maxDurationMs] at [targetFps],
     * reusing a single [Bitmap] across all frames and invoking [onFrame] with `(reusableRawBitmap, ptsFromStartMs)`.
     *
     * Tries the zero-EGL direct `MediaCodec` YUV_420_888 `Image` path first, and falls back to the
     * `EGL14`/`GLES20` PBuffer path only if the codec requires Surface output (e.g. 10-bit HDR).
     */
    fun streamSequentialFrames(
        videoFile: File,
        startMs: Long,
        maxDurationMs: Long,
        targetFps: Int,
        maxFrames: Int,
        onLog: ((String) -> Unit)? = null,
        onFrame: (rawBitmap: Bitmap, timestampMs: Int) -> Boolean
    ): StreamResult? {
        if (!videoFile.exists() || videoFile.length() < 64L) return null

        if (NativeWebpBridge.ensureLoaded()) {
            var emittedAny = false
            val directRes = streamDirectYuvFrames(
                videoFile = videoFile,
                startMs = startMs,
                maxDurationMs = maxDurationMs,
                targetFps = targetFps,
                maxFrames = maxFrames,
                onLog = onLog
            ) { bmp, ts ->
                emittedAny = true
                onFrame(bmp, ts)
            }
            if (directRes != null) return directRes
            // If frames were already pushed into the caller's native cache before failing mid-stream,
            // return null so the caller resets the cache cleanly before any fallback.
            if (emittedAny) return null
        }

        return streamGlFrames(
            videoFile = videoFile,
            startMs = startMs,
            maxDurationMs = maxDurationMs,
            targetFps = targetFps,
            maxFrames = maxFrames,
            onLog = onLog,
            onFrame = onFrame
        )
    }

    /**
     * Zero-EGL direct `MediaCodec` YUV_420_888 `Image` decoder + native C++ `-O3` YUV→RGBA conversion.
     */
    private fun streamDirectYuvFrames(
        videoFile: File,
        startMs: Long,
        maxDurationMs: Long,
        targetFps: Int,
        maxFrames: Int,
        onLog: ((String) -> Unit)?,
        onFrame: (rawBitmap: Bitmap, timestampMs: Int) -> Boolean
    ): StreamResult? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var reusableRawBmp: Bitmap? = null

        return try {
            FileInputStream(videoFile).use { fis ->
                extractor.setDataSource(fis.fd)
            }

            var videoTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    videoTrackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            if (videoTrackIndex < 0 || trackFormat == null) return null

            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return null
            val rawWidth = getIntSafe(trackFormat, MediaFormat.KEY_WIDTH, 512).coerceAtLeast(16)
            val rawHeight = getIntSafe(trackFormat, MediaFormat.KEY_HEIGHT, 512).coerceAtLeast(16)
            val rotation = getIntSafe(trackFormat, MediaFormat.KEY_ROTATION, 0)
            val durationUs = getLongSafe(trackFormat, MediaFormat.KEY_DURATION, 0L)

            val (outW, outH) = computeOutputSize(rawWidth, rawHeight, rotation)

            val startUs = (startMs.coerceAtLeast(0L)) * 1000L
            val requestedDurUs = (maxDurationMs.coerceAtLeast(300L)) * 1000L
            val endUs = if (durationUs > startUs + 150_000L) {
                min(durationUs, startUs + requestedDurUs)
            } else {
                startUs + requestedDurUs
            }

            val clampedFps = targetFps.coerceIn(1, 30)
            val stepUs = (1_000_000.0 / clampedFps).roundToLong().coerceAtLeast(30_000L)

            extractor.selectTrack(videoTrackIndex)
            if (startUs > 0L) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            trackFormat.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )

            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(trackFormat, null, null, 0)
            decoder.start()

            val outRgbaBuf = ByteBuffer.allocateDirect(outW * outH * 4).order(ByteOrder.nativeOrder())
            reusableRawBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var nextWantedUs = startUs
            var anchorOriginUs = -1L
            var lastAcceptedUs = -1L
            var emittedFrames = 0
            var consecutiveIdlePolls = 0

            while (!outputDone && emittedFrames < maxFrames) {
                if (!inputDone) {
                    val inBufIdx = decoder.dequeueInputBuffer(8_000L)
                    if (inBufIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inBufIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            val sampleTimeUs = extractor.sampleTime
                            val sampleFlags = extractor.sampleFlags
                            if (sampleSize < 0 || (sampleTimeUs > endUs + 150_000L && anchorOriginUs >= 0L)) {
                                decoder.queueInputBuffer(
                                    inBufIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val codecFlags = if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                                } else {
                                    0
                                }
                                decoder.queueInputBuffer(
                                    inBufIdx,
                                    0,
                                    sampleSize,
                                    sampleTimeUs.coerceAtLeast(0L),
                                    codecFlags
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        consecutiveIdlePolls++
                        if (consecutiveIdlePolls > 350) {
                            onLog?.invoke("Decoder YUV atingiu limite de espera; alternando para EGL...")
                            return null
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        consecutiveIdlePolls = 0
                    }
                    outIdx >= 0 -> {
                        consecutiveIdlePolls = 0
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val ptsUs = bufferInfo.presentationTimeUs

                        val isMonotonic = lastAcceptedUs < 0L || ptsUs > lastAcceptedUs
                        val shouldExtract = bufferInfo.size > 0 &&
                            isMonotonic &&
                            ptsUs >= (startUs - 12_000L) &&
                            ptsUs <= (endUs + 35_000L) &&
                            (anchorOriginUs < 0L || ptsUs >= nextWantedUs - (stepUs / 3))

                        if (shouldExtract) {
                            val image = runCatching { decoder.getOutputImage(outIdx) }.getOrNull()
                            if (image == null || image.format != ImageFormat.YUV_420_888 || image.planes.size < 3) {
                                runCatching { image?.close() }
                                decoder.releaseOutputBuffer(outIdx, false)
                                if (emittedFrames == 0) {
                                    onLog?.invoke("Codec não forneceu YUV_420_888 direto; usando EGL...")
                                    return null
                                }
                                continue
                            }

                            var convertedOk = false
                            try {
                                val planes = image.planes
                                val yPlane = planes[0]
                                val uPlane = planes[1]
                                val vPlane = planes[2]
                                val yBuf = if (yPlane.buffer.position() == 0) yPlane.buffer else yPlane.buffer.slice()
                                val uBuf = if (uPlane.buffer.position() == 0) uPlane.buffer else uPlane.buffer.slice()
                                val vBuf = if (vPlane.buffer.position() == 0) vPlane.buffer else vPlane.buffer.slice()
                                val crop = image.cropRect
                                if (yBuf.isDirect && uBuf.isDirect && vBuf.isDirect &&
                                    uPlane.rowStride == vPlane.rowStride &&
                                    uPlane.pixelStride == vPlane.pixelStride &&
                                    crop.width() > 0 && crop.height() > 0
                                ) {
                                    outRgbaBuf.rewind()
                                    convertedOk = NativeWebpBridge.nativeYuv420ToRgba(
                                        yBuf = yBuf,
                                        uBuf = uBuf,
                                        vBuf = vBuf,
                                        yRowStride = yPlane.rowStride,
                                        yPixelStride = yPlane.pixelStride,
                                        uvRowStride = uPlane.rowStride,
                                        uvPixelStride = uPlane.pixelStride,
                                        cropLeft = crop.left,
                                        cropTop = crop.top,
                                        cropWidth = crop.width(),
                                        cropHeight = crop.height(),
                                        rotation = rotation,
                                        outRgbaBuf = outRgbaBuf,
                                        outW = outW,
                                        outH = outH
                                    )
                                }
                            } finally {
                                runCatching { image.close() }
                                decoder.releaseOutputBuffer(outIdx, false)
                            }

                            if (!convertedOk) {
                                if (emittedFrames == 0) return null
                                continue
                            }

                            outRgbaBuf.rewind()
                            reusableRawBmp.copyPixelsFromBuffer(outRgbaBuf)

                            if (anchorOriginUs < 0L) {
                                anchorOriginUs = if (kotlin.math.abs(ptsUs - startUs) <= 250_000L) {
                                    min(startUs, ptsUs)
                                } else {
                                    ptsUs
                                }
                                nextWantedUs = ptsUs + stepUs
                            } else {
                                while (nextWantedUs <= ptsUs + (stepUs / 4)) {
                                    nextWantedUs += stepUs
                                }
                            }
                            lastAcceptedUs = ptsUs
                            val ptsFromStartMs = (((ptsUs - anchorOriginUs) + 500L) / 1000L)
                                .coerceAtLeast(0L)
                                .toInt()
                            if (!onFrame(reusableRawBmp, ptsFromStartMs)) {
                                return null
                            }
                            emittedFrames++
                        } else {
                            decoder.releaseOutputBuffer(outIdx, false)
                        }

                        if (isEos || (anchorOriginUs >= 0L && ptsUs >= endUs)) {
                            outputDone = true
                        }
                    }
                }
            }

            if (emittedFrames < 1) return null

            val naturalSpanMs = if (lastAcceptedUs > anchorOriginUs && anchorOriginUs >= 0L) {
                ((lastAcceptedUs - anchorOriginUs + stepUs) / 1000L)
            } else {
                ((endUs - startUs) / 1000L)
            }.coerceIn(250L, maxDurationMs)

            StreamResult(
                frameCount = emittedFrames,
                clipDurationMs = naturalSpanMs,
                sourceDurationMs = (durationUs / 1000L).coerceAtLeast(naturalSpanMs),
                decoderMode = "YUV"
            )
        } catch (t: Throwable) {
            onLog?.invoke("Decoder YUV direto indisponível (${t.javaClass.simpleName}); tentando EGL...")
            null
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
            runCatching { reusableRawBmp?.recycle() }
        }
    }

    /**
     * Secondary GPU `EGL14` + `GLES20` PBuffer decoder with fast-fail timeout and strict monotonic PTS.
     */
    private fun streamGlFrames(
        videoFile: File,
        startMs: Long,
        maxDurationMs: Long,
        targetFps: Int,
        maxFrames: Int,
        onLog: ((String) -> Unit)?,
        onFrame: (rawBitmap: Bitmap, timestampMs: Int) -> Boolean
    ): StreamResult? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var glSurface: OffscreenGlSurface? = null
        var reusableRawBmp: Bitmap? = null

        return try {
            FileInputStream(videoFile).use { fis ->
                extractor.setDataSource(fis.fd)
            }

            var videoTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    videoTrackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            if (videoTrackIndex < 0 || trackFormat == null) return null

            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return null
            val rawWidth = getIntSafe(trackFormat, MediaFormat.KEY_WIDTH, 512).coerceAtLeast(16)
            val rawHeight = getIntSafe(trackFormat, MediaFormat.KEY_HEIGHT, 512).coerceAtLeast(16)
            val rotation = getIntSafe(trackFormat, MediaFormat.KEY_ROTATION, 0)
            val durationUs = getLongSafe(trackFormat, MediaFormat.KEY_DURATION, 0L)

            val (outW, outH) = computeOutputSize(rawWidth, rawHeight, rotation)

            val startUs = (startMs.coerceAtLeast(0L)) * 1000L
            val requestedDurUs = (maxDurationMs.coerceAtLeast(300L)) * 1000L
            val endUs = if (durationUs > startUs + 150_000L) {
                min(durationUs, startUs + requestedDurUs)
            } else {
                startUs + requestedDurUs
            }

            val clampedFps = targetFps.coerceIn(1, 30)
            val stepUs = (1_000_000.0 / clampedFps).roundToLong().coerceAtLeast(30_000L)

            extractor.selectTrack(videoTrackIndex)
            if (startUs > 0L) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            glSurface = OffscreenGlSurface(outW, outH)
            reusableRawBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(trackFormat, glSurface.surface, null, 0)
            decoder.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var nextWantedUs = startUs
            var anchorOriginUs = -1L
            var lastAcceptedUs = -1L
            var emittedFrames = 0
            var consecutiveTimeouts = 0
            var consecutiveIdlePolls = 0

            while (!outputDone && emittedFrames < maxFrames) {
                if (!inputDone) {
                    val inBufIdx = decoder.dequeueInputBuffer(8_000L)
                    if (inBufIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inBufIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            val sampleTimeUs = extractor.sampleTime
                            val sampleFlags = extractor.sampleFlags
                            if (sampleSize < 0 || (sampleTimeUs > endUs + 150_000L && anchorOriginUs >= 0L)) {
                                decoder.queueInputBuffer(
                                    inBufIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val codecFlags = if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                                } else {
                                    0
                                }
                                decoder.queueInputBuffer(
                                    inBufIdx,
                                    0,
                                    sampleSize,
                                    sampleTimeUs.coerceAtLeast(0L),
                                    codecFlags
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        consecutiveIdlePolls++
                        if (consecutiveIdlePolls > 350) {
                            onLog?.invoke("Decoder EGL atingiu limite de espera.")
                            return null
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        consecutiveIdlePolls = 0
                    }
                    outIdx >= 0 -> {
                        consecutiveIdlePolls = 0
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val ptsUs = bufferInfo.presentationTimeUs

                        val isMonotonic = lastAcceptedUs < 0L || ptsUs > lastAcceptedUs
                        val shouldRender = bufferInfo.size > 0 &&
                            isMonotonic &&
                            ptsUs >= (startUs - 12_000L) &&
                            ptsUs <= (endUs + 35_000L) &&
                            (anchorOriginUs < 0L || ptsUs >= nextWantedUs - (stepUs / 3))

                        decoder.releaseOutputBuffer(outIdx, shouldRender)

                        if (shouldRender) {
                            if (glSurface.awaitNewImage(450L)) {
                                consecutiveTimeouts = 0
                                glSurface.drawIntoBitmap(reusableRawBmp)

                                if (anchorOriginUs < 0L) {
                                    anchorOriginUs = if (kotlin.math.abs(ptsUs - startUs) <= 250_000L) {
                                        min(startUs, ptsUs)
                                    } else {
                                        ptsUs
                                    }
                                    nextWantedUs = ptsUs + stepUs
                                } else {
                                    while (nextWantedUs <= ptsUs + (stepUs / 4)) {
                                        nextWantedUs += stepUs
                                    }
                                }
                                lastAcceptedUs = ptsUs
                                val ptsFromStartMs = (((ptsUs - anchorOriginUs) + 500L) / 1000L)
                                    .coerceAtLeast(0L)
                                    .toInt()
                                if (!onFrame(reusableRawBmp, ptsFromStartMs)) {
                                    return null
                                }
                                emittedFrames++
                            } else {
                                consecutiveTimeouts++
                                if (consecutiveTimeouts >= 2) {
                                    onLog?.invoke("SurfaceTexture EGL sem resposta (2 timeouts); abortando rápido.")
                                    return null
                                }
                            }
                        }

                        if (isEos || (anchorOriginUs >= 0L && ptsUs >= endUs)) {
                            outputDone = true
                        }
                    }
                }
            }

            if (emittedFrames < 1) return null

            val naturalSpanMs = if (lastAcceptedUs > anchorOriginUs && anchorOriginUs >= 0L) {
                ((lastAcceptedUs - anchorOriginUs + stepUs) / 1000L)
            } else {
                ((endUs - startUs) / 1000L)
            }.coerceIn(250L, maxDurationMs)

            StreamResult(
                frameCount = emittedFrames,
                clipDurationMs = naturalSpanMs,
                sourceDurationMs = (durationUs / 1000L).coerceAtLeast(naturalSpanMs),
                decoderMode = "EGL"
            )
        } catch (t: Throwable) {
            onLog?.invoke("Falha no decoder EGL (${t.javaClass.simpleName}: ${t.message ?: "sem detalhes"})")
            null
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { glSurface?.release() }
            runCatching { extractor.release() }
            runCatching { reusableRawBmp?.recycle() }
        }
    }

    private fun computeOutputSize(rawWidth: Int, rawHeight: Int, rotation: Int): Pair<Int, Int> {
        val displayW = if (rotation == 90 || rotation == 270) rawHeight else rawWidth
        val displayH = if (rotation == 90 || rotation == 270) rawWidth else rawHeight
        val minSide = min(displayW, displayH).coerceAtLeast(1)
        val maxSide = max(displayW, displayH).coerceAtLeast(1)
        var scale = 1.0f
        if (maxSide > 896) {
            scale = 896f / maxSide.toFloat()
        }
        if (minSide * scale < 512f && minSide >= 512) {
            scale = 512f / minSide.toFloat()
        }
        val outW = (displayW * scale).toInt().coerceIn(64, 1024) and 0x7FFFFFFE
        val outH = (displayH * scale).toInt().coerceIn(64, 1024) and 0x7FFFFFFE
        return outW to outH
    }

    private fun getIntSafe(fmt: MediaFormat, key: String, fallback: Int): Int =
        runCatching { if (fmt.containsKey(key)) fmt.getInteger(key) else fallback }.getOrDefault(fallback)

    private fun getLongSafe(fmt: MediaFormat, key: String, fallback: Long): Long =
        runCatching { if (fmt.containsKey(key)) fmt.getLong(key) else fallback }.getOrDefault(fallback)

    /**
     * Minimal self-contained EGL14 PBuffer + OES_EGL_image_external renderer with a dedicated
     * `HandlerThread` for `OnFrameAvailableListener` so it never blocks the main Looper and NEVER
     * calls `eglTerminate` on process-shared `EGL_DEFAULT_DISPLAY`.
     */
    private class OffscreenGlSurface(
        private val width: Int,
        private val height: Int
    ) : SurfaceTexture.OnFrameAvailableListener {

        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

        private val callbackThread = HandlerThread("WaeGlVideoFrame").apply { start() }
        private val callbackHandler = Handler(callbackThread.looper)

        private var textureId = 0
        private var program = 0
        private var vertexShader = 0
        private var fragmentShader = 0
        private var uSTMatrixHandle = 0
        private var aPositionHandle = 0
        private var aTexCoordHandle = 0

        private val stMatrix = FloatArray(16)
        private val frameSync = Object()
        private var frameAvailable = false

        val surfaceTexture: SurfaceTexture
        val surface: Surface
        private val pixelBuf: ByteBuffer =
            ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())

        private val quadVertices: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(
                    floatArrayOf(
                        -1f, -1f, 0f, 0f,
                        1f, -1f, 1f, 0f,
                        -1f, 1f, 0f, 1f,
                        1f, 1f, 1f, 1f
                    )
                )
                position(0)
            }

        init {
            initEgl()
            makeCurrent()
            initGlShaderAndTexture()
            surfaceTexture = SurfaceTexture(textureId)
            surfaceTexture.setDefaultBufferSize(width, height)
            surfaceTexture.setOnFrameAvailableListener(this, callbackHandler)
            surface = Surface(surfaceTexture)
        }

        private fun initEgl() {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "EGL display unavailable" }
            val version = IntArray(2)
            check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "EGL init failed" }

            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            check(
                EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) &&
                    numConfigs[0] > 0
            ) { "EGL config failed" }

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(
                eglDisplay,
                configs[0],
                EGL14.EGL_NO_CONTEXT,
                ctxAttribs,
                0
            )
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "EGL context failed" }

            val surfAttribs = intArrayOf(
                EGL14.EGL_WIDTH, width,
                EGL14.EGL_HEIGHT, height,
                EGL14.EGL_NONE
            )
            eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, configs[0], surfAttribs, 0)
            check(eglSurface != EGL14.EGL_NO_SURFACE) { "EGL PBuffer failed" }
        }

        private fun makeCurrent() {
            check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                "eglMakeCurrent failed"
            }
        }

        private fun initGlShaderAndTexture() {
            val vertexShaderSrc = """
                uniform mat4 uSTMatrix;
                attribute vec4 aPosition;
                attribute vec4 aTexCoord;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = vec4(aPosition.x, -aPosition.y, 0.0, 1.0);
                    vTexCoord = (uSTMatrix * aTexCoord).xy;
                }
            """.trimIndent()

            val fragmentShaderSrc = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vTexCoord;
                uniform samplerExternalOES sTexture;
                void main() {
                    gl_FragColor = texture2D(sTexture, vTexCoord);
                }
            """.trimIndent()

            vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexShaderSrc)
            fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentShaderSrc)
            program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vertexShader)
            GLES20.glAttachShader(program, fragmentShader)
            GLES20.glLinkProgram(program)

            aPositionHandle = GLES20.glGetAttribLocation(program, "aPosition")
            aTexCoordHandle = GLES20.glGetAttribLocation(program, "aTexCoord")
            uSTMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")

            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            textureId = textures[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glTexParameterf(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR.toFloat()
            )
            GLES20.glTexParameterf(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR.toFloat()
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE
            )
        }

        private fun compileShader(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            return shader
        }

        override fun onFrameAvailable(st: SurfaceTexture?) {
            synchronized(frameSync) {
                frameAvailable = true
                frameSync.notifyAll()
            }
        }

        fun awaitNewImage(timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(frameSync) {
                while (!frameAvailable) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0L) return false
                    frameSync.wait(remaining)
                }
                frameAvailable = false
            }
            if (EGL14.eglGetCurrentContext() != eglContext) {
                makeCurrent()
            }
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(stMatrix)
            return true
        }

        fun drawIntoBitmap(destBitmap: Bitmap) {
            if (EGL14.eglGetCurrentContext() != eglContext) {
                makeCurrent()
            }
            GLES20.glViewport(0, 0, width, height)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

            quadVertices.position(0)
            GLES20.glVertexAttribPointer(aPositionHandle, 2, GLES20.GL_FLOAT, false, 16, quadVertices)
            GLES20.glEnableVertexAttribArray(aPositionHandle)

            quadVertices.position(2)
            GLES20.glVertexAttribPointer(aTexCoordHandle, 2, GLES20.GL_FLOAT, false, 16, quadVertices)
            GLES20.glEnableVertexAttribArray(aTexCoordHandle)

            GLES20.glUniformMatrix4fv(uSTMatrixHandle, 1, false, stMatrix, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            pixelBuf.rewind()
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuf)
            pixelBuf.rewind()
            destBitmap.copyPixelsFromBuffer(pixelBuf)
        }

        fun release() {
            runCatching { surface.release() }
            runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
            runCatching { surfaceTexture.release() }
            runCatching {
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    if (eglContext != EGL14.EGL_NO_CONTEXT && eglSurface != EGL14.EGL_NO_SURFACE) {
                        if (EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                            if (textureId != 0) {
                                GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                                textureId = 0
                            }
                            if (program != 0) {
                                GLES20.glDeleteProgram(program)
                                program = 0
                            }
                            if (vertexShader != 0) {
                                GLES20.glDeleteShader(vertexShader)
                                vertexShader = 0
                            }
                            if (fragmentShader != 0) {
                                GLES20.glDeleteShader(fragmentShader)
                                fragmentShader = 0
                            }
                        }
                    }
                    EGL14.eglMakeCurrent(
                        eglDisplay,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT
                    )
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                    // NEVER call eglTerminate(eglDisplay) on process-shared EGL_DEFAULT_DISPLAY!
                    EGL14.eglReleaseThread()
                }
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
            runCatching { callbackThread.quitSafely() }
        }
    }
}
