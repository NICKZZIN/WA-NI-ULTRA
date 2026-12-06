package com.wmods.wppenhacer.xposed.bridge.providers

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.wmods.wppenhacer.service.SoundStickerBotService
import com.wmods.wppenhacer.utils.SoundBotClient
import com.wmods.wppenhacer.xposed.bridge.service.HookBinder

class HookProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == "getHookBinder") {
            val result = Bundle()
            result.putBinder("binder", HookBinder)
            return result
        }
        if (method == "wakeSoundBot") {
            val ctx = context ?: return null
            val (hasSaved, savedPhone) = SoundBotClient.readSavedSessionFromDisk(ctx)
            val shouldStart = hasSaved || arg == "force"
            if (shouldStart) {
                SoundStickerBotService.start(ctx)
            }
            return Bundle().apply {
                putBoolean("hasSavedSession", hasSaved)
                putString("savedPhone", savedPhone)
                putBoolean("started", shouldStart)
            }
        }
        return null
    }

    override fun query(
        uri: Uri,
        projection: Array<String?>?,
        selection: String?,
        selectionArgs: Array<String?>?,
        sortOrder: String?
    ): Cursor? {
        return null
    }

    override fun getType(uri: Uri): String {
        return ""
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        return null
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String?>?): Int {
        return 0
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<String?>?
    ): Int {
        return 0
    }
}
