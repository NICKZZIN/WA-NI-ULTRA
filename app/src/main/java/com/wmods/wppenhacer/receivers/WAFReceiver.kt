package com.wmods.wppenhacer.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.preference.PreferenceManager
import com.wmods.wppenhacer.service.SoundStickerBotService
import com.wmods.wppenhacer.xposed.features.others.StickerBotFeature

class WAFReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_WAKE_SOUNDBOT,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val prefs = PreferenceManager.getDefaultSharedPreferences(context)
                if (prefs.getBoolean(StickerBotFeature.PREF_SOUND_ENGINE_ENABLED, false)) {
                    runCatching { SoundStickerBotService.start(context) }
                }
            }
        }
    }

    companion object {
        const val ACTION_WAKE_SOUNDBOT = "com.wmods.wppenhacer.WAKE_SOUNDBOT"
    }
}
