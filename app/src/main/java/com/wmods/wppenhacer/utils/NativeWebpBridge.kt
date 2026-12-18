package com.wmods.wppenhacer.utils

import com.wmods.wppenhacer.xposed.utils.AudioOpusConverter
import java.nio.ByteBuffer

/**
 * JNI bridge to native C `libwebp 1.5.0` + `libwebpmux` (`WebPEncode` + `WebPMux` + `WebPAnimEncoder`)
 * with single-pass YUV420 disk frame caching, `hqdn3d` planar 3D denoising, and NICKZZAP's exact
 * 22-tier binary search with instant early-abort.
 *
 * Linked inside `libaudio_opus_converter.so` so it shares [AudioOpusConverter.ensureNativeLoaded]
 * across both `com.wmods.wppenhacer` and Xposed-injected `com.whatsapp` / `com.whatsapp.w4b`.
 */
object NativeWebpBridge {

    @JvmStatic
    fun ensureLoaded(): Boolean = AudioOpusConverter.ensureNativeLoaded()

    @JvmStatic
    external fun nativeEncodeStaticRgba(
        rgbaDirectBuf: ByteBuffer,
        width: Int,
        height: Int,
        quality: Float,
        hasAlpha: Boolean,
        method: Int
    ): ByteArray?

    @JvmStatic
    external fun nativeCacheCreate(
        width: Int,
        height: Int,
        hasAlpha: Boolean,
        cachePath: String
    ): Long

    @JvmStatic
    external fun nativeCacheAddFrame(
        handle: Long,
        rgbaDirectBuf: ByteBuffer,
        timestampMs: Int
    ): Boolean

    /**
     * Runs NICKZZAP's 22-tier binary search in native C++ over the cached single-pass frames,
     * writing the best fitting `.webp` (`<= payloadBudgetBytes`) to [outWebpPath], deleting the
     * frame cache file, and filling [statsOut] (`IntArray(5)` = `[bytes, fps, quality, frames, durationMs]`).
     */
    @JvmStatic
    external fun nativeCacheEncodeBestWebp(
        handle: Long,
        endTimestampMs: Int,
        payloadBudgetBytes: Int,
        outWebpPath: String,
        statsOut: IntArray
    ): Int

    @JvmStatic
    external fun nativeCacheDestroy(handle: Long)

    @JvmStatic
    external fun nativeYuv420ToRgba(
        yBuf: ByteBuffer,
        uBuf: ByteBuffer,
        vBuf: ByteBuffer,
        yRowStride: Int,
        yPixelStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int,
        rotation: Int,
        outRgbaBuf: ByteBuffer,
        outW: Int,
        outH: Int
    ): Boolean
}
