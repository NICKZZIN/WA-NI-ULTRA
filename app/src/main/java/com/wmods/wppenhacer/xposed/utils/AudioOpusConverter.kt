package com.wmods.wppenhacer.xposed.utils

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import com.wmods.wppenhacer.xposed.core.FeatureLoader
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.util.zip.ZipFile
import kotlin.math.max
import kotlin.math.min

object AudioOpusConverter {

    private const val TAG = "AudioOpusConverter"
    private const val OPUS_SAMPLE_RATE = 48_000
    private const val OPUS_CHANNEL_COUNT = 1
    private const val TIMEOUT_US = 10_000L

    @Volatile
    private var nativeLoaded = false

    @Volatile
    var lastError: String? = null
        private set

    init {
        ensureNativeLoaded()
    }

    /**
     * Loads `libaudio_opus_converter.so` (which includes `libopusenc` + `libwebp 1.5.0`)
     * reliably both inside `com.wmods.wppenhacer` and inside `com.whatsapp` / `com.whatsapp.w4b`.
     */
    @JvmStatic
    @Synchronized
    fun ensureNativeLoaded(): Boolean {
        if (nativeLoaded) return true

        try {
            System.loadLibrary("audio_opus_converter")
            nativeLoaded = true
            lastError = null
            return true
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
        }

        val moduleInfo = runCatching { FeatureLoader.moduleContext.applicationInfo }.getOrNull()
        if (moduleInfo != null) {
            val nativeDir = moduleInfo.nativeLibraryDir
            if (!nativeDir.isNullOrEmpty()) {
                val soFile = File(nativeDir, "libaudio_opus_converter.so")
                if (soFile.exists() && soFile.canRead()) {
                    try {
                        System.load(soFile.absolutePath)
                        nativeLoaded = true
                        lastError = null
                        return true
                    } catch (t: Throwable) {
                        lastError = "Stage2(${soFile.absolutePath}): ${t.message}"
                    }
                }
            }

            val sourceApk = moduleInfo.sourceDir
            if (!sourceApk.isNullOrEmpty()) {
                for (abi in Build.SUPPORTED_ABIS) {
                    try {
                        System.load("$sourceApk!/lib/$abi/libaudio_opus_converter.so")
                        nativeLoaded = true
                        lastError = null
                        return true
                    } catch (_: Throwable) {
                    }
                }
            }

            val hostApp = runCatching { Utils.application }.getOrNull()
            if (!sourceApk.isNullOrEmpty() && hostApp != null) {
                try {
                    ZipFile(sourceApk).use { zip ->
                        for (abi in Build.SUPPORTED_ABIS) {
                            val entry = zip.getEntry("lib/$abi/libaudio_opus_converter.so") ?: continue
                            val outDir = File(hostApp.codeCacheDir, "wae_jni").apply { mkdirs() }
                            val outSo = File(outDir, "libaudio_opus_converter_${abi}_${entry.crc}.so")
                            if (!outSo.exists() || outSo.length() != entry.size) {
                                if (outSo.exists()) {
                                    outSo.setWritable(true)
                                    outSo.delete()
                                }
                                zip.getInputStream(entry).use { input ->
                                    outSo.outputStream().use { output -> input.copyTo(output) }
                                }
                                outSo.setReadable(true, false)
                                outSo.setExecutable(true, false)
                                outSo.setReadOnly()
                            }
                            try {
                                System.load(outSo.absolutePath)
                                nativeLoaded = true
                                lastError = null
                                return true
                            } catch (e: Throwable) {
                                lastError = "Stage4($abi): ${e.message}"
                            }
                        }
                    }
                } catch (t: Throwable) {
                    lastError = "Stage4: ${t.javaClass.simpleName}: ${t.message}"
                    Log.e(TAG, "Stage 4 load failed", t)
                }
            }
        }
        return false
    }

    @JvmStatic
    private external fun nativeInitOpusEncoder(
        outputPath: String,
        sampleRate: Int,
        channels: Int,
        bitrateBps: Int
    ): Long

    @JvmStatic
    private external fun nativeEncodeOpus(handle: Long, pcmData: ByteArray, lengthBytes: Int)

    @JvmStatic
    private external fun nativeCloseOpusEncoder(handle: Long)

    /**
     * Converts & trims the audio track of [filePath] into a 48 kHz mono Ogg/Opus file up to 60s
     * using zero-accumulation PCM streaming (<32 KB Java heap even for 60s tracks!) and sub-packet
     * microsecond start alignment (`asetpts=PTS-STARTPTS`) matching nickzzap/zapfast.
     */
    @JvmStatic
    @JvmOverloads
    fun convert(
        filePath: String,
        maxDurationUs: Long = 60_000_000L,
        outputDir: File? = null,
        startUs: Long = 0L,
        autoFindLoudest: Boolean = false
    ): File? {
        val srcFile = File(filePath)
        if (!srcFile.exists() || srcFile.length() == 0L) {
            lastError = "Arquivo de origem não encontrado: $filePath"
            return null
        }

        val targetDir = outputDir?.apply { mkdirs() } ?: srcFile.parentFile
        val outFile = File(targetDir, "voice_note_${System.currentTimeMillis()}.opus")

        if (startUs <= 0L && !autoFindLoudest && isAlreadyShortOggOpus(srcFile, maxDurationUs)) {
            return runCatching {
                srcFile.copyTo(outFile, overwrite = true)
                outFile
            }.getOrNull()
        }

        if (!ensureNativeLoaded()) {
            Log.e(TAG, "Native opus library unavailable: $lastError")
            return null
        }

        val effectiveStartUs = if (autoFindLoudest && startUs <= 0L && maxDurationUs < Long.MAX_VALUE / 2) {
            runCatching { findLoudestWindowStartUs(filePath, maxDurationUs) }.getOrDefault(0L)
        } else {
            startUs.coerceAtLeast(0L)
        }

        // Adaptive VBR bitrate matching nickzzap/zapfast: 64 kbps (<=15.5s), 48 kbps (15.5..40s), 36 kbps (40..60s)
        val durationSec = if (maxDurationUs >= Long.MAX_VALUE / 2) 15.0 else (maxDurationUs / 1_000_000.0)
        val bitrateBps = when {
            durationSec <= 15.5 -> 64_000
            durationSec <= 40.0 -> 48_000
            else -> 36_000
        }

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoderHandle: Long = 0

        try {
            setDataSourceSafe(extractor, filePath)
            val audioTrack = selectAudioTrack(extractor)
            if (audioTrack < 0) {
                lastError = "Sem faixa de áudio no arquivo"
                return null
            }

            extractor.selectTrack(audioTrack)
            if (effectiveStartUs > 0L) {
                // Seek 200ms earlier (`-ss fast`) so AAC MDCT overlap-add window is primed at exact `effectiveStartUs` (`-ss fine`)
                extractor.seekTo((effectiveStartUs - 200_000L).coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            val inputFormat = extractor.getTrackFormat(audioTrack)
            val inputMime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IOException("MIME de áudio ausente")

            decoder = MediaCodec.createDecoderByType(inputMime)
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()

            encoderHandle = nativeInitOpusEncoder(
                outFile.absolutePath,
                OPUS_SAMPLE_RATE,
                OPUS_CHANNEL_COUNT,
                bitrateBps
            )
            if (encoderHandle == 0L) {
                throw IOException("Falha ao iniciar libopusenc em ${outFile.absolutePath}")
            }

            val writtenBytes = transcodeStreaming(
                extractor = extractor,
                decoder = decoder,
                encoderHandle = encoderHandle,
                startUs = effectiveStartUs,
                maxDurationUs = maxDurationUs
            )
            nativeCloseOpusEncoder(encoderHandle)
            encoderHandle = 0L

            if (writtenBytes < OPUS_SAMPLE_RATE * 2 / 10 || !outFile.exists() || outFile.length() < 120L) {
                lastError = "Faixa de áudio curta demais ou muda (${writtenBytes}B PCM)"
                if (outFile.exists()) outFile.delete()
                return null
            }
            lastError = null
            return outFile
        } catch (e: Throwable) {
            lastError = "${e.javaClass.simpleName}: ${e.message}"
            Log.e(TAG, "Conversion failed", e)
            if (outFile.exists()) outFile.delete()
            return null
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
            runCatching { if (encoderHandle != 0L) nativeCloseOpusEncoder(encoderHandle) }
        }
    }

    /**
     * Reads exact duration in seconds of an Ogg/Opus buffer from its final `OggS` granule position
     * minus `OpusHead` pre-skip at 48 kHz.
     */
    @JvmStatic
    fun readOggOpusSeconds(oggBytes: ByteArray): Double {
        if (oggBytes.size < 64) return 0.0
        val headIdx = indexOfAscii(oggBytes, "OpusHead")
        val preSkip = if (headIdx >= 0 && headIdx + 12 <= oggBytes.size) {
            ((oggBytes[headIdx + 11].toInt() and 0xFF) shl 8) or (oggBytes[headIdx + 10].toInt() and 0xFF)
        } else {
            0
        }
        val lastOgg = lastIndexOfAscii(oggBytes, "OggS")
        if (lastOgg < 0 || lastOgg + 14 > oggBytes.size) return 0.0
        val granule = ByteBuffer.wrap(oggBytes, lastOgg + 6, 8).order(ByteOrder.LITTLE_ENDIAN).long
        if (granule < 0L) return 0.0
        return ((granule - preSkip).coerceAtLeast(0L)).toDouble() / 48_000.0
    }

    private fun isAlreadyShortOggOpus(file: File, maxDurationUs: Long): Boolean {
        if (file.length() > 480_000L || file.length() < 120L) return false
        return runCatching {
            val header = ByteArray(min(file.length().toInt(), 8192))
            FileInputStream(file).use { it.read(header) }
            if (indexOfAscii(header, "OggS") != 0 || indexOfAscii(header, "OpusHead") < 0) {
                return@runCatching false
            }
            val bytes = file.readBytes()
            val secs = readOggOpusSeconds(bytes)
            secs > 0.15 && (secs * 1_000_000.0) <= maxDurationUs.toDouble() + 150_000.0
        }.getOrDefault(false)
    }

    private fun indexOfAscii(haystack: ByteArray, needle: String): Int {
        val n = needle.toByteArray(Charsets.US_ASCII)
        if (haystack.size < n.size) return -1
        outer@ for (i in 0..(haystack.size - n.size)) {
            for (j in n.indices) {
                if (haystack[i + j] != n[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun lastIndexOfAscii(haystack: ByteArray, needle: String): Int {
        val n = needle.toByteArray(Charsets.US_ASCII)
        if (haystack.size < n.size) return -1
        outer@ for (i in (haystack.size - n.size) downTo 0) {
            for (j in n.indices) {
                if (haystack[i + j] != n[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun setDataSourceSafe(extractor: MediaExtractor, filePath: String) {
        val file = File(filePath)
        if (file.exists()) {
            try {
                FileInputStream(file).use { fis ->
                    extractor.setDataSource(fis.fd)
                }
                return
            } catch (_: Throwable) {
            }
        }
        extractor.setDataSource(filePath)
    }

    private fun findLoudestWindowStartUs(filePath: String, windowDurationUs: Long): Long {
        val extractor = MediaExtractor()
        try {
            setDataSourceSafe(extractor, filePath)
            val track = selectAudioTrack(extractor)
            if (track < 0) return 0L
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val totalDurationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }
            if (totalDurationUs <= windowDurationUs || totalDurationUs <= 0L) return 0L

            val sampleBuf = ByteBuffer.allocate(32 * 1024)
            val timesUs = ArrayList<Long>(512)
            val energies = ArrayList<Double>(512)
            val maxScanUs = min(totalDurationUs, 180_000_000L)

            while (true) {
                val size = extractor.readSampleData(sampleBuf, 0)
                if (size < 0) break
                val pts = extractor.sampleTime
                if (pts > maxScanUs) break
                if (pts >= 0L && size > 0) {
                    var sum = 0.0
                    for (i in 0 until size) {
                        val v = sampleBuf.get(i).toInt()
                        sum += (v * v).toDouble()
                    }
                    timesUs.add(pts)
                    energies.add(sum / size)
                }
                if (!extractor.advance()) break
            }

            if (timesUs.size < 4) return 0L
            var bestStartUs = 0L
            var bestScore = -1.0
            for (i in timesUs.indices) {
                val startCandidate = timesUs[i]
                if (startCandidate + windowDurationUs > totalDurationUs) break
                var score = 0.0
                var j = i
                while (j < timesUs.size && timesUs[j] - startCandidate <= windowDurationUs) {
                    score += energies[j]
                    j++
                }
                if (score > bestScore * 1.001) {
                    bestScore = score
                    bestStartUs = startCandidate
                }
            }
            return bestStartUs.coerceAtLeast(0L)
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Streams decoded PCM directly into `libopusenc` packet-by-packet with ZERO full-track Java heap allocation
     * and exact sub-packet trimming at [startUs] (`asetpts=PTS-STARTPTS`).
     */
    private fun transcodeStreaming(
        extractor: MediaExtractor,
        decoder: MediaCodec,
        encoderHandle: Long,
        startUs: Long,
        maxDurationUs: Long
    ): Int {
        val decoderInfo = MediaCodec.BufferInfo()
        var extractorDone = false
        var decoderDone = false
        var inputSampleRate = OPUS_SAMPLE_RATE
        var inputChannels = 1
        var checkedLeadingGap = false

        val endLimitUs = if (maxDurationUs >= Long.MAX_VALUE / 2) 60_000_000L else maxDurationUs
        val maxEndPtsUs = startUs + endLimitUs
        val maxPcmBytes = (((endLimitUs * OPUS_SAMPLE_RATE) / 1_000_000L).toInt().coerceAtLeast(1)) * 2
        val fadeSamples = (OPUS_SAMPLE_RATE * 12) / 1000 // 12ms smooth fade-in & fade-out

        var totalPcmBytes = 0

        while (!decoderDone) {
            if (!extractorDone) {
                val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                if (inIdx >= 0) {
                    val inBuf = decoder.getInputBuffer(inIdx)
                    val sampleSize = inBuf?.let { extractor.readSampleData(it, 0) } ?: -1
                    val pts = extractor.sampleTime
                    if (sampleSize < 0 || (pts > maxEndPtsUs + 250_000L)) {
                        decoder.queueInputBuffer(
                            inIdx,
                            0,
                            0,
                            0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        extractorDone = true
                    } else {
                        decoder.queueInputBuffer(inIdx, 0, sampleSize, pts.coerceAtLeast(0L), 0)
                        extractor.advance()
                    }
                }
            }

            val outIdx = decoder.dequeueOutputBuffer(decoderInfo, TIMEOUT_US)
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val fmt = decoder.outputFormat
                inputSampleRate =
                    if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else OPUS_SAMPLE_RATE
                inputChannels =
                    if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1
            } else if (outIdx >= 0) {
                val pcmBuf = decoder.getOutputBuffer(outIdx)
                val eos = (decoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0

                if (decoderInfo.size > 0 && pcmBuf != null) {
                    pcmBuf.position(decoderInfo.offset)
                    pcmBuf.limit(decoderInfo.offset + decoderInfo.size)

                    val resampled = resampleAndDownmix(pcmBuf, inputSampleRate, inputChannels)
                    if (resampled.isNotEmpty()) {
                        val packetSamples48k = resampled.size / 2
                        val packetDurUs = (packetSamples48k.toLong() * 1_000_000L) / OPUS_SAMPLE_RATE
                        val pktStartUs = decoderInfo.presentationTimeUs
                        val pktEndUs = pktStartUs + packetDurUs

                        if (pktEndUs > startUs && totalPcmBytes < maxPcmBytes) {
                            // Sub-packet trim if this packet starts before startUs (`asetpts=PTS-STARTPTS`)
                            var byteOffset = 0
                            if (pktStartUs < startUs) {
                                val skipSamples = (((startUs - pktStartUs) * OPUS_SAMPLE_RATE) / 1_000_000L)
                                    .toInt()
                                    .coerceIn(0, packetSamples48k)
                                byteOffset = skipSamples * 2
                            } else if (!checkedLeadingGap) {
                                checkedLeadingGap = true
                                val gapUs = pktStartUs - startUs
                                if (gapUs in 20_000L..400_000L) {
                                    val padBytes = ((((gapUs * OPUS_SAMPLE_RATE) / 1_000_000L).toInt()) * 2)
                                        .coerceAtMost(maxPcmBytes - totalPcmBytes) and 0x7FFFFFFE
                                    if (padBytes > 0) {
                                        val silence = ByteArray(padBytes)
                                        nativeEncodeOpus(encoderHandle, silence, padBytes)
                                        totalPcmBytes += padBytes
                                    }
                                }
                            }
                            checkedLeadingGap = true

                            val available = resampled.size - byteOffset
                            val take = min(available, maxPcmBytes - totalPcmBytes) and 0x7FFFFFFE
                            if (take > 0) {
                                val slice = if (byteOffset == 0 && take == resampled.size) {
                                    resampled
                                } else {
                                    resampled.copyOfRange(byteOffset, byteOffset + take)
                                }

                                // Smooth 12ms fade-in at stream start & 12ms fade-out near maxPcmBytes
                                applyStreamingEdgeFade(
                                    chunk = slice,
                                    chunkLenBytes = take,
                                    streamSampleOffset = totalPcmBytes / 2,
                                    maxStreamSamples = maxPcmBytes / 2,
                                    fadeSamples = fadeSamples
                                )

                                nativeEncodeOpus(encoderHandle, slice, take)
                                totalPcmBytes += take
                            }
                        }
                    }
                }

                decoder.releaseOutputBuffer(outIdx, false)
                if (eos || totalPcmBytes >= maxPcmBytes) decoderDone = true
            }
        }

        return totalPcmBytes
    }

    private fun applyStreamingEdgeFade(
        chunk: ByteArray,
        chunkLenBytes: Int,
        streamSampleOffset: Int,
        maxStreamSamples: Int,
        fadeSamples: Int
    ) {
        if (fadeSamples <= 1) return
        val count = chunkLenBytes / 2
        val fadeOutStart = max(fadeSamples, maxStreamSamples - fadeSamples)
        if (streamSampleOffset >= fadeSamples && streamSampleOffset + count <= fadeOutStart) {
            return
        }
        for (i in 0 until count) {
            val globalIdx = streamSampleOffset + i
            val factor = when {
                globalIdx < fadeSamples -> globalIdx.toFloat() / fadeSamples.toFloat()
                globalIdx >= fadeOutStart -> ((maxStreamSamples - 1 - globalIdx).coerceAtLeast(0)).toFloat() / fadeSamples.toFloat()
                else -> 1.0f
            }
            if (factor < 0.999f) {
                val off = i * 2
                val s = ((chunk[off + 1].toInt() shl 8) or (chunk[off].toInt() and 0xFF)).toShort()
                val faded = (s * factor).toInt().toShort()
                chunk[off] = (faded.toInt() and 0xFF).toByte()
                chunk[off + 1] = ((faded.toInt() shr 8) and 0xFF).toByte()
            }
        }
    }

    private fun resampleAndDownmix(
        pcmBuf: ByteBuffer,
        inSampleRate: Int,
        inChannels: Int
    ): ByteArray {
        pcmBuf.order(ByteOrder.LITTLE_ENDIAN)
        val shortBuf = pcmBuf.asShortBuffer()
        val numInputFrames = shortBuf.remaining() / inChannels
        if (numInputFrames <= 0) return ByteArray(0)

        val outSampleRate = OPUS_SAMPLE_RATE
        val numOutputFrames = (numInputFrames.toLong() * outSampleRate / inSampleRate).toInt()
        val outBytes = ByteArray(numOutputFrames * 2)

        for (i in 0 until numOutputFrames) {
            val inPos = i.toFloat() * inSampleRate / outSampleRate
            val inIdx1 = inPos.toInt()
            val inIdx2 = min(inIdx1 + 1, numInputFrames - 1)
            val frac = inPos - inIdx1

            val s1 = getMonoSample(shortBuf, inIdx1, inChannels)
            val s2 = getMonoSample(shortBuf, inIdx2, inChannels)

            var interpolated = s1 + frac * (s2 - s1)
            if (interpolated > 32767.0f) interpolated = 32767.0f
            if (interpolated < -32768.0f) interpolated = -32768.0f

            val outSample = interpolated.toInt().toShort()
            outBytes[i * 2] = (outSample.toInt() and 0xFF).toByte()
            outBytes[i * 2 + 1] = ((outSample.toInt() shr 8) and 0xFF).toByte()
        }
        return outBytes
    }

    private fun getMonoSample(buf: ShortBuffer, frameIndex: Int, channels: Int): Float {
        return if (channels == 1) {
            buf.get(frameIndex).toFloat()
        } else {
            val left = buf.get(frameIndex * channels).toFloat()
            val right = buf.get(frameIndex * channels + 1).toFloat()
            (left + right) / 2.0f
        }
    }

    private fun selectAudioTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME)
            if (mime != null && mime.startsWith("audio/")) return i
        }
        return -1
    }
}
