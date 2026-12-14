#include <jni.h>
#include <android/log.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <vector>

#include "webp/encode.h"
#include "webp/mux.h"

#define LOG_TAG "WaeNativeWebP"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct NativeAnimContext {
    WebPAnimEncoder* encoder = nullptr;
    WebPConfig config{};
    int width = 512;
    int height = 512;
    int innerSide = 512;
    bool denoise = false;
    bool hasAlpha = false;
    int lastTimestampMs = -1;
    std::vector<uint32_t> prevInnerArgb;
    std::vector<uint32_t> scratchInnerArgb;
};

static inline int clampByte(int v) {
    return v < 0 ? 0 : (v > 255 ? 255 : v);
}

/**
 * Android `Bitmap` (`ARGB_8888`) stores pixels in premultiplied alpha form, whereas `libwebp`'s
 * `WebPPictureImportRGBA` expects straight (unpremultiplied) RGB. Unpremultiplying translucent
 * edge pixels prevents dark halos on circular (`redondo`) and transparent-border (`inteiro`) stickers.
 */
static void unpremultiplyPictureArgb(WebPPicture* pic) {
    if (!pic || !pic->argb) return;
    for (int y = 0; y < pic->height; ++y) {
        uint32_t* row = pic->argb + y * pic->argb_stride;
        for (int x = 0; x < pic->width; ++x) {
            const uint32_t px = row[x];
            const uint32_t a = (px >> 24) & 0xFFu;
            if (a == 0u) {
                row[x] = 0u;
            } else if (a < 255u) {
                const uint32_t half = a >> 1;
                uint32_t r = (((px >> 16) & 0xFFu) * 255u + half) / a;
                uint32_t g = (((px >> 8) & 0xFFu) * 255u + half) / a;
                uint32_t b = ((px & 0xFFu) * 255u + half) / a;
                if (r > 255u) r = 255u;
                if (g > 255u) g = 255u;
                if (b > 255u) b = 255u;
                row[x] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        }
    }
}

/**
 * Spatial + Temporal 3D denoiser (equivalent to FFmpeg's `hqdn3d=2:2:3:3` used by nickzzap/zapfast).
 *
 * 1) Light 3x3 edge-preserving spatial bilateral pass removes sensor block/mosquito noise.
 * 2) Temporal IIR filter snaps micro-grain (`|cur - prev| <= 4`) to `prevInnerArgb` and smoothly
 *    blends minor fluctuations (`<= 9`), making static camera backgrounds 100% pixel-identical across
 *    consecutive frames so `WebPAnimEncoder`'s sub-frame delta optimizer only encodes moving subjects!
 */
static void applySpatialTemporalDenoise(
    uint32_t* argb,
    int stride,
    int w,
    int h,
    std::vector<uint32_t>& prevBuf,
    std::vector<uint32_t>& scratchBuf
) {
    const size_t total = static_cast<size_t>(w) * static_cast<size_t>(h);
    if (scratchBuf.size() != total) {
        scratchBuf.resize(total);
    }

    // 1. Fast edge-preserving 5-tap cross spatial denoise (threshold = 12 per channel)
    for (int y = 0; y < h; ++y) {
        const uint32_t* row = argb + y * stride;
        const uint32_t* rowUp = argb + (y > 0 ? y - 1 : y) * stride;
        const uint32_t* rowDn = argb + (y + 1 < h ? y + 1 : y) * stride;
        uint32_t* dst = scratchBuf.data() + static_cast<size_t>(y) * w;

        for (int x = 0; x < w; ++x) {
            const uint32_t c = row[x];
            const int xl = x > 0 ? x - 1 : x;
            const int xr = x + 1 < w ? x + 1 : x;
            const uint32_t n0 = row[xl];
            const uint32_t n1 = row[xr];
            const uint32_t n2 = rowUp[x];
            const uint32_t n3 = rowDn[x];

            const uint32_t a = c & 0xFF000000u;
            int r = (c >> 16) & 0xFF;
            int g = (c >> 8) & 0xFF;
            int b = c & 0xFF;

            int sumR = r * 4, sumG = g * 4, sumB = b * 4, wR = 4, wG = 4, wB = 4;
            const uint32_t neighbors[4] = {n0, n1, n2, n3};
            for (int k = 0; k < 4; ++k) {
                const uint32_t nk = neighbors[k];
                const int nr = (nk >> 16) & 0xFF;
                const int ng = (nk >> 8) & 0xFF;
                const int nb = nk & 0xFF;
                if (abs(nr - r) <= 12) { sumR += nr; wR++; }
                if (abs(ng - g) <= 12) { sumG += ng; wG++; }
                if (abs(nb - b) <= 12) { sumB += nb; wB++; }
            }
            const uint32_t sr = static_cast<uint32_t>((sumR + (wR >> 1)) / wR);
            const uint32_t sg = static_cast<uint32_t>((sumG + (wG >> 1)) / wG);
            const uint32_t sb = static_cast<uint32_t>((sumB + (wB >> 1)) / wB);
            dst[x] = a | (sr << 16) | (sg << 8) | sb;
        }
    }

    // 2. Temporal IIR stabilization against previous frame
    const bool hasPrev = (prevBuf.size() == total);
    if (!hasPrev) {
        prevBuf.assign(scratchBuf.begin(), scratchBuf.end());
        for (int y = 0; y < h; ++y) {
            memcpy(argb + y * stride, scratchBuf.data() + static_cast<size_t>(y) * w, static_cast<size_t>(w) * sizeof(uint32_t));
        }
        return;
    }

    for (int y = 0; y < h; ++y) {
        uint32_t* outRow = argb + y * stride;
        const uint32_t* curRow = scratchBuf.data() + static_cast<size_t>(y) * w;
        uint32_t* prevRow = prevBuf.data() + static_cast<size_t>(y) * w;

        for (int x = 0; x < w; ++x) {
            const uint32_t cur = curRow[x];
            const uint32_t prv = prevRow[x];

            const int cr = (cur >> 16) & 0xFF;
            const int cg = (cur >> 8) & 0xFF;
            const int cb = cur & 0xFF;

            const int pr = (prv >> 16) & 0xFF;
            const int pg = (prv >> 8) & 0xFF;
            const int pb = prv & 0xFF;

            const int dr = abs(cr - pr);
            const int dg = abs(cg - pg);
            const int db = abs(cb - pb);
            const int maxDiff = dr > dg ? (dr > db ? dr : db) : (dg > db ? dg : db);

            uint32_t outPx;
            if (maxDiff <= 4) {
                // Snap camera noise to previous pixel -> 100% zero delta for WebPAnimEncoder!
                outPx = (cur & 0xFF000000u) | (prv & 0x00FFFFFFu);
            } else if (maxDiff <= 10) {
                // Smooth temporal blend (50% prev + 50% cur)
                const uint32_t br = static_cast<uint32_t>((cr + pr + 1) >> 1);
                const uint32_t bg = static_cast<uint32_t>((cg + pg + 1) >> 1);
                const uint32_t bb = static_cast<uint32_t>((cb + pb + 1) >> 1);
                outPx = (cur & 0xFF000000u) | (br << 16) | (bg << 8) | bb;
            } else {
                // True motion -> preserve crisp edge with zero ghosting!
                outPx = cur;
            }
            outRow[x] = outPx;
            prevRow[x] = outPx;
        }
    }
}

} // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_wmods_wppenhacer_utils_NativeWebpBridge_nativeEncodeStaticRgba(
    JNIEnv* env,
    jclass /*clazz*/,
    jobject rgbaDirectBuf,
    jint width,
    jint height,
    jfloat quality,
    jboolean hasAlpha,
    jint method
) {
    if (!rgbaDirectBuf || width <= 0 || height <= 0) return nullptr;
    const auto* rgba = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rgbaDirectBuf));
    const jlong cap = env->GetDirectBufferCapacity(rgbaDirectBuf);
    const jlong needed = static_cast<jlong>(width) * static_cast<jlong>(height) * 4;
    if (!rgba || cap < needed) return nullptr;

    WebPConfig config;
    if (!WebPConfigPreset(&config, WEBP_PRESET_PICTURE, quality)) return nullptr;
    config.method = method < 0 ? 0 : (method > 6 ? 6 : method);
    config.thread_level = 1;
    config.sns_strength = 75;
    config.filter_strength = 30;
    config.autofilter = 1;
    config.alpha_compression = 1;
    config.alpha_filtering = 1;
    config.alpha_quality = 100;
    config.use_sharp_yuv = (quality >= 72.0f) ? 1 : 0;
    if (!WebPValidateConfig(&config)) return nullptr;

    WebPPicture pic;
    if (!WebPPictureInit(&pic)) return nullptr;
    pic.width = width;
    pic.height = height;
    pic.use_argb = 1;

    const int imported = hasAlpha
        ? WebPPictureImportRGBA(&pic, rgba, width * 4)
        : WebPPictureImportRGBX(&pic, rgba, width * 4);
    if (!imported) {
        WebPPictureFree(&pic);
        return nullptr;
    }
    if (hasAlpha) {
        unpremultiplyPictureArgb(&pic);
    }

    WebPMemoryWriter writer;
    WebPMemoryWriterInit(&writer);
    pic.writer = WebPMemoryWrite;
    pic.custom_ptr = &writer;

    const int ok = WebPEncode(&config, &pic);
    WebPPictureFree(&pic);

    if (!ok || !writer.mem || writer.size == 0) {
        WebPMemoryWriterClear(&writer);
        return nullptr;
    }

    jbyteArray outArr = env->NewByteArray(static_cast<jsize>(writer.size));
    if (outArr) {
        env->SetByteArrayRegion(outArr, 0, static_cast<jsize>(writer.size), reinterpret_cast<const jbyte*>(writer.mem));
    }
    WebPMemoryWriterClear(&writer);
    return outArr;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_wmods_wppenhacer_utils_NativeWebpBridge_nativeAnimCreate(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jint width,
    jint height,
    jfloat quality,
    jint method,
    jint innerSide,
    jboolean denoise,
    jboolean hasAlpha
) {
    if (width <= 0 || height <= 0) return 0;

    WebPAnimEncoderOptions animOpts;
    if (!WebPAnimEncoderOptionsInit(&animOpts)) return 0;
    animOpts.anim_params.loop_count = 0;
    animOpts.anim_params.bgcolor = 0x00000000;
    animOpts.minimize_size = (quality <= 8.0f) ? 1 : 0;
    animOpts.kmin = 9;
    animOpts.kmax = 17;
    animOpts.allow_mixed = 0;
    animOpts.verbose = 0;

    auto* ctx = new NativeAnimContext();
    ctx->width = width;
    ctx->height = height;
    ctx->innerSide = (innerSide >= 64 && innerSide < width) ? (innerSide & ~1) : width;
    ctx->denoise = (denoise == JNI_TRUE);
    ctx->hasAlpha = (hasAlpha == JNI_TRUE);

    if (!WebPConfigPreset(&ctx->config, WEBP_PRESET_DEFAULT, quality)) {
        delete ctx;
        return 0;
    }
    ctx->config.method = method < 0 ? 0 : (method > 6 ? 6 : method);
    ctx->config.thread_level = 1;
    ctx->config.sns_strength = 75;
    ctx->config.filter_strength = ctx->denoise ? 45 : 30;
    ctx->config.filter_sharpness = 0;
    ctx->config.autofilter = 1;
    // CRITICAL: WebPAnimEncoder turns unchanged inter-frame pixels into alpha=0 masks for ANMF delta
    // blending even on opaque videos! Setting alpha_compression=0 writes 262 KB of raw uncompressed
    // ALPH per frame (>5 MB!). Keeping alpha_compression=1 compresses delta masks via VP8L to ~200 bytes.
    ctx->config.alpha_compression = 1;
    ctx->config.alpha_filtering = 1;
    ctx->config.alpha_quality = (quality >= 35.0f) ? 90 : 75;
    ctx->config.low_memory = 0;

    if (!WebPValidateConfig(&ctx->config)) {
        delete ctx;
        return 0;
    }

    ctx->encoder = WebPAnimEncoderNew(width, height, &animOpts);
    if (!ctx->encoder) {
        delete ctx;
        return 0;
    }
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_wmods_wppenhacer_utils_NativeWebpBridge_nativeAnimAddFrame(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jobject rgbaDirectBuf,
    jint timestampMs
) {
    if (handle == 0 || !rgbaDirectBuf) return JNI_FALSE;
    auto* ctx = reinterpret_cast<NativeAnimContext*>(handle);
    if (!ctx->encoder) return JNI_FALSE;

    const auto* rgba = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rgbaDirectBuf));
    const jlong cap = env->GetDirectBufferCapacity(rgbaDirectBuf);
    const jlong needed = static_cast<jlong>(ctx->width) * static_cast<jlong>(ctx->height) * 4;
    if (!rgba || cap < needed) return JNI_FALSE;

    int safeTs = timestampMs;
    if (ctx->lastTimestampMs >= 0 && safeTs <= ctx->lastTimestampMs) {
        safeTs = ctx->lastTimestampMs + 16;
    }

    WebPPicture pic;
    if (!WebPPictureInit(&pic)) return JNI_FALSE;
    pic.width = ctx->width;
    pic.height = ctx->height;
    pic.use_argb = 1;

    const int imported = ctx->hasAlpha
        ? WebPPictureImportRGBA(&pic, rgba, ctx->width * 4)
        : WebPPictureImportRGBX(&pic, rgba, ctx->width * 4);
    if (!imported) {
        WebPPictureFree(&pic);
        return JNI_FALSE;
    }
    if (ctx->hasAlpha) {
        unpremultiplyPictureArgb(&pic);
    }

    if (ctx->innerSide < ctx->width) {
        if (!WebPPictureRescale(&pic, ctx->innerSide, ctx->innerSide)) {
            WebPPictureFree(&pic);
            return JNI_FALSE;
        }
    }

    if (ctx->denoise && pic.argb != nullptr) {
        applySpatialTemporalDenoise(
            pic.argb,
            pic.argb_stride,
            pic.width,
            pic.height,
            ctx->prevInnerArgb,
            ctx->scratchInnerArgb
        );
    }

    if (ctx->innerSide < ctx->width) {
        if (!WebPPictureRescale(&pic, ctx->width, ctx->height)) {
            WebPPictureFree(&pic);
            return JNI_FALSE;
        }
    }

    const int ok = WebPAnimEncoderAdd(ctx->encoder, &pic, safeTs, &ctx->config);
    if (!ok) {
        LOGE("WebPAnimEncoderAdd failed at ts=%d: %s", safeTs, WebPAnimEncoderGetError(ctx->encoder));
    } else {
        ctx->lastTimestampMs = safeTs;
    }
    WebPPictureFree(&pic);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_wmods_wppenhacer_utils_NativeWebpBridge_nativeAnimFinalizeToFile(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jint endTimestampMs,
    jstring outPathJ
) {
    if (handle == 0 || !outPathJ) return -1;
    auto* ctx = reinterpret_cast<NativeAnimContext*>(handle);
    if (!ctx->encoder) {
        delete ctx;
        return -1;
    }

    int finalTs = endTimestampMs;
    if (finalTs <= ctx->lastTimestampMs) {
        finalTs = ctx->lastTimestampMs + 33;
    }

    int resultBytes = -1;
    if (WebPAnimEncoderAdd(ctx->encoder, nullptr, finalTs, nullptr)) {
        WebPData webpData;
        WebPDataInit(&webpData);
        if (WebPAnimEncoderAssemble(ctx->encoder, &webpData) && webpData.bytes && webpData.size > 0) {
            const char* outPath = env->GetStringUTFChars(outPathJ, nullptr);
            if (outPath) {
                FILE* fp = fopen(outPath, "wb");
                if (fp) {
                    const size_t written = fwrite(webpData.bytes, 1, webpData.size, fp);
                    fclose(fp);
                    if (written == webpData.size) {
                        resultBytes = static_cast<jint>(webpData.size);
                    }
                }
                env->ReleaseStringUTFChars(outPathJ, outPath);
            }
        } else {
            LOGE("WebPAnimEncoderAssemble failed: %s", WebPAnimEncoderGetError(ctx->encoder));
        }
        WebPDataClear(&webpData);
    }

    WebPAnimEncoderDelete(ctx->encoder);
    ctx->encoder = nullptr;
    delete ctx;
    return resultBytes;
}

extern "C" JNIEXPORT void JNICALL
Java_com_wmods_wppenhacer_utils_NativeWebpBridge_nativeAnimDestroy(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong handle
) {
    if (handle == 0) return;
    auto* ctx = reinterpret_cast<NativeAnimContext*>(handle);
    if (ctx->encoder) {
        WebPAnimEncoderDelete(ctx->encoder);
        ctx->encoder = nullptr;
    }
    delete ctx;
}
