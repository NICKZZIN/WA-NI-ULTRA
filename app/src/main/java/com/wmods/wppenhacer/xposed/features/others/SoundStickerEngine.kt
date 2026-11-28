package com.wmods.wppenhacer.xposed.features.others

import com.wmods.wppenhacer.xposed.utils.Utils
import java.io.File

/**
 * Helper storage for Sound Sticker `.opus` cache files.
 *
 * Official Sound Sticker delivery is handled by the embedded Node.js + Baileys engine
 * (`SoundStickerBotService` + `SoundBotClient`), so WhatsApp's own native Sound Sticker
 * bubble, speaker icon, Favorite storage, and audio player run 100% untouched.
 */
object SoundStickerEngine {

    fun saveLocalStickerSound(soundSha256Base64: String, opusBytes: ByteArray): File? {
        if (soundSha256Base64.isBlank() || opusBytes.isEmpty()) return null
        return runCatching {
            val soundsDir = File(Utils.getAccountDataDir(), "files/Stickers/sounds").apply { mkdirs() }
            val safeName = soundSha256Base64.replace('/', '-').replace('+', '_').replace("=", "") + ".opus"
            File(soundsDir, safeName).apply { writeBytes(opusBytes) }
        }.getOrNull()
    }
}
