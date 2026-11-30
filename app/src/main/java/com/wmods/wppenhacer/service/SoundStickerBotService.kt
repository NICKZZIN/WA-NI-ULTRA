package com.wmods.wppenhacer.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import com.wmods.wppenhacer.BuildConfig
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.activities.StickerBotActivity
import com.wmods.wppenhacer.xposed.features.others.StickerBotFeature
import java.io.File

/**
 * Isolated `:soundbot` Foreground Service running the embedded Node.js 24 LTS + Baileys 7
 * Sound-Sticker engine (`127.0.0.1:39871`).
 *
 * When turned OFF by the user (either from StickerBotActivity or the notification action),
 * this service stops foreground mode and terminates the entire `:soundbot` OS process,
 * guaranteeing 0 MB RAM and 0% battery consumption when disabled.
 */
class SoundStickerBotService : Service() {

    @Volatile
    private var nodeStarted = false

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            PreferenceManager.getDefaultSharedPreferences(this).edit(commit = true) {
                putBoolean(StickerBotFeature.PREF_SOUND_ENGINE_ENABLED, false)
            }
            sendBroadcast(Intent("${BuildConfig.APPLICATION_ID}.PREFS_CHANGED"))
            sendBroadcast(Intent(ACTION_ENGINE_STATE_CHANGED))
            shutdownProcess()
            return START_NOT_STICKY
        }

        ensureNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Iniciando motor de figurinhas com som..."))

        if (!nodeStarted) {
            nodeStarted = true
            acquireLightWakeLock()
            Thread({ runEmbeddedNodeDaemon() }, "WaeNodeDaemonStarter").start()
        }

        return START_STICKY
    }

    private fun runEmbeddedNodeDaemon() {
        try {
            val runtimeDir = File(filesDir, "soundbot").apply { mkdirs() }
            val dataDir = File(filesDir, "soundbot_data").apply { mkdirs() }
            val extBackupDir = runCatching {
                File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
                    "WA-NI-ULTRA/soundbot_sessao"
                ).apply { mkdirs() }
            }.getOrNull()?.takeIf { it.exists() && it.canWrite() }
            if (extBackupDir != null) {
                File(dataDir, "backup_path.txt").writeText(extBackupDir.absolutePath)
            }
            val bundleFile = File(runtimeDir, "daemon.bundle.cjs")
            val certFile = File(runtimeDir, "cacert.pem")
            val logFile = File(runtimeDir, "engine.log")

            extractAsset("soundbot/daemon.bundle.cjs", bundleFile)
            extractAsset("soundbot/cacert.pem", certFile)
            if (logFile.exists() && logFile.length() > 512 * 1024) {
                logFile.writeText("")
            }

            if (!NodeBridge.ensureLoaded()) {
                updateNotification("Erro ao carregar motor nativo (${NodeBridge.loadError ?: "arm64 necessário"})")
                return
            }

            updateNotification("Motor de Figurinhas com Som ativo (127.0.0.1)")
            sendBroadcast(Intent(ACTION_ENGINE_STATE_CHANGED))

            val args = arrayOf(
                "node",
                "--use-bundled-ca",
                "--stack-size=1024",
                bundleFile.absolutePath
            )
            NodeBridge.nativeStartNode(
                args,
                dataDir.absolutePath,
                certFile.absolutePath,
                logFile.absolutePath
            )
        } catch (t: Throwable) {
            updateNotification("Falha no motor sonoro: ${t.message}")
        } finally {
            releaseWakeLock()
        }
    }

    private fun extractAsset(assetPath: String, destFile: File) {
        assets.open(assetPath).use { input ->
            val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
            tmp.outputStream().use { out -> input.copyTo(out) }
            if (!destFile.exists() || destFile.length() != tmp.length()) {
                tmp.renameTo(destFile)
            } else {
                // Overwrite on version upgrade
                val prefs = getSharedPreferences("soundbot_internal", MODE_PRIVATE)
                val extractedVer = prefs.getInt("ver_$assetPath", -1)
                if (extractedVer != BuildConfig.VERSION_CODE) {
                    if (destFile.exists()) destFile.delete()
                    tmp.renameTo(destFile)
                    prefs.edit(commit = true) { putInt("ver_$assetPath", BuildConfig.VERSION_CODE) }
                } else {
                    tmp.delete()
                }
            }
        }
    }

    private fun acquireLightWakeLock() {
        runCatching {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WA-NI-ULTRA::SoundBotLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Motor de Figurinhas com Som",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Mantém o motor de figurinhas com som (/figsom) conectado em segundo plano"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, StickerBotActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, SoundStickerBotService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.launcher)
            .setContentTitle("WA-NI-ULTRA · Figurinhas com Som 🔊")
            .setContentText(statusText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, "Desligar Som", stopPending)
            .build()
    }

    private fun updateNotification(statusText: String) {
        runCatching {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(statusText))
        }
    }

    private fun shutdownProcess() {
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf() }
        Process.killProcess(Process.myPid())
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.wmods.wppenhacer.SOUNDBOT_START"
        const val ACTION_STOP = "com.wmods.wppenhacer.SOUNDBOT_STOP"
        const val ACTION_ENGINE_STATE_CHANGED = "com.wmods.wppenhacer.SOUNDBOT_STATE_CHANGED"

        private const val CHANNEL_ID = "wa_ni_ultra_soundbot_channel"
        private const val NOTIFICATION_ID = 39871

        @JvmStatic
        fun start(context: Context) {
            val intent = Intent(context, SoundStickerBotService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        @JvmStatic
        fun stop(context: Context) {
            runCatching {
                val stopIntent = Intent(context, SoundStickerBotService::class.java).apply {
                    action = ACTION_STOP
                }
                context.startService(stopIntent)
            }.onFailure {
                runCatching {
                    context.stopService(Intent(context, SoundStickerBotService::class.java))
                }
            }
        }
    }
}
