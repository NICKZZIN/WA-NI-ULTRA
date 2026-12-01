package com.wmods.wppenhacer.utils

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import com.wmods.wppenhacer.BuildConfig
import com.wmods.wppenhacer.xposed.core.FeatureLoader
import com.wmods.wppenhacer.xposed.core.db.DelMessageDatabase
import com.wmods.wppenhacer.xposed.core.db.MessageHistoryStore
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Manages manual and scheduled (daily / weekly) backups & restores of:
 * - `MessageHistory.db` (edited message history, seen state, sender devices)
 * - `delmessages.db` (revoked message markers + full DeletedMessageBackupEntity payloads)
 *
 * Carefully resolves the device's real primary Download directory across OEM variations
 * (`Download`, `Downloads`, `download`, `downloads`) while also supporting any user-selected folder.
 */
object MessageHistoryBackupManager {

    const val PREF_HISTORY_AUTO_BACKUP_ENABLED = "history_auto_backup_enabled"
    const val PREF_HISTORY_AUTO_BACKUP_INTERVAL = "history_auto_backup_interval" // "daily" | "weekly"
    const val PREF_HISTORY_BACKUP_CUSTOM_PATH = "history_backup_custom_path"
    const val PREF_HISTORY_BACKUP_CUSTOM_URI = "history_backup_custom_uri"

    const val INTERVAL_DAILY = "daily"
    const val INTERVAL_WEEKLY = "weekly"
    private const val DAILY_MS = 24L * 60L * 60L * 1000L
    private const val WEEKLY_MS = 7L * DAILY_MS

    const val ACTION_BACKUP_HISTORY_NOW = "${BuildConfig.APPLICATION_ID}.BACKUP_HISTORY_NOW"
    const val ACTION_BACKUP_HISTORY_RESULT = "${BuildConfig.APPLICATION_ID}.BACKUP_HISTORY_RESULT"
    const val ACTION_RESTORE_HISTORY_NOW = "${BuildConfig.APPLICATION_ID}.RESTORE_HISTORY_NOW"
    const val ACTION_RESTORE_HISTORY_RESULT = "${BuildConfig.APPLICATION_ID}.RESTORE_HISTORY_RESULT"

    const val EXTRA_TARGET_DIR = "target_dir"
    const val EXTRA_ZIP_PATH = "zip_path"
    const val EXTRA_OK = "ok"
    const val EXTRA_MESSAGE = "message"

    private val DB_FILE_NAMES = arrayOf("MessageHistory.db", "delmessages.db")
    private val DOWNLOAD_FOLDER_VARIANTS = listOf("Download", "Downloads", "download", "downloads")

    @Volatile
    private var lastAutoCheckInRamMs: Long = 0L

    /**
     * Resolves the device's true primary Download directory across OEM naming variations:
     * `Download`, `Downloads`, `download`, `downloads`.
     */
    @JvmStatic
    fun resolveDefaultDownloadDirectory(): File {
        val extRoot = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
        val sysDownload = runCatching {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }.getOrNull()

        if (sysDownload != null && runCatching { sysDownload.exists() && sysDownload.isDirectory }.getOrDefault(false)) {
            return sysDownload
        }

        if (extRoot != null && runCatching { extRoot.exists() && extRoot.isDirectory }.getOrDefault(false)) {
            val children = runCatching { extRoot.listFiles() }.getOrNull().orEmpty()
            // 1. Exact preferred order match among existing folders
            for (variant in DOWNLOAD_FOLDER_VARIANTS) {
                val match = children.firstOrNull { it.isDirectory && it.name == variant }
                if (match != null) return match
            }
            // 2. Case-insensitive match (e.g. "DOWNLOAD", "DOWNLOADS")
            val ciMatch = children.firstOrNull { dir ->
                dir.isDirectory && DOWNLOAD_FOLDER_VARIANTS.any { it.equals(dir.name.trim(), ignoreCase = true) }
            }
            if (ciMatch != null) return ciMatch
        }

        val fallback = sysDownload ?: File(extRoot ?: File("/sdcard"), "Download")
        runCatching { fallback.mkdirs() }
        return fallback
    }

    @JvmStatic
    fun resolveTargetBackupDirectory(prefs: SharedPreferences): File {
        val customPath = prefs.getString(PREF_HISTORY_BACKUP_CUSTOM_PATH, null)?.trim()
        if (!customPath.isNullOrEmpty()) {
            val customDir = File(customPath)
            if (runCatching { customDir.exists() || customDir.mkdirs() }.getOrDefault(false)) {
                return customDir
            }
        }
        return resolveDefaultDownloadDirectory()
    }

    @JvmStatic
    fun getDisplayFolderLabel(context: Context): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val customPath = prefs.getString(PREF_HISTORY_BACKUP_CUSTOM_PATH, null)?.trim()
        if (!customPath.isNullOrEmpty()) return customPath
        val customUri = prefs.getString(PREF_HISTORY_BACKUP_CUSTOM_URI, null)?.trim()
        if (!customUri.isNullOrEmpty()) return Uri.decode(customUri)
        return resolveDefaultDownloadDirectory().absolutePath + " (Padrão)"
    }

    @JvmStatic
    fun saveCustomTreeUriSelection(context: Context, treeUri: Uri): String {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        val resolvedPath = resolveTreeUriToFilePath(treeUri)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit {
            if (!resolvedPath.isNullOrBlank()) {
                putString(PREF_HISTORY_BACKUP_CUSTOM_PATH, resolvedPath)
                remove(PREF_HISTORY_BACKUP_CUSTOM_URI)
            } else {
                remove(PREF_HISTORY_BACKUP_CUSTOM_PATH)
                putString(PREF_HISTORY_BACKUP_CUSTOM_URI, treeUri.toString())
            }
        }
        return resolvedPath ?: Uri.decode(treeUri.toString())
    }

    @JvmStatic
    fun resetToDefaultDownloadFolder(context: Context): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit {
            remove(PREF_HISTORY_BACKUP_CUSTOM_PATH)
            remove(PREF_HISTORY_BACKUP_CUSTOM_URI)
        }
        return resolveDefaultDownloadDirectory().absolutePath
    }

    private fun resolveTreeUriToFilePath(treeUri: Uri): String? {
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri) ?: return null
            if (docId.startsWith("raw:")) {
                return docId.removePrefix("raw:")
            }
            val split = docId.split(":", limit = 2)
            val volume = split.getOrNull(0).orEmpty()
            val rel = split.getOrNull(1).orEmpty().trim('/')
            val baseDir = if (volume.equals("primary", ignoreCase = true) || volume.equals("home", ignoreCase = true)) {
                if (volume.equals("home", ignoreCase = true)) {
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                } else {
                    Environment.getExternalStorageDirectory()
                }
            } else if (volume.isNotBlank()) {
                File("/storage/$volume").takeIf { it.exists() }
            } else {
                null
            } ?: return null

            val finalDir = if (rel.isEmpty()) baseDir else File(baseDir, rel)
            finalDir.mkdirs()
            finalDir.absolutePath
        }.getOrNull()
    }

    @JvmStatic
    fun copyZipToSafTreeIfNeeded(context: Context, sourceZip: File): String? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val customUriStr = prefs.getString(PREF_HISTORY_BACKUP_CUSTOM_URI, null)?.trim()
        if (customUriStr.isNullOrEmpty() || !sourceZip.exists()) return null
        return runCatching {
            val treeUri = Uri.parse(customUriStr)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri)
            )
            val createdDoc = DocumentsContract.createDocument(
                context.contentResolver,
                parentDocUri,
                "application/zip",
                sourceZip.name
            ) ?: return null
            context.contentResolver.openOutputStream(createdDoc)?.use { out ->
                FileInputStream(sourceZip).use { fis -> fis.copyTo(out) }
            }
            Uri.decode(createdDoc.toString())
        }.getOrNull()
    }

    /**
     * Executed inside WhatsApp (`com.whatsapp` / `com.whatsapp.w4b`) where the databases live natively.
     */
    @JvmStatic
    fun performBackupInsideHost(
        hostContext: Context,
        overrideTargetDir: String?,
        isAuto: Boolean
    ): Pair<Boolean, String> {
        return try {
            // 1. Flush SQLite WAL into main .db files before reading
            runCatching { MessageHistoryStore.getInstance().checkpointWal() }
            runCatching {
                DelMessageDatabase.getInstance(hostContext)
                    .openHelper.writableDatabase
                    .query("PRAGMA wal_checkpoint(TRUNCATE)")
                    .close()
            }

            val dbDir = File(hostContext.applicationInfo.dataDir, "databases")
            val existingDbFiles = DB_FILE_NAMES.map { File(dbDir, it) }.filter { it.exists() && it.length() > 0L }
            if (existingDbFiles.isEmpty()) {
                return Pair(false, "Nenhum histórico de edição ou mensagens apagadas registrado ainda.")
            }

            val outDir = if (!overrideTargetDir.isNullOrBlank()) {
                File(overrideTargetDir).apply { mkdirs() }
            } else {
                resolveDefaultDownloadDirectory()
            }
            if (!outDir.exists()) outDir.mkdirs()

            val pkgTag = if (hostContext.packageName == FeatureLoader.PACKAGE_BUSINESS) "w4b" else "wpp"
            val outFileName = if (isAuto) {
                val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                "WA-NI-ULTRA_historico_auto_${pkgTag}_$dayFmt.zip"
            } else {
                val tsFmt = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
                "WA-NI-ULTRA_historico_${pkgTag}_$tsFmt.zip"
            }
            val outZip = File(outDir, outFileName)

            ZipOutputStream(BufferedOutputStream(FileOutputStream(outZip))).use { zos ->
                val manifest = JSONObject().apply {
                    put("app", "WA-NI-ULTRA")
                    put("package", hostContext.packageName)
                    put("createdAt", System.currentTimeMillis())
                    put("auto", isAuto)
                    put("files", existingDbFiles.size)
                }
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write(manifest.toString(2).toByteArray(Charsets.UTF_8))
                zos.closeEntry()

                for (dbFile in existingDbFiles) {
                    zos.putNextEntry(ZipEntry(dbFile.name))
                    BufferedInputStream(FileInputStream(dbFile)).use { bis ->
                        bis.copyTo(zos)
                    }
                    zos.closeEntry()
                }
            }

            if (isAuto) {
                pruneOldAutoBackups(outDir, pkgTag)
            }

            Pair(true, outZip.absolutePath)
        } catch (t: Throwable) {
            Pair(false, "Falha ao salvar backup: ${t.message}")
        }
    }

    private fun pruneOldAutoBackups(dir: File, pkgTag: String) {
        runCatching {
            val prefix = "WA-NI-ULTRA_historico_auto_${pkgTag}_"
            val autoFiles = dir.listFiles { f ->
                f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".zip")
            }?.sortedByDescending { it.lastModified() } ?: return
            if (autoFiles.size > 5) {
                autoFiles.drop(5).forEach { runCatching { it.delete() } }
            }
        }
    }

    /**
     * Restores `MessageHistory.db` and `delmessages.db` inside the WhatsApp host process.
     */
    @JvmStatic
    fun performRestoreInsideHost(hostContext: Context, zipPath: String): Pair<Boolean, String> {
        val zipFile = File(zipPath)
        if (!zipFile.exists() || zipFile.length() <= 0L) {
            return Pair(false, "Arquivo de backup não encontrado: $zipPath")
        }
        return try {
            runCatching { MessageHistoryStore.resetInstance() }
            runCatching { DelMessageDatabase.resetInstance() }

            val dbDir = File(hostContext.applicationInfo.dataDir, "databases").apply { mkdirs() }
            var restoredCount = 0

            ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val bareName = File(entry.name).name
                    if (!entry.isDirectory && bareName in DB_FILE_NAMES) {
                        // Remove stale WAL/SHM files before replacing main DB file
                        File(dbDir, "$bareName-wal").delete()
                        File(dbDir, "$bareName-shm").delete()
                        val targetDb = File(dbDir, bareName)
                        BufferedOutputStream(FileOutputStream(targetDb)).use { bos ->
                            zis.copyTo(bos)
                        }
                        restoredCount++
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            if (restoredCount <= 0) {
                Pair(false, "O arquivo selecionado não contém bancos de histórico válidos do WA-NI-ULTRA.")
            } else {
                Pair(true, "Histórico restaurado ($restoredCount bancos)! Reiniciando WhatsApp...")
            }
        } catch (t: Throwable) {
            Pair(false, "Erro ao restaurar histórico: ${t.message}")
        }
    }

    /**
     * Root (`su -c`) fallback used when the user triggers a manual backup in WA-NI-ULTRA
     * while WhatsApp is completely closed/force-stopped.
     */
    @JvmStatic
    fun tryRootFallbackBackup(outDir: File): Pair<Boolean, String> {
        return try {
            val pkgs = listOf(FeatureLoader.PACKAGE_WPP, FeatureLoader.PACKAGE_BUSINESS)
            val tempStage = File(outDir, ".wa_ni_tmp_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                var copiedAny = false
                var chosenTag = "wpp"
                for (pkg in pkgs) {
                    for (dbName in DB_FILE_NAMES) {
                        val dst = File(tempStage, dbName)
                        val cmd = "if [ -f /data/data/$pkg/databases/$dbName ]; then cp /data/data/$pkg/databases/$dbName '${dst.absolutePath}' && chmod 666 '${dst.absolutePath}'; fi"
                        val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
                        proc.waitFor()
                        if (dst.exists() && dst.length() > 0L) {
                            copiedAny = true
                            chosenTag = if (pkg == FeatureLoader.PACKAGE_BUSINESS) "w4b" else "wpp"
                        }
                    }
                    if (copiedAny) break
                }
                if (!copiedAny) {
                    return Pair(false, "Abra o WhatsApp ao menos uma vez e toque novamente para exportar o histórico.")
                }

                val tsFmt = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
                val outZip = File(outDir.apply { mkdirs() }, "WA-NI-ULTRA_historico_${chosenTag}_$tsFmt.zip")
                ZipOutputStream(BufferedOutputStream(FileOutputStream(outZip))).use { zos ->
                    for (dbName in DB_FILE_NAMES) {
                        val staged = File(tempStage, dbName)
                        if (staged.exists() && staged.length() > 0L) {
                            zos.putNextEntry(ZipEntry(dbName))
                            FileInputStream(staged).use { it.copyTo(zos) }
                            zos.closeEntry()
                        }
                    }
                }
                Pair(true, outZip.absolutePath)
            } finally {
                runCatching { tempStage.deleteRecursively() }
            }
        } catch (t: Throwable) {
            Pair(false, "Abra o WhatsApp em segundo plano e tente novamente (${t.message}).")
        }
    }

    /**
     * Silent scheduled check inside WhatsApp (`HomeActivity` resume) for Daily / Weekly automatic backup.
     */
    @JvmStatic
    fun checkAndRunScheduledBackupInHost(hostContext: Context, xprefs: SharedPreferences) {
        if (!xprefs.getBoolean(PREF_HISTORY_AUTO_BACKUP_ENABLED, false)) return
        val now = System.currentTimeMillis()
        if (now - lastAutoCheckInRamMs < 30L * 60L * 1000L) return
        lastAutoCheckInRamMs = now

        val intervalPref = xprefs.getString(PREF_HISTORY_AUTO_BACKUP_INTERVAL, INTERVAL_DAILY) ?: INTERVAL_DAILY
        val intervalMs = if (intervalPref == INTERVAL_WEEKLY) WEEKLY_MS else DAILY_MS

        val localState = hostContext.getSharedPreferences("wae_history_auto_backup", Context.MODE_PRIVATE)
        val lastRunMs = localState.getLong("last_auto_backup_ms", 0L)
        if (now - lastRunMs < intervalMs) return

        val targetDirPath = xprefs.getString(PREF_HISTORY_BACKUP_CUSTOM_PATH, null)?.trim()
        Thread({
            val (ok, _) = performBackupInsideHost(hostContext, targetDirPath, isAuto = true)
            if (ok) {
                localState.edit { putLong("last_auto_backup_ms", now) }
            }
        }, "WaeAutoHistoryBackup").apply { isDaemon = true }.start()
    }
}
