package com.wmods.wppenhacer.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.wmods.wppenhacer.service.SoundStickerBotService
import com.wmods.wppenhacer.utils.SoundBotClient

class WAFReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_WAKE_SOUNDBOT -> {
                SoundStickerBotService.start(context)
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val (hasSaved, _) = SoundBotClient.readSavedSessionFromDisk(context)
                if (hasSaved) {
                    SoundStickerBotService.schedulePeriodicSessionKeepAlive(context)
                    // Brief wake after reboot/update to refresh Signal pre-keys & mirror backups, then auto-hibernates in 90s!
                    SoundStickerBotService.start(context)
                }
            }
        }
    }

    companion object {
        const val ACTION_WAKE_SOUNDBOT = "com.wmods.wppenhacer.WAKE_SOUNDBOT"
    }
}
