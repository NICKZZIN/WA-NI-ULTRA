package com.wmods.wppenhacer.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.activities.StickerBotActivity
import com.wmods.wppenhacer.receivers.WAFReceiver
import com.wmods.wppenhacer.utils.MessageHistoryBackupManager
import com.wmods.wppenhacer.utils.SoundBotClient
import java.io.File

/**
 * Isolated On-Demand `:soundbot` Foreground Service running Node.js 24 LTS + Baileys 7 (`127.0.0.1:39871`).
 *
 * - Wakes ONLY when a command (`/fig`, `/s`, `/figsom`, `/ss`, or hold-on-media button) is triggered
 *   or while `StickerBotActivity` is open.
 * - Automatically flushes session credentials to 3 mirrors (internal + shadow + Documents/Download)
 *   and terminates `:soundbot` after 90s of inactivity (`0%` battery and `0 MB` RAM when idle!).
 * - Watches `ConnectivityManager.NetworkCallback` so Wi-Fi <-> 4G/5G switches reconnect immediately.
 */
class SoundStickerBotService : Service() {

    @Volatile
    private var nodeStarted = false

    private var wakeLock: PowerManager.WakeLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            sendBroadcast(Intent(ACTION_ENGINE_STATE_CHANGED))
            shutdownProcess()
            return START_NOT_STICKY
        }

        ensureNotificationChannel()
        runCatching {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            }
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification("Motor sob demanda ativo (hiberna sozinho após o envio)"),
                fgsType
            )
        }
        schedulePeriodicSessionKeepAlive(this)

        if (!nodeStarted) {
            nodeStarted = true
            acquireTimedWakeLock()
            registerNetworkWatcher()
            Thread({ runEmbeddedNodeDaemon() }, "WaeNodeDaemonStarter").start()
        } else {
            Thread({ SoundBotClient.pokeNetwork() }, "WaeNodePoke").start()
        }

        return START_NOT_STICKY
    }

    private fun runEmbeddedNodeDaemon() {
        try {
            val runtimeDir = File(filesDir, "soundbot").apply { mkdirs() }
            val dataDir = File(filesDir, "soundbot_data").apply { mkdirs() }

            val backupDirs = collectExternalSessionBackupDirs(this)
            if (backupDirs.isNotEmpty()) {
                File(dataDir, "backup_path.txt").writeText(
                    backupDirs.joinToString("\n") { it.absolutePath },
                    Charsets.UTF_8
                )
            }

            val bundleFile = File(runtimeDir, "daemon.bundle.cjs")
            val certFile = File(runtimeDir, "cacert.pem")
            val logFile = File(runtimeDir, "engine.log")

            extractAssetAlwaysFresh("soundbot/daemon.bundle.cjs", bundleFile)
            extractAssetAlwaysFresh("soundbot/cacert.pem", certFile)
            if (logFile.exists() && logFile.length() > 512 * 1024) {
                logFile.writeText("")
            }

            if (!NodeBridge.ensureLoaded()) {
                updateNotification("Erro ao carregar motor nativo (${NodeBridge.loadError ?: "arm64 necessário"})")
                return
            }

            updateNotification("Conectado sob demanda · hiberna em 2 min sem uso")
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
            updateNotification("Falha no motor do bot: ${t.message}")
        } finally {
            unregisterNetworkWatcher()
            releaseWakeLock()
            sendBroadcast(Intent(ACTION_ENGINE_STATE_CHANGED))
            shutdownProcess()
        }
    }

    private fun registerNetworkWatcher() {
        runCatching {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Thread({ SoundBotClient.pokeNetwork() }, "WaeNetRestore").start()
                }
            }
            cm.registerNetworkCallback(req, cb)
            networkCallback = cb
        }
    }

    private fun unregisterNetworkWatcher() {
        runCatching {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            networkCallback?.let { cm.unregisterNetworkCallback(it) }
            networkCallback = null
        }
    }

    private fun extractAssetAlwaysFresh(assetPath: String, destFile: File) {
        assets.open(assetPath).use { input ->
            val bytes = input.readBytes()
            if (!destFile.exists() || destFile.length() != bytes.size.toLong()) {
                val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
                tmp.writeBytes(bytes)
                if (destFile.exists()) destFile.delete()
                tmp.renameTo(destFile)
            } else {
                val prefs = getSharedPreferences("soundbot_internal", MODE_PRIVATE)
                val lastHash = prefs.getInt("size_hash_$assetPath", 0)
                val curHash = bytes.contentHashCode()
                if (lastHash != curHash) {
                    val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
                    tmp.writeBytes(bytes)
                    destFile.delete()
                    tmp.renameTo(destFile)
                    prefs.edit().putInt("size_hash_$assetPath", curHash).commit()
                }
            }
        }
    }

    private fun acquireTimedWakeLock() {
        runCatching {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WA-NI-ULTRA::OnDemandBotLock").apply {
                setReferenceCounted(false)
                // Cap wakelock to 5 minutes max so battery is 100% protected even if killed abnormally
                acquire(5 * 60 * 1000L)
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
                "Motor do Bot (Sob Demanda)",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Ativa rapidamente apenas durante comandos /fig, /s, /figsom e /ss e hiberna em seguida"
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
            .setContentTitle("WA-NI-ULTRA · Bot Sob Demanda")
            .setContentText(statusText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, "Hibernar Agora", stopPending)
            .build()
    }

    private fun updateNotification(statusText: String) {
        runCatching {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(statusText))
        }
    }

    private fun shutdownProcess() {
        unregisterNetworkWatcher()
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf() }
        Process.killProcess(Process.myPid())
    }

    override fun onDestroy() {
        unregisterNetworkWatcher()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.wmods.wppenhacer.SOUNDBOT_START"
        const val ACTION_STOP = "com.wmods.wppenhacer.SOUNDBOT_STOP"
        const val ACTION_ENGINE_STATE_CHANGED = "com.wmods.wppenhacer.SOUNDBOT_STATE_CHANGED"

        private const val CHANNEL_ID = "wa_ni_ultra_soundbot_ondemand"
        private const val NOTIFICATION_ID = 39871

        @JvmStatic
        fun collectExternalSessionBackupDirs(context: Context): List<File> {
            val out = ArrayList<File>(2)
            runCatching {
                val docDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
                    "WA-NI-ULTRA/soundbot_sessao"
                ).apply { mkdirs() }
                if (docDir.exists() && docDir.canWrite()) out.add(docDir)
            }
            runCatching {
                val dlBase = MessageHistoryBackupManager.resolveDeviceDownloadsDirectory()
                val dlDir = File(dlBase, "WA-NI-ULTRA/.soundbot_sessao").apply { mkdirs() }
                if (dlDir.exists() && dlDir.canWrite() && out.none { it.absolutePath == dlDir.absolutePath }) {
                    out.add(dlDir)
                }
            }
            return out
        }

        @JvmStatic
        fun schedulePeriodicSessionKeepAlive(context: Context) {
            runCatching {
                val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val intent = Intent(context, WAFReceiver::class.java).apply {
                    action = WAFReceiver.ACTION_WAKE_SOUNDBOT
                }
                val pi = PendingIntent.getBroadcast(
                    context,
                    39872,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                // Brief wake once every 5 days refreshes WhatsApp's 14-day Linked Device timer and re-hibernates in 90s
                val fiveDaysMs = 5L * 24L * 60L * 60L * 1000L
                am.setInexactRepeating(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + fiveDaysMs,
                    fiveDaysMs,
                    pi
                )
            }
        }

        @JvmStatic
        fun start(context: Context) {
            val intent = Intent(context, SoundStickerBotService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure {
                runCatching { context.startService(intent) }
            }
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
