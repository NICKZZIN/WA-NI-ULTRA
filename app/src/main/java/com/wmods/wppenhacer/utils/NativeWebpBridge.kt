package com.wmods.wppenhacer.utils

import com.wmods.wppenhacer.xposed.utils.AudioOpusConverter
import java.nio.ByteBuffer

/**
 * JNI bridge to native C `libwebp 1.5.0` + `libwebpmux` (`WebPEncode` & `WebPAnimEncoder`)
 * with ARM NEON SIMD and `hqdn3d`-equivalent spatial-temporal camera denoising.
 *
 * Linked directly inside `libaudio_opus_converter.so` so it shares [AudioOpusConverter.ensureNativeLoaded]
 * across both `com.wmods.wppenhacer` and Xposed-injected `com.whatsapp` / `com.whatsapp.w4b`,
 * running 100% in native memory with ~0 MB impact on WhatsApp's 256 MB Java heap.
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
    external fun nativeAnimCreate(
        width: Int,
        height: Int,
        quality: Float,
        method: Int,
        innerSide: Int,
        denoise: Boolean,
        hasAlpha: Boolean
    ): Long

    @JvmStatic
    external fun nativeAnimAddFrame(
        handle: Long,
        rgbaDirectBuf: ByteBuffer,
        timestampMs: Int
    ): Boolean

    @JvmStatic
    external fun nativeAnimFinalizeToFile(
        handle: Long,
        endTimestampMs: Int,
        outPath: String
    ): Int

    @JvmStatic
    external fun nativeAnimDestroy(handle: Long)
}
