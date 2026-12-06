package com.wmods.wppenhacer.xposed.features.others

import com.wmods.wppenhacer.xposed.utils.Utils
import java.io.File

/**
 * Helper storage for Sound Sticker `.opus` cache files.
 *
 * Official Sound Sticker delivery (`134 -> 1 -> 26 -> 26` + HKDFv3 `streamingSidecar`)
 * is handled by the on-demand embedded Baileys engine (`SoundStickerBotService` + `SoundBotClient`),
 * so WhatsApp's own native Sound Sticker bubble, `🔊` icon, and audio player run 100% untouched
 * with zero Xposed UI view injection or global protobuf hooks.
 */
object SoundStickerEngine {

    fun saveLocalStickerSound(
        soundSha256Base64: String,
        opusBytes: ByteArray,
        @Suppress("UNUSED_PARAMETER") stickerPlainHashBase64: String? = null
    ): File? {
        if (soundSha256Base64.isBlank() || opusBytes.isEmpty()) return null
        return runCatching {
            val soundsDir = File(Utils.getAccountDataDir(), "files/Stickers/sounds").apply { mkdirs() }
            val safeName = soundSha256Base64.replace('/', '-').replace('+', '_').replace("=", "") + ".opus"
            File(soundsDir, safeName).apply { writeBytes(opusBytes) }
        }.getOrNull()
    }
}
