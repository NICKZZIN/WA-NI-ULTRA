package com.wmods.wppenhacer.utils

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.topjohnwu.superuser.Shell
import com.wmods.wppenhacer.BuildConfig
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-app APK updater supporting both:
 * - Automatic direct installation via Root (`cat apk | pm install -r -d -S <size>`)
 * - Manual installation via Android Package Installer (`FileProvider` + `ACTION_VIEW`)
 *
 * The user's preference (`PREF_UPDATE_INSTALL_MODE`) is prompted on first use and can be changed
 * anytime in App Settings (`AboutActivity`).
 */
object ApkUpdater {

    const val PREF_UPDATE_INSTALL_MODE = "update_install_mode"
    const val MODE_ASK = "ask"
    const val MODE_AUTO_ROOT = "auto_root"
    const val MODE_MANUAL = "manual"

    private val mainHandler = Handler(Looper.getMainLooper())

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun getInstallMode(context: Context): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        return prefs.getString(PREF_UPDATE_INSTALL_MODE, MODE_ASK) ?: MODE_ASK
    }

    fun setInstallMode(context: Context, mode: String) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit { putString(PREF_UPDATE_INSTALL_MODE, mode) }
    }

    fun getModeDisplayLabel(mode: String): String = when (mode) {
        MODE_AUTO_ROOT -> "Instalar automaticamente (Root)"
        MODE_MANUAL -> "Instalar manualmente"
        else -> "Perguntar na 1ª vez"
    }

    /**
     * Entry point called from the Update Dialog's "Baixar e Instalar" button.
     */
    fun startUpdateFlow(activity: Activity, apkUrl: String, versionLabel: String) {
        if (apkUrl.isBlank() || !apkUrl.contains(".apk", ignoreCase = true)) {
            Toast.makeText(activity, "Link direto do APK não disponível nesta release.", Toast.LENGTH_LONG).show()
            return
        }

        val mode = getInstallMode(activity)
        if (mode == MODE_ASK) {
            MaterialAlertDialogBuilder(activity)
                .setTitle("Como deseja instalar atualizações?")
                .setMessage(
                    "Escolha se prefere que o WA-NI-ULTRA instale o APK automaticamente via Root ou abra o instalador manual do Android.\n\nVocê pode alterar essa opção a qualquer momento nas Configurações do app."
                )
                .setPositiveButton("Sempre automático (Root)") { _, _ ->
                    setInstallMode(activity, MODE_AUTO_ROOT)
                    downloadAndInstall(activity, apkUrl, versionLabel, autoRoot = true)
                }
                .setNeutralButton("Sempre manual") { _, _ ->
                    setInstallMode(activity, MODE_MANUAL)
                    downloadAndInstall(activity, apkUrl, versionLabel, autoRoot = false)
                }
                .setNegativeButton("Cancelar", null)
                .show()
        } else {
            downloadAndInstall(activity, apkUrl, versionLabel, autoRoot = (mode == MODE_AUTO_ROOT))
        }
    }

    private fun downloadAndInstall(
        activity: Activity,
        apkUrl: String,
        versionLabel: String,
        autoRoot: Boolean
    ) {
        val cancelled = AtomicBoolean(false)
        var activeCall: Call? = null

        val dp = activity.resources.displayMetrics.density
        val pad = (20 * dp).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad / 2)
        }
        val statusText = TextView(activity).apply {
            text = "Conectando ao GitHub Releases ($versionLabel)..."
            textSize = 14f
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (14 * dp).toInt()
            }
        }
        container.addView(statusText)
        container.addView(progressBar)

        val progressDialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Baixando atualização")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("Cancelar") { dlg, _ ->
                cancelled.set(true)
                runCatching { activeCall?.cancel() }
                dlg.dismiss()
            }
            .create()
        progressDialog.show()

        Thread({
            val updatesDir = File(activity.cacheDir, "updates").apply { mkdirs() }
            // Clean previous APKs
            updatesDir.listFiles()?.forEach { runCatching { it.delete() } }
            val apkFile = File(updatesDir, "wa_ni_ultra_update.apk")

            try {
                val request = Request.Builder()
                    .url(apkUrl)
                    .header("User-Agent", "WA-NI-ULTRA/${BuildConfig.VERSION_CODE}")
                    .build()
                val call = downloadClient.newCall(request)
                activeCall = call

                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IllegalStateException("HTTP ${response.code} ao baixar APK.")
                    }
                    val body = response.body
                    val totalBytes = body.contentLength()
                    var downloaded = 0L
                    var lastUiMs = 0L

                    body.byteStream().use { input ->
                        FileOutputStream(apkFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                if (cancelled.get()) {
                                    throw InterruptedException("Download cancelado.")
                                }
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                downloaded += read

                                val now = System.currentTimeMillis()
                                if (now - lastUiMs >= 120L) {
                                    lastUiMs = now
                                    val dlMb = downloaded / (1024f * 1024f)
                                    mainHandler.post {
                                        if (activity.isDestroyed) return@post
                                        if (totalBytes > 0L) {
                                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                            val totMb = totalBytes / (1024f * 1024f)
                                            progressBar.isIndeterminate = false
                                            progressBar.progress = pct
                                            statusText.text = String.format(
                                                Locale.US,
                                                "Baixando %s... %d%% (%.1f / %.1f MB)",
                                                versionLabel,
                                                pct,
                                                dlMb,
                                                totMb
                                            )
                                        } else {
                                            progressBar.isIndeterminate = true
                                            statusText.text = String.format(
                                                Locale.US,
                                                "Baixando %s... %.1f MB",
                                                versionLabel,
                                                dlMb
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (cancelled.get()) {
                    apkFile.delete()
                    return@Thread
                }
                if (!apkFile.exists() || apkFile.length() < 100_000L) {
                    throw IllegalStateException("APK baixado parece incompleto.")
                }

                if (autoRoot) {
                    mainHandler.post {
                        if (!activity.isDestroyed) {
                            progressBar.isIndeterminate = true
                            statusText.text = "Instalando automaticamente via Root..."
                        }
                    }
                    val (rootOk, rootMsg) = installApkViaRoot(apkFile)
                    mainHandler.post {
                        runCatching { progressDialog.dismiss() }
                        if (activity.isDestroyed) return@post
                        if (rootOk) {
                            Toast.makeText(
                                activity,
                                "Atualização $versionLabel instalada com sucesso!",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            Toast.makeText(
                                activity,
                                "Instalação via Root falhou ($rootMsg). Abrindo instalador manual...",
                                Toast.LENGTH_LONG
                            ).show()
                            launchManualInstaller(activity, apkFile)
                        }
                    }
                } else {
                    mainHandler.post {
                        runCatching { progressDialog.dismiss() }
                        if (!activity.isDestroyed) {
                            launchManualInstaller(activity, apkFile)
                        }
                    }
                }
            } catch (t: Throwable) {
                apkFile.delete()
                if (!cancelled.get()) {
                    mainHandler.post {
                        runCatching { progressDialog.dismiss() }
                        if (!activity.isDestroyed) {
                            Toast.makeText(
                                activity,
                                "Erro ao baixar atualização: ${t.message}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
        }, "WaeApkUpdater").start()
    }

    private fun installApkViaRoot(apkFile: File): Pair<Boolean, String> {
        return runCatching {
            val shell = Shell.Builder.create().setFlags(Shell.FLAG_MOUNT_MASTER).build()
            if (!shell.isRoot) {
                return Pair(false, "Root não concedido")
            }
            val size = apkFile.length()
            val quotedPath = "'" + apkFile.absolutePath.replace("'", "'\\''") + "'"
            // Streaming via stdin (`cat apk | pm install -r -d -S size`) avoids Android 14-16 SELinux
            // denial when `pm install` tries to open files directly inside app cacheDir!
            val cmd = "cat $quotedPath | pm install -r -d -S $size"
            val result = shell.newJob().add(cmd).to(ArrayList(), ArrayList()).exec()
            val out = (result.out + result.err).joinToString(" ").trim()
            if (result.isSuccess && out.contains("Success", ignoreCase = true)) {
                Pair(true, "Success")
            } else {
                Pair(false, out.ifBlank { "código ${result.code}" })
            }
        }.getOrElse { Pair(false, it.message ?: "erro desconhecido") }
    }

    private fun launchManualInstaller(activity: Activity, apkFile: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(
                activity,
                "${BuildConfig.APPLICATION_ID}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(intent)
        }.onFailure {
            Toast.makeText(
                activity,
                "Não foi possível abrir o instalador: ${it.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
