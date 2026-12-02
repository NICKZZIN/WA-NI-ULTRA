package com.wmods.wppenhacer.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class WAFReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Sound Stickers run 100% natively inside WhatsApp via Xposed (zero background subprocess needed)
    }

    companion object {
        const val ACTION_WAKE_SOUNDBOT = "com.wmods.wppenhacer.WAKE_SOUNDBOT"
    }
}
