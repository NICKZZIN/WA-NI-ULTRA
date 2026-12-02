package com.wmods.wppenhacer.xposed.features.customization

import android.content.SharedPreferences
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Calendar
import java.util.Locale

class CustomTime(loader: ClassLoader, preferences: SharedPreferences) :
    Feature(loader, preferences) {

    override fun doHook() {
        val secondsToTime = xprefs.getBoolean("segundos", false)
        val ampm = xprefs.getBoolean("ampm", false)
        val textInHour = xprefs.getString("text_in_hour", "[TIME]") ?: "[TIME]"
        val defaultTimeTemplate = textInHour.isBlank() || textInHour == "[TIME]"

        if (!secondsToTime && !ampm && defaultTimeTemplate) return

        val secondsToTimeMethod = runCatching {
            Unobfuscator.loadTimeToSecondsMethod(classLoader)
        }.onFailure {
            logDebug("CustomTime method not found on this build", it)
        }.getOrNull() ?: return

        val pattern = if (ampm) {
            if (secondsToTime) "hh:mm:ss a" else "hh:mm a"
        } else {
            if (secondsToTime) "HH:mm:ss" else "HH:mm"
        }
        val formatter = DateTimeFormatter.ofPattern(pattern, Locale.US)
            .withZone(ZoneId.systemDefault())
        val hasTimeToken = textInHour.contains("[TIME]")

        logDebug(Unobfuscator.getMethodDescriptor(secondsToTimeMethod))
        secondsToTimeMethod.hook {
            after {
                val calendar = args.firstOrNull { it is Calendar } as? Calendar ?: return@after
                val formattedHour = formatter.format(Instant.ofEpochMilli(calendar.timeInMillis))
                result = when {
                    defaultTimeTemplate -> formattedHour
                    hasTimeToken -> textInHour.replace("[TIME]", formattedHour)
                    textInHour.isNotEmpty() -> "$textInHour $formattedHour"
                    else -> formattedHour
                }
            }
        }
    }

    override fun getPluginName(): String {
        return "Seconds To Time"
    }
}
