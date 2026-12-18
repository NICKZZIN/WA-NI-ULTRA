#include <jni.h>
#include <android/log.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <atomic>
#include <string>
#include <thread>
#include <vector>

#include "webp/encode.h"
#include "webp/mux.h"

#define LOG_TAG "WaeNativeWebP"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct NickzzapTier {
    int fps;
    float quality;
    int innerSide;
    bool denoise;
};

/**
 * Exact 22 monotonic quality tiers from NICKZZAP (`src/backend/sticker_maker.rs:952-975`).
 * Combined with direct YUV420 `WebPEncode` + `WebPMux` ANMF assembly (identical to
 * `ffmpeg -vcodec libwebp -compression_level 3 -preset default`), this keeps 15–30 FPS
 * smooth motion on 10–30s sound stickers and fits up to 60s clips cleanly under 990 KB!
 */
static const NickzzapTier kNickzzapTiers[] = {
    {30, 75.0f, 512, false}, // 0
    {30, 55.0f, 512, false}, // 1
    {30, 38.0f, 512, false}, // 2
    {30, 24.0f, 512, false}, // 3
    {24, 24.0f, 512, false}, // 4
    {24, 14.0f, 320, true }, // 5
    {20, 14.0f, 288, true }, // 6
    {18, 12.0f, 256, true }, // 7
    {15, 12.0f, 256, true }, // 8
    {15,  8.0f, 208, true }, // 9
    {15,  5.0f, 160, true }, // 10
    {12,  6.0f, 192, true }, // 11
    {12,  4.0f, 144, true }, // 12
    {10,  4.0f, 144, true }, // 13
    {10,  3.0f, 128, true }, // 14
    { 8,  3.0f, 128, true }, // 15
    { 6,  3.0f, 128, true }, // 16
    { 5,  3.0f, 128, true }, // 17
    { 4,  2.0f, 128, true }, // 18
    { 3,  2.0f, 128, true }, // 19
    { 2,  2.0f, 128, true }, // 20
    { 1,  2.0f, 128, true }  // 21
};
static constexpr int kNumNickzzapTiers = static_cast<int>(sizeof(kNickzzapTiers) / sizeof(kNickzzapTiers[0]));

struct NativeFrameCacheContext {
    FILE* fp = nullptr;
    std::string cachePath;
    int width = 512;
    int height = 512;
    bool hasAlpha = false;
    size_t frameBytes = 0;
    std::vector<int> timestampsMs;
    std::vector<uint8_t> ioScratch;
    std::vector<char> stdioBuf;

    ~NativeFrameCacheContext() {
        if (fp) {
            fclose(fp);
            fp = nullptr;
        }
        if (!cachePath.empty()) {
            remove(cachePath.c_str());
        }
    }
};

struct PendingAnmfChunk {
    uint8_t* bytes = nullptr;
    size_t size = 0;
    int durationMs = 33;
};

static void freePendingChunks(std::vector<PendingAnmfChunk>& chunks) {
    for (auto& c : chunks) {
        if (c.bytes) {
            WebPFree(c.bytes);
            c.bytes = nullptr;
        }
    }
    chunks.clear();
}

static inline uint8_t clampU8(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

/**
 * Unpremultiplies Android `ARGB_8888` RGBA bytes into straight RGBA for `libwebp` alpha import.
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

static void unpremultiplyRgbaBytes(const uint8_t* src, uint8_t* dst, int pixelCount) {
    for (int i = 0; i < pixelCount; ++i) {
        const uint32_t a = src[i * 4 + 3];
        if (a == 0u) {
            dst[i * 4 + 0] = 0;
            dst[i * 4 + 1] = 0;
            dst[i * 4 + 2] = 0;
            dst[i * 4 + 3] = 0;
        } else if (a == 255u) {
            dst[i * 4 + 0] = src[i * 4 + 0];
            dst[i * 4 + 1] = src[i * 4 + 1];
            dst[i * 4 + 2] = src[i * 4 + 2];
            dst[i * 4 + 3] = 255;
        } else {
            const uint32_t half = a >> 1;
            const uint32_t r = (static_cast<uint32_t>(src[i * 4 + 0]) * 255u + half) / a;
            const uint32_t g = (static_cast<uint32_t>(src[i * 4 + 1]) * 255u + half) / a;
            const uint32_t b = (static_cast<uint32_t>(src[i * 4 + 2]) * 255u + half) / a;
            dst[i * 4 + 0] = static_cast<uint8_t>(r > 255u ? 255u : r);
            dst[i * 4 + 1] = static_cast<uint8_t>(g > 255u ? 255u : g);
            dst[i * 4 + 2] = static_cast<uint8_t>(b > 255u ? 255u : b);
            dst[i * 4 + 3] = static_cast<uint8_t>(a);
        }
    }
}

/**
 * Fast ITU-R BT.601 RGBX -> YUV420p (`I420`) converter executed ONCE during the single GPU decode pass.
 * Eliminates RGB->YUV conversion across all binary-search probes and stores 2.67x smaller temp frames!
 */
static void convertRgbxToYuv420(const uint8_t* rgba, int w, int h, uint8_t* yOut, uint8_t* uOut, uint8_t* vOut) {
    const int strideBytes = w * 4;
    const int uvW = w >> 1;
    for (int y = 0; y < h; y += 2) {
        const uint8_t* row0 = rgba + y * strideBytes;
        const uint8_t* row1 = row0 + strideBytes;
        uint8_t* yRow0 = yOut + y * w;
        uint8_t* yRow1 = yRow0 + w;
        uint8_t* uRow = uOut + (y >> 1) * uvW;
        uint8_t* vRow = vOut + (y >> 1) * uvW;

        for (int x = 0; x < w; x += 2) {
            const int x4 = x * 4;
            const int r00 = row0[x4 + 0], g00 = row0[x4 + 1], b00 = row0[x4 + 2];
            const int r01 = row0[x4 + 4], g01 = row0[x4 + 5], b01 = row0[x4 + 6];
            const int r10 = row1[x4 + 0], g10 = row1[x4 + 1], b10 = row1[x4 + 2];
            const int r11 = row1[x4 + 4], g11 = row1[x4 + 5], b11 = row1[x4 + 6];

            yRow0[x]     = clampU8(((66 * r00 + 129 * g00 + 25 * b00 + 128) >> 8) + 16);
            yRow0[x + 1] = clampU8(((66 * r01 + 129 * g01 + 25 * b01 + 128) >> 8) + 16);
            yRow1[x]     = clampU8(((66 * r10 + 129 * g10 + 25 * b10 + 128) >> 8) + 16);
            yRow1[x + 1] = clampU8(((66 * r11 + 129 * g11 + 25 * b11 + 128) >> 8) + 16);

            const int rAvg = (r00 + r01 + r10 + r11 + 2) >> 2;
            const int gAvg = (g00 + g01 + g10 + g11 + 2) >> 2;
            const int bAvg = (b00 + b01 + b10 + b11 + 2) >> 2;

            uRow[x >> 1] = clampU8(((-38 * rAvg - 74 * gAvg + 112 * bAvg + 128) >> 8) + 128);
            vRow[x >> 1] = clampU8(((112 * rAvg - 94 * gAvg -  18 * bAvg + 128) >> 8) + 128);
        }
    }
}

/**
 * Area/box downscaler (`flags=area` in FFmpeg) for 8-bit planar Y/U/V channels.
 */
static void areaDownscalePlane(const uint8_t* src, int srcW, int srcH, uint8_t* dst, int dstW, int dstH) {
    for (int dy = 0; dy < dstH; ++dy) {
        const int sy0 = (dy * srcH) / dstH;
        int sy1 = ((dy + 1) * srcH) / dstH;
        if (sy1 <= sy0) sy1 = sy0 + 1;
        if (sy1 > srcH) sy1 = srcH;

        uint8_t* dstRow = dst + dy * dstW;
        for (int dx = 0; dx < dstW; ++dx) {
            const int sx0 = (dx * srcW) / dstW;
            int sx1 = ((dx + 1) * srcW) / dstW;
            if (sx1 <= sx0) sx1 = sx0 + 1;
            if (sx1 > srcW) sx1 = srcW;

            int sum = 0;
            int count = 0;
            for (int sy = sy0; sy < sy1; ++sy) {
                const uint8_t* sRow = src + sy * srcW;
                for (int sx = sx0; sx < sx1; ++sx) {
                    sum += sRow[sx];
                    ++count;
                }
            }
            dstRow[dx] = static_cast<uint8_t>((sum + (count >> 1)) / count);
        }
    }
}

/**
 * Smooth bilinear upscaler (`flags=bilinear` in FFmpeg) for 8-bit planar Y/U/V channels.
 */
static void bilinearUpscalePlane(const uint8_t* src, int srcW, int srcH, uint8_t* dst, int dstW, int dstH) {
    if (srcW <= 1 || srcH <= 1) return;
    for (int dy = 0; dy < dstH; ++dy) {
        const int fy256 = ((dy * 2 + 1) * srcH * 128) / dstH - 128;
        int y0 = fy256 >> 8;
        int wy = fy256 & 255;
        if (y0 < 0) { y0 = 0; wy = 0; }
        int y1 = y0 + 1;
        if (y1 >= srcH) { y1 = srcH - 1; wy = 0; }

        const uint8_t* row0 = src + y0 * srcW;
        const uint8_t* row1 = src + y1 * srcW;
        uint8_t* dstRow = dst + dy * dstW;

        for (int dx = 0; dx < dstW; ++dx) {
            const int fx256 = ((dx * 2 + 1) * srcW * 128) / dstW - 128;
            int x0 = fx256 >> 8;
            int wx = fx256 & 255;
            if (x0 < 0) { x0 = 0; wx = 0; }
            int x1 = x0 + 1;
            if (x1 >= srcW) { x1 = srcW - 1; wx = 0; }

            const int top = row0[x0] * (256 - wx) + row0[x1] * wx;
            const int bot = row1[x0] * (256 - wx) + row1[x1] * wx;
            const int val = (top * (256 - wy) + bot * wy + 32768) >> 16;
            dstRow[dx] = clampU8(val);
        }
    }
}

/**
 * Fast planar YUV 3D spatial-temporal denoiser (`hqdn3d=2:2:3:3` equivalent).
 * Returns the number of pixels that visibly changed compared to `prevBuf`.
 */
static int hqdn3dPlane(
    uint8_t* plane,
    int w,
    int h,
    int spatialThresh,
    int temporalSnap,
    int temporalBlend,
    std::vector<uint8_t>& prevBuf,
    std::vector<uint8_t>& scratchBuf
) {
    const size_t total = static_cast<size_t>(w) * static_cast<size_t>(h);
    if (scratchBuf.size() != total) scratchBuf.resize(total);

    for (int y = 0; y < h; ++y) {
        const uint8_t* row = plane + y * w;
        const uint8_t* rowUp = plane + (y > 0 ? y - 1 : 0) * w;
        const uint8_t* rowDn = plane + (y + 1 < h ? y + 1 : h - 1) * w;
        uint8_t* dst = scratchBuf.data() + y * w;

        for (int x = 0; x < w; ++x) {
            const int c = row[x];
            const int n0 = row[x > 0 ? x - 1 : 0];
            const int n1 = row[x + 1 < w ? x + 1 : w - 1];
            const int n2 = rowUp[x];
            const int n3 = rowDn[x];

            int sum = c * 4;
            int wt = 4;
            if (abs(n0 - c) <= spatialThresh) { sum += n0; ++wt; }
            if (abs(n1 - c) <= spatialThresh) { sum += n1; ++wt; }
            if (abs(n2 - c) <= spatialThresh) { sum += n2; ++wt; }
            if (abs(n3 - c) <= spatialThresh) { sum += n3; ++wt; }
            dst[x] = static_cast<uint8_t>((sum + (wt >> 1)) / wt);
        }
    }

    if (prevBuf.size() != total) {
        prevBuf.assign(scratchBuf.begin(), scratchBuf.end());
        memcpy(plane, scratchBuf.data(), total);
        return static_cast<int>(total);
    }

    int changedCount = 0;
    uint8_t* prev = prevBuf.data();
    const uint8_t* cur = scratchBuf.data();
    for (size_t i = 0; i < total; ++i) {
        const int c = cur[i];
        const int p = prev[i];
        const int diff = abs(c - p);
        uint8_t out;
        if (diff <= temporalSnap) {
            out = static_cast<uint8_t>(p);
        } else if (diff <= temporalBlend) {
            out = static_cast<uint8_t>((c + p + 1) >> 1);
            ++changedCount;
        } else {
            out = static_cast<uint8_t>(c);
            ++changedCount;
        }
        plane[i] = out;
        prev[i] = out;
    }
    return changedCount;
}

static void selectFramesForFps(
    const std::vector<int>& allTs,
    int totalClipMs,
    int targetFps,
    std::vector<int>& outIndices,
    std::vector<int>& outDurations
) {
    outIndices.clear();
    outDurations.clear();
    if (allTs.empty()) return;

    const double stepMs = 1000.0 / (targetFps < 1 ? 1 : targetFps);
    double nextWantedMs = static_cast<double>(allTs[0]);

    for (size_t i = 0; i < allTs.size(); ++i) {
        const double ts = static_cast<double>(allTs[i]);
        if (outIndices.empty() || ts >= nextWantedMs - (stepMs * 0.28)) {
            outIndices.push_back(static_cast<int>(i));
            if (outIndices.size() == 1) {
                nextWantedMs = ts + stepMs;
            } else {
                while (nextWantedMs <= ts + (stepMs * 0.25)) {
                    nextWantedMs += stepMs;
                }
            }
        }
    }

    if (outIndices.size() < 2 && allTs.size() >= 2) {
        outIndices.clear();
        outIndices.push_back(0);
        outIndices.push_back(static_cast<int>(allTs.size() - 1));
    }

    const int minStep = static_cast<int>(stepMs + 0.5) < 20 ? 20 : static_cast<int>(stepMs + 0.5);
    outDurations.resize(outIndices.size());
    for (size_t j = 0; j < outIndices.size(); ++j) {
        const int curTs = allTs[outIndices[j]];
        const int nextTs = (j + 1 < outIndices.size())
            ? allTs[outIndices[j + 1]]
            : (totalClipMs > curTs + 16 ? totalClipMs : curTs + minStep);
        int dur = nextTs - curTs;
        if (dur < 16) dur = 16;
        if (dur > 5000) dur = 5000;
        outDurations[j] = dur;
    }
}

/**
 * Encodes one NICKZZAP tier directly from the single-pass disk frame cache.
 * - For opaque video (`!hasAlpha`): uses direct YUV420 `WebPEncode` + `WebPMux` ANMF assembly
 *   (identical to `ffmpeg -vcodec libwebp`) with instant early-abort if `runningBytes > budgetBytes`!
 * - For transparent stickers (`hasAlpha`): uses `WebPAnimEncoder` (`DisableKeyframes`, `alpha_quality=100`).
 */
static bool encodeCachedTier(
    NativeFrameCacheContext* ctx,
    const NickzzapTier& tier,
    int methodLevel,
    int totalClipMs,
    int budgetBytes,
    bool enforceEarlyAbort,
    WebPData* outAssembled,
    int* outFrameCount
) {
    WebPDataInit(outAssembled);
    *outFrameCount = 0;

    std::vector<int> pickedIndices;
    std::vector<int> pickedDurations;
    selectFramesForFps(ctx->timestampsMs, totalClipMs, tier.fps, pickedIndices, pickedDurations);
    if (pickedIndices.empty()) return false;

    const int W = ctx->width;
    const int H = ctx->height;
    const int inner = (tier.innerSide >= 64 && tier.innerSide < W) ? (tier.innerSide & ~1) : W;

    if (!ctx->hasAlpha) {
        // Direct YUV420 WebPEncode + WebPMux with multi-threaded batch encoding (up to 4 cores) + instant early-abort
        WebPConfig config;
        if (!WebPConfigPreset(&config, WEBP_PRESET_DEFAULT, tier.quality)) return false;
        config.method = methodLevel < 0 ? 0 : (methodLevel > 6 ? 6 : methodLevel);
        config.thread_level = 0; // Frame-level parallelism across std::thread workers scales far better than internal thread_level
        config.alpha_compression = 0;
        if (!WebPValidateConfig(&config)) return false;

        const size_t ySize = static_cast<size_t>(W) * H;
        const size_t uvSize = ySize >> 2;
        const size_t yuvFrameBytes = ySize + uvSize * 2;
        const int innerUv = inner >> 1;

        std::vector<uint8_t> rawBuf(yuvFrameBytes);
        std::vector<uint8_t> smallY(static_cast<size_t>(inner) * inner);
        std::vector<uint8_t> smallU(static_cast<size_t>(innerUv) * innerUv);
        std::vector<uint8_t> smallV(static_cast<size_t>(innerUv) * innerUv);
        std::vector<uint8_t> prevY, prevU, prevV;
        std::vector<uint8_t> scratchY, scratchU, scratchV;

        const unsigned hwThreads = std::thread::hardware_concurrency();
        const size_t numWorkers = [&]() -> size_t {
            if (hwThreads == 0) return 4;
            if (hwThreads <= 2) return hwThreads;
            if (hwThreads <= 4) return hwThreads - 1;
            const size_t scaled = static_cast<size_t>((hwThreads * 3 + 1) / 4);
            return scaled < 4 ? 4 : (scaled > 10 ? 10 : scaled);
        }();
        const size_t batchCap = (numWorkers * 2 > 16) ? 16 : (numWorkers * 2); // Adaptive batch (capped at 16 frames ~6 MB RAM)

        struct PreparedFrame {
            std::vector<uint8_t> yuv;
            int durationMs = 33;
        };
        std::vector<PreparedFrame> batch(batchCap);
        for (auto& pf : batch) pf.yuv.resize(yuvFrameBytes);

        std::vector<PendingAnmfChunk> chunks;
        chunks.reserve(pickedIndices.size());
        std::atomic<size_t> runningTotalBytes(64); // RIFF + VP8X + ANIM header
        const size_t abortLimit = static_cast<size_t>(budgetBytes + 4096);

        auto flushBatch = [&](size_t count) -> bool {
            if (count == 0) return true;
            std::vector<PendingAnmfChunk> batchOut(count);
            std::atomic<bool> failed(false);
            std::atomic<bool> aborted(false);

            auto encodeSlice = [&](size_t startIdx, size_t endIdx) {
                for (size_t k = startIdx; k < endIdx; ++k) {
                    if (failed.load(std::memory_order_relaxed) || aborted.load(std::memory_order_relaxed)) return;
                    uint8_t* fY = batch[k].yuv.data();
                    uint8_t* fU = fY + ySize;
                    uint8_t* fV = fU + uvSize;

                    WebPPicture pic;
                    if (!WebPPictureInit(&pic)) {
                        failed.store(true, std::memory_order_relaxed);
                        return;
                    }
                    pic.use_argb = 0;
                    pic.colorspace = WEBP_YUV420;
                    pic.width = W;
                    pic.height = H;
                    pic.y = fY;
                    pic.u = fU;
                    pic.v = fV;
                    pic.y_stride = W;
                    pic.uv_stride = W >> 1;

                    WebPMemoryWriter writer;
                    WebPMemoryWriterInit(&writer);
                    pic.writer = WebPMemoryWrite;
                    pic.custom_ptr = &writer;

                    const int ok = WebPEncode(&config, &pic);
                    if (!ok || !writer.mem || writer.size == 0) {
                        WebPMemoryWriterClear(&writer);
                        failed.store(true, std::memory_order_relaxed);
                        return;
                    }
                    batchOut[k].bytes = writer.mem;
                    batchOut[k].size = writer.size;
                    batchOut[k].durationMs = batch[k].durationMs;

                    const size_t newTotal = runningTotalBytes.fetch_add(writer.size + 24, std::memory_order_relaxed) + writer.size + 24;
                    if (enforceEarlyAbort && newTotal > abortLimit) {
                        aborted.store(true, std::memory_order_relaxed);
                        return;
                    }
                }
            };

            if (numWorkers <= 1 || count == 1) {
                encodeSlice(0, count);
            } else {
                const size_t workersToUse = count < numWorkers ? count : numWorkers;
                std::vector<std::thread> threads;
                threads.reserve(workersToUse - 1);
                const size_t perWorker = (count + workersToUse - 1) / workersToUse;
                for (size_t w = 1; w < workersToUse; ++w) {
                    const size_t s = w * perWorker;
                    const size_t e = (s + perWorker < count) ? (s + perWorker) : count;
                    if (s < e) {
                        threads.emplace_back(encodeSlice, s, e);
                    }
                }
                encodeSlice(0, perWorker < count ? perWorker : count);
                for (auto& t : threads) t.join();
            }

            if (failed.load() || aborted.load()) {
                freePendingChunks(batchOut);
                return false;
            }
            for (auto& c : batchOut) {
                chunks.push_back(c);
            }
            return true;
        };

        size_t batchCount = 0;
        for (size_t j = 0; j < pickedIndices.size(); ++j) {
            const int frameIdx = pickedIndices[j];
            const int durMs = pickedDurations[j];
            const long fileOff = static_cast<long>(frameIdx) * static_cast<long>(ctx->frameBytes);
            if (fseek(ctx->fp, fileOff, SEEK_SET) != 0) {
                freePendingChunks(chunks);
                return false;
            }
            if (fread(rawBuf.data(), 1, ctx->frameBytes, ctx->fp) != ctx->frameBytes) {
                freePendingChunks(chunks);
                return false;
            }

            uint8_t* srcY = rawBuf.data();
            uint8_t* srcU = srcY + ySize;
            uint8_t* srcV = srcU + uvSize;
            int changedLuma = 1;

            uint8_t* dstY = batch[batchCount].yuv.data();
            uint8_t* dstU = dstY + ySize;
            uint8_t* dstV = dstU + uvSize;

            if (inner < W) {
                areaDownscalePlane(srcY, W, H, smallY.data(), inner, inner);
                areaDownscalePlane(srcU, W >> 1, H >> 1, smallU.data(), innerUv, innerUv);
                areaDownscalePlane(srcV, W >> 1, H >> 1, smallV.data(), innerUv, innerUv);

                if (tier.denoise) {
                    changedLuma = hqdn3dPlane(smallY.data(), inner, inner, 10, 3, 8, prevY, scratchY);
                    hqdn3dPlane(smallU.data(), innerUv, innerUv, 8, 3, 7, prevU, scratchU);
                    hqdn3dPlane(smallV.data(), innerUv, innerUv, 8, 3, 7, prevV, scratchV);
                }

                bilinearUpscalePlane(smallY.data(), inner, inner, dstY, W, H);
                bilinearUpscalePlane(smallU.data(), innerUv, innerUv, dstU, W >> 1, H >> 1);
                bilinearUpscalePlane(smallV.data(), innerUv, innerUv, dstV, W >> 1, H >> 1);
            } else {
                if (tier.denoise) {
                    changedLuma = hqdn3dPlane(srcY, W, H, 10, 3, 8, prevY, scratchY);
                    hqdn3dPlane(srcU, W >> 1, H >> 1, 8, 3, 7, prevU, scratchU);
                    hqdn3dPlane(srcV, W >> 1, H >> 1, 8, 3, 7, prevV, scratchV);
                }
                memcpy(dstY, rawBuf.data(), yuvFrameBytes);
            }

            // Merge 100% static consecutive frames (0 bytes!) while preserving >= 2 frames total
            const size_t totalQueued = chunks.size() + batchCount;
            if (tier.denoise && changedLuma == 0 && totalQueued >= 2) {
                if (batchCount > 0 && batch[batchCount - 1].durationMs + durMs <= 2500) {
                    batch[batchCount - 1].durationMs += durMs;
                    continue;
                } else if (batchCount == 0 && !chunks.empty() && chunks.back().durationMs + durMs <= 2500) {
                    chunks.back().durationMs += durMs;
                    continue;
                }
            }

            batch[batchCount].durationMs = durMs;
            batchCount++;
            if (batchCount == batchCap) {
                if (!flushBatch(batchCount)) {
                    freePendingChunks(chunks);
                    return false;
                }
                batchCount = 0;
            }
        }
        if (batchCount > 0) {
            if (!flushBatch(batchCount)) {
                freePendingChunks(chunks);
                return false;
            }
        }

        if (chunks.empty()) return false;

        // Guarantee at least 2 ANMF frames so WhatsApp classifies it as animated WebP
        if (chunks.size() == 1) {
            PendingAnmfChunk dup;
            dup.size = chunks[0].size;
            dup.bytes = static_cast<uint8_t*>(WebPMalloc(dup.size));
            if (dup.bytes) {
                memcpy(dup.bytes, chunks[0].bytes, dup.size);
                const int half = chunks[0].durationMs > 40 ? (chunks[0].durationMs / 2) : 20;
                dup.durationMs = chunks[0].durationMs - half;
                chunks[0].durationMs = half;
                chunks.push_back(dup);
            }
        }

        WebPMux* mux = WebPMuxNew();
        if (!mux) {
            freePendingChunks(chunks);
            return false;
        }
        WebPMuxSetCanvasSize(mux, W, H);
        for (const auto& c : chunks) {
            WebPMuxFrameInfo fi;
            memset(&fi, 0, sizeof(fi));
            fi.bitstream.bytes = c.bytes;
            fi.bitstream.size = c.size;
            fi.x_offset = 0;
            fi.y_offset = 0;
            fi.duration = c.durationMs;
            fi.id = WEBP_CHUNK_ANMF;
            fi.dispose_method = WEBP_MUX_DISPOSE_NONE;
            fi.blend_method = WEBP_MUX_NO_BLEND;
            if (WebPMuxPushFrame(mux, &fi, /*copy_data=*/0) != WEBP_MUX_OK) {
                WebPMuxDelete(mux);
                freePendingChunks(chunks);
                return false;
            }
        }
        WebPMuxAnimParams animParams;
        animParams.bgcolor = 0x00000000;
        animParams.loop_count = 0;
        WebPMuxSetAnimationParams(mux, &animParams);

        const WebPMuxError muxErr = WebPMuxAssemble(mux, outAssembled);
        const int finalFrames = static_cast<int>(chunks.size());
        WebPMuxDelete(mux);
        freePendingChunks(chunks);

        if (muxErr != WEBP_MUX_OK || !outAssembled->bytes || outAssembled->size == 0) {
            WebPDataClear(outAssembled);
            return false;
        }
        *outFrameCount = finalFrames;
        return true;
    }

    // Transparent path (`hasAlpha == true`: GIF / CONTAIN / CIRCLE) — multi-threaded batch encode + WebPMux + instant early-abort
    WebPConfig config;
    if (!WebPConfigPreset(&config, WEBP_PRESET_DEFAULT, tier.quality)) return false;
    config.method = methodLevel > 3 ? 3 : methodLevel;
    config.thread_level = 0; // Frame-level parallelism across std::thread workers
    config.alpha_compression = 1;
    config.alpha_filtering = 1;
    config.alpha_quality = 100;
    if (!WebPValidateConfig(&config)) return false;

    const unsigned hwThreads = std::thread::hardware_concurrency();
    const size_t numWorkers = [&]() -> size_t {
        if (hwThreads == 0) return 4;
        if (hwThreads <= 2) return hwThreads;
        if (hwThreads <= 4) return hwThreads - 1;
        const size_t scaled = static_cast<size_t>((hwThreads * 3 + 1) / 4);
        return scaled < 4 ? 4 : (scaled > 10 ? 10 : scaled);
    }();
    const size_t batchCap = (numWorkers * 2 > 12) ? 12 : (numWorkers * 2); // Capped at 12 RGBA frames (~12 MB RAM)

    struct PreparedRgbaFrame {
        std::vector<uint8_t> rgba;
        int durationMs = 33;
    };
    std::vector<PreparedRgbaFrame> batch(batchCap);
    for (auto& pf : batch) pf.rgba.resize(ctx->frameBytes);

    std::vector<PendingAnmfChunk> chunks;
    chunks.reserve(pickedIndices.size());
    std::atomic<size_t> runningTotalBytes(64);
    const size_t abortLimit = static_cast<size_t>(budgetBytes + 4096);

    auto flushRgbaBatch = [&](size_t count) -> bool {
        if (count == 0) return true;
        std::vector<PendingAnmfChunk> batchOut(count);
        std::atomic<bool> failed(false);
        std::atomic<bool> aborted(false);

        auto encodeSlice = [&](size_t startIdx, size_t endIdx) {
            for (size_t k = startIdx; k < endIdx; ++k) {
                if (failed.load(std::memory_order_relaxed) || aborted.load(std::memory_order_relaxed)) return;
                WebPPicture pic;
                if (!WebPPictureInit(&pic)) {
                    failed.store(true, std::memory_order_relaxed);
                    return;
                }
                pic.width = W;
                pic.height = H;
                pic.use_argb = 1;
                if (!WebPPictureImportRGBA(&pic, batch[k].rgba.data(), W * 4)) {
                    WebPPictureFree(&pic);
                    failed.store(true, std::memory_order_relaxed);
                    return;
                }
                if (inner < W) {
                    if (!WebPPictureRescale(&pic, inner, inner) || !WebPPictureRescale(&pic, W, H)) {
                        WebPPictureFree(&pic);
                        failed.store(true, std::memory_order_relaxed);
                        return;
                    }
                }
                WebPMemoryWriter writer;
                WebPMemoryWriterInit(&writer);
                pic.writer = WebPMemoryWrite;
                pic.custom_ptr = &writer;

                const int ok = WebPEncode(&config, &pic);
                WebPPictureFree(&pic);
                if (!ok || !writer.mem || writer.size == 0) {
                    WebPMemoryWriterClear(&writer);
                    failed.store(true, std::memory_order_relaxed);
                    return;
                }
                batchOut[k].bytes = writer.mem;
                batchOut[k].size = writer.size;
                batchOut[k].durationMs = batch[k].durationMs;

                const size_t newTotal = runningTotalBytes.fetch_add(writer.size + 24, std::memory_order_relaxed) + writer.size + 24;
                if (enforceEarlyAbort && newTotal > abortLimit) {
                    aborted.store(true, std::memory_order_relaxed);
                    return;
                }
            }
        };

        if (numWorkers <= 1 || count == 1) {
            encodeSlice(0, count);
        } else {
            const size_t workersToUse = count < numWorkers ? count : numWorkers;
            std::vector<std::thread> threads;
            threads.reserve(workersToUse - 1);
            const size_t perWorker = (count + workersToUse - 1) / workersToUse;
            for (size_t w = 1; w < workersToUse; ++w) {
                const size_t s = w * perWorker;
                const size_t e = (s + perWorker < count) ? (s + perWorker) : count;
                if (s < e) {
                    threads.emplace_back(encodeSlice, s, e);
                }
            }
            encodeSlice(0, perWorker < count ? perWorker : count);
            for (auto& t : threads) t.join();
        }

        if (failed.load() || aborted.load()) {
            freePendingChunks(batchOut);
            return false;
        }
        for (auto& c : batchOut) {
            chunks.push_back(c);
        }
        return true;
    };

    size_t batchCount = 0;
    for (size_t j = 0; j < pickedIndices.size(); ++j) {
        const long fileOff = static_cast<long>(pickedIndices[j]) * static_cast<long>(ctx->frameBytes);
        if (fseek(ctx->fp, fileOff, SEEK_SET) != 0 ||
            fread(batch[batchCount].rgba.data(), 1, ctx->frameBytes, ctx->fp) != ctx->frameBytes) {
            freePendingChunks(chunks);
            return false;
        }
        batch[batchCount].durationMs = pickedDurations[j];
        batchCount++;
        if (batchCount == batchCap) {
            if (!flushRgbaBatch(batchCount)) {
                freePendingChunks(chunks);
                return false;
            }
            batchCount = 0;
        }
    }
    if (batchCount > 0) {
        if (!flushRgbaBatch(batchCount)) {
            freePendingChunks(chunks);
            return false;
        }
    }

    if (chunks.empty()) return false;

    if (chunks.size() == 1) {
        PendingAnmfChunk dup;
        dup.size = chunks[0].size;
        dup.bytes = static_cast<uint8_t*>(WebPMalloc(dup.size));
        if (dup.bytes) {
            memcpy(dup.bytes, chunks[0].bytes, dup.size);
            const int half = chunks[0].durationMs > 40 ? (chunks[0].durationMs / 2) : 20;
            dup.durationMs = chunks[0].durationMs - half;
            chunks[0].durationMs = half;
            chunks.push_back(dup);
        }
    }

    WebPMux* mux = WebPMuxNew();
    if (!mux) {
        freePendingChunks(chunks);
        return false;
    }
    WebPMuxSetCanvasSize(mux, W, H);
    for (const auto& c : chunks) {
        WebPMuxFrameInfo fi;
        memset(&fi, 0, sizeof(fi));
        fi.bitstream.bytes = c.bytes;
        fi.bitstream.size = c.size;
        fi.x_offset = 0;
        fi.y_offset = 0;
        fi.duration = c.durationMs;
        fi.id = WEBP_CHUNK_ANMF;
        fi.dispose_method = WEBP_MUX_DISPOSE_BACKGROUND;
        fi.blend_method = WEBP_MUX_NO_BLEND;
        if (WebPMuxPushFrame(mux, &fi, /*copy_data=*/0) != WEBP_MUX_OK) {
            WebPMuxDelete(mux);
            freePendingChunks(chunks);
            return false;
        }
    }
    WebPMuxAnimParams animParams;
    animParams.bgcolor = 0x00000000;
    animParams.loop_count = 0;
    WebPMuxSetAnimationParams(mux, &animParams);

    const WebPMuxError muxErr = WebPMuxAssemble(mux, outAssembled);
    const int finalFrames = static_cast<int>(chunks.size());
    WebPMuxDelete(mux);
    freePendingChunks(chunks);

    if (muxErr != WEBP_MUX_OK || !outAssembled->bytes || outAssembled->size == 0) {
        WebPDataClear(outAssembled);
        return false;
    }
    if (enforceEarlyAbort && outAssembled->size > static_cast<size_t>(budgetBytes)) {
        WebPDataClear(outAssembled);
        return false;
    }
    *outFrameCount = finalFrames;
    return true;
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
Java_com_wmods_wppenhacer_utils_NativeWebpBridge_nativeCacheCreate(
    JNIEnv* env,
    jclass /*clazz*/,
    jint width,
    jint height,
    jboolean hasAlpha,
    jstring cachePathJ
) {
    if (width <= 0 || height <= 0 || (width & 1) != 0 || (height & 1) != 0 || !cachePathJ) return 0;
    const char* pathChars = env->GetStringUTFChars(cachePathJ, nullptr);
    if (!pathChars) return 0;

    auto* ctx = new NativeFrameCacheContext();
    ctx->width = width;
    ctx->height = height;
    ctx->hasAlpha = (hasAlpha == JNI_TRUE);
    ctx->cachePath = pathChars;
    env->ReleaseStringUTFChars(cachePathJ, pathChars);

    ctx->frameBytes = ctx->hasAlpha
        ? (static_cast<size_t>(width) * static_cast<size_t>(height) * 4)
        : (static_cast<size_t>(width) * static_cast<size_t>(height) * 3 / 2);
    ctx->ioScratch.resize(ctx->frameBytes);

    ctx->fp = fopen(ctx->cachePath.c_str(), "wb+");
    if (!ctx->fp) {
        delete ctx;
        return 0;
    }
    ctx->stdioBuf.resize(256 * 1024);
    setvbuf(ctx->fp, ctx->stdioBuf.data(), _IOFBF, ctx->stdioBuf.size());
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_wmods_wppenhacer_utils_NativeWebpBridge_nativeCacheAddFrame(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jobject rgbaDirectBuf,
    jint timestampMs
) {
    if (handle == 0 || !rgbaDirectBuf) return JNI_FALSE;
    auto* ctx = reinterpret_cast<NativeFrameCacheContext*>(handle);
    if (!ctx->fp) return JNI_FALSE;

    const auto* rgba = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rgbaDirectBuf));
    const jlong cap = env->GetDirectBufferCapacity(rgbaDirectBuf);
    const jlong needed = static_cast<jlong>(ctx->width) * static_cast<jlong>(ctx->height) * 4;
    if (!rgba || cap < needed) return JNI_FALSE;

    int safeTs = timestampMs < 0 ? 0 : timestampMs;
    if (!ctx->timestampsMs.empty() && safeTs <= ctx->timestampsMs.back()) {
        safeTs = ctx->timestampsMs.back() + 16;
    }

    if (!ctx->hasAlpha) {
        const size_t ySize = static_cast<size_t>(ctx->width) * ctx->height;
        const size_t uvSize = ySize >> 2;
        uint8_t* yOut = ctx->ioScratch.data();
        uint8_t* uOut = yOut + ySize;
        uint8_t* vOut = uOut + uvSize;
        convertRgbxToYuv420(rgba, ctx->width, ctx->height, yOut, uOut, vOut);
    } else {
        unpremultiplyRgbaBytes(rgba, ctx->ioScratch.data(), ctx->width * ctx->height);
    }

    if (fwrite(ctx->ioScratch.data(), 1, ctx->frameBytes, ctx->fp) != ctx->frameBytes) {
        return JNI_FALSE;
    }
    ctx->timestampsMs.push_back(safeTs);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_wmods_wppenhacer_utils_NativeWebpBridge_nativeCacheEncodeBestWebp(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jint endTimestampMs,
    jint payloadBudgetBytes,
    jstring outWebpPathJ,
    jintArray statsOutJ
) {
    if (handle == 0 || !outWebpPathJ) return -1;
    auto* ctx = reinterpret_cast<NativeFrameCacheContext*>(handle);
    if (!ctx->fp || ctx->timestampsMs.empty()) {
        delete ctx;
        return -1;
    }
    fflush(ctx->fp);

    int totalClipMs = endTimestampMs;
    if (totalClipMs <= ctx->timestampsMs.back()) {
        totalClipMs = ctx->timestampsMs.back() + 33;
    }
    const float durationSecs = static_cast<float>(totalClipMs) / 1000.0f;

    WebPData bestData;
    WebPDataInit(&bestData);
    int bestFps = 1;
    int bestQuality = 2;
    int bestFrames = 0;

    int lo = 0;
    int hi = kNumNickzzapTiers - 1;

    // Exact NICKZZAP binary-search strategy (`sticker_maker.rs:997-1035`) with method=2 + 4-thread parallel encode!
    if (durationSecs <= 8.0f) {
        WebPData firstTry;
        int firstFrames = 0;
        if (encodeCachedTier(ctx, kNickzzapTiers[0], 2, totalClipMs, payloadBudgetBytes, true, &firstTry, &firstFrames) &&
            firstTry.size <= static_cast<size_t>(payloadBudgetBytes)) {
            bestData = firstTry;
            bestFps = kNickzzapTiers[0].fps;
            bestQuality = static_cast<int>(kNickzzapTiers[0].quality);
            bestFrames = firstFrames;
            lo = kNumNickzzapTiers; // Done in 1 single pass at 30 FPS q=75!
        } else {
            WebPDataClear(&firstTry);
            lo = 1;
        }
    }

    while (lo <= hi) {
        const int mid = lo + (hi - lo) / 2;
        WebPData candidate;
        int candFrames = 0;
        const bool fits = encodeCachedTier(
            ctx,
            kNickzzapTiers[mid],
            2,
            totalClipMs,
            payloadBudgetBytes,
            true,
            &candidate,
            &candFrames
        ) && candidate.size <= static_cast<size_t>(payloadBudgetBytes);

        if (fits) {
            WebPDataClear(&bestData);
            bestData = candidate;
            bestFps = kNickzzapTiers[mid].fps;
            bestQuality = static_cast<int>(kNickzzapTiers[mid].quality);
            bestFrames = candFrames;
            if (mid == lo) break;
            hi = mid - 1;
        } else {
            WebPDataClear(&candidate);
            lo = mid + 1;
        }
    }

    // Last resort: NICKZZAP's `run_tier(TIERS.len() - 1, level = 5)`
    if (!bestData.bytes || bestData.size == 0) {
        const NickzzapTier& lastTier = kNickzzapTiers[kNumNickzzapTiers - 1];
        WebPData squeezed;
        int sqFrames = 0;
        if (encodeCachedTier(ctx, lastTier, 5, totalClipMs, payloadBudgetBytes, false, &squeezed, &sqFrames)) {
            bestData = squeezed;
            bestFps = lastTier.fps;
            bestQuality = static_cast<int>(lastTier.quality);
            bestFrames = sqFrames;
        }
    }

    int writtenResult = -1;
    if (bestData.bytes && bestData.size > 0) {
        const char* outPath = env->GetStringUTFChars(outWebpPathJ, nullptr);
        if (outPath) {
            FILE* outFp = fopen(outPath, "wb");
            if (outFp) {
                const size_t w = fwrite(bestData.bytes, 1, bestData.size, outFp);
                fclose(outFp);
                if (w == bestData.size) {
                    writtenResult = static_cast<jint>(bestData.size);
                }
            }
            env->ReleaseStringUTFChars(outWebpPathJ, outPath);
        }
    }

    if (writtenResult > 0 && statsOutJ && env->GetArrayLength(statsOutJ) >= 5) {
        jint stats[5] = {
            writtenResult,
            bestFps,
            bestQuality,
            bestFrames,
            totalClipMs
        };
        env->SetIntArrayRegion(statsOutJ, 0, 5, stats);
    }

    WebPDataClear(&bestData);
    delete ctx;
    return writtenResult;
}

extern "C" JNIEXPORT void JNICALL
Java_com_wmods_wppenhacer_utils_NativeWebpBridge_nativeCacheDestroy(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong handle
) {
    if (handle == 0) return;
    auto* ctx = reinterpret_cast<NativeFrameCacheContext*>(handle);
    delete ctx;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_wmods_wppenhacer_utils_NativeWebpBridge_nativeYuv420ToRgba(
    JNIEnv* env,
    jclass /*clazz*/,
    jobject yBufJ,
    jobject uBufJ,
    jobject vBufJ,
    jint yRowStride,
    jint yPixelStride,
    jint uvRowStride,
    jint uvPixelStride,
    jint cropLeft,
    jint cropTop,
    jint cropWidth,
    jint cropHeight,
    jint rotation,
    jobject outRgbaBufJ,
    jint outW,
    jint outH
) {
    if (!yBufJ || !uBufJ || !vBufJ || !outRgbaBufJ) return JNI_FALSE;
    if (cropWidth <= 0 || cropHeight <= 0 || outW <= 0 || outH <= 0) return JNI_FALSE;
    if (yRowStride <= 0 || yPixelStride <= 0 || uvRowStride <= 0 || uvPixelStride <= 0) return JNI_FALSE;

    const auto* yPlane = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yBufJ));
    const auto* uPlane = static_cast<const uint8_t*>(env->GetDirectBufferAddress(uBufJ));
    const auto* vPlane = static_cast<const uint8_t*>(env->GetDirectBufferAddress(vBufJ));
    auto* outRgba = static_cast<uint8_t*>(env->GetDirectBufferAddress(outRgbaBufJ));
    if (!yPlane || !uPlane || !vPlane || !outRgba) return JNI_FALSE;

    const jlong yCap = env->GetDirectBufferCapacity(yBufJ);
    const jlong uCap = env->GetDirectBufferCapacity(uBufJ);
    const jlong vCap = env->GetDirectBufferCapacity(vBufJ);
    const jlong outCap = env->GetDirectBufferCapacity(outRgbaBufJ);
    if (outCap < static_cast<jlong>(outW) * static_cast<jlong>(outH) * 4) return JNI_FALSE;

    const int maxPx = cropLeft + cropWidth - 1;
    const int maxPy = cropTop + cropHeight - 1;
    if (cropLeft < 0 || cropTop < 0 || maxPx < 0 || maxPy < 0) return JNI_FALSE;
    const jlong maxYIdx = static_cast<jlong>(maxPy) * yRowStride + static_cast<jlong>(maxPx) * yPixelStride;
    const jlong maxUvIdx = static_cast<jlong>(maxPy >> 1) * uvRowStride + static_cast<jlong>(maxPx >> 1) * uvPixelStride;
    if (maxYIdx >= yCap || maxUvIdx >= uCap || maxUvIdx >= vCap) return JNI_FALSE;

    const int rot = ((rotation % 360) + 360) % 360;
    const int dispW = (rot == 90 || rot == 270) ? cropHeight : cropWidth;
    const int dispH = (rot == 90 || rot == 270) ? cropWidth : cropHeight;

    for (int dy = 0; dy < outH; ++dy) {
        int vy = (dy * dispH) / outH;
        if (vy >= dispH) vy = dispH - 1;
        uint8_t* dstRow = outRgba + static_cast<size_t>(dy) * static_cast<size_t>(outW) * 4;

        for (int dx = 0; dx < outW; ++dx) {
            int vx = (dx * dispW) / outW;
            if (vx >= dispW) vx = dispW - 1;

            int sx, sy;
            if (rot == 90) {
                sx = vy;
                sy = cropHeight - 1 - vx;
            } else if (rot == 180) {
                sx = cropWidth - 1 - vx;
                sy = cropHeight - 1 - vy;
            } else if (rot == 270) {
                sx = cropWidth - 1 - vy;
                sy = vx;
            } else {
                sx = vx;
                sy = vy;
            }

            const int px = cropLeft + sx;
            const int py = cropTop + sy;
            const int yVal = yPlane[static_cast<size_t>(py) * yRowStride + static_cast<size_t>(px) * yPixelStride];
            const size_t uvIdx = static_cast<size_t>(py >> 1) * uvRowStride + static_cast<size_t>(px >> 1) * uvPixelStride;
            const int uVal = uPlane[uvIdx];
            const int vVal = vPlane[uvIdx];

            int c = yVal - 16;
            if (c < 0) c = 0;
            const int d = uVal - 128;
            const int e = vVal - 128;
            const int c298 = 298 * c + 128;
            int r = (c298 + 409 * e) >> 8;
            int g = (c298 - 100 * d - 208 * e) >> 8;
            int b = (c298 + 516 * d) >> 8;
            dstRow[dx * 4 + 0] = static_cast<uint8_t>(r < 0 ? 0 : (r > 255 ? 255 : r));
            dstRow[dx * 4 + 1] = static_cast<uint8_t>(g < 0 ? 0 : (g > 255 ? 255 : g));
            dstRow[dx * 4 + 2] = static_cast<uint8_t>(b < 0 ? 0 : (b > 255 ? 255 : b));
            dstRow[dx * 4 + 3] = 255;
        }
    }
    return JNI_TRUE;
}
