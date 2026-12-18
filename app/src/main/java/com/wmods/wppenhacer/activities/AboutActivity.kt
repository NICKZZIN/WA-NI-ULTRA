package com.wmods.wppenhacer.activities

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wmods.wppenhacer.App
import com.wmods.wppenhacer.BuildConfig
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.activities.base.BaseActivity
import com.wmods.wppenhacer.databinding.ActivityAboutBinding
import com.wmods.wppenhacer.utils.ApkUpdater
import com.wmods.wppenhacer.utils.ConfigBackupManager
import com.wmods.wppenhacer.utils.MessageHistoryBackupManager
import com.wmods.wppenhacer.utils.StickerRestore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class AboutActivity : BaseActivity() {

    private lateinit var binding: ActivityAboutBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private val waitingManualHistoryResult = AtomicBoolean(false)

    private val saveDocLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri != null) {
                ConfigBackupManager.writeConfigsToUri(this, uri)
            }
        }

    private val openDocLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                ConfigBackupManager.importFromUri(this, uri, askConfirmation = false) {
                    syncSwitches()
                }
            }
        }

    private val pickHistoryFolderLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
            if (treeUri != null) {
                val label = MessageHistoryBackupManager.saveCustomTreeUriSelection(this, treeUri)
                syncSwitches()
                notifyPrefsChanged()
                Toast.makeText(
                    this,
                    getString(R.string.history_folder_saved_fmt, label),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

    private val pickHistoryZipRestoreLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                startHistoryRestoreFromUri(uri)
            }
        }

    private val pickStickersZipRestoreLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                promptTargetAndRestoreStickersZip(uri)
            }
        }

    private val historyResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                MessageHistoryBackupManager.ACTION_BACKUP_HISTORY_RESULT -> {
                    if (!waitingManualHistoryResult.compareAndSet(true, false)) return
                    binding.btnBackupHistoryNow.isEnabled = true
                    val ok = intent.getBooleanExtra(MessageHistoryBackupManager.EXTRA_OK, false)
                    val msg = intent.getStringExtra(MessageHistoryBackupManager.EXTRA_MESSAGE).orEmpty()
                    if (ok) {
                        val savedFile = File(msg)
                        val safCopy = MessageHistoryBackupManager.copyZipToSafTreeIfNeeded(this@AboutActivity, savedFile)
                        val finalWhere = safCopy ?: msg
                        Toast.makeText(
                            this@AboutActivity,
                            getString(R.string.history_backup_success_fmt, finalWhere),
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(this@AboutActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
                MessageHistoryBackupManager.ACTION_RESTORE_HISTORY_RESULT -> {
                    binding.btnRestoreHistoryNow.isEnabled = true
                    val msg = intent.getStringExtra(MessageHistoryBackupManager.EXTRA_MESSAGE).orEmpty()
                    Toast.makeText(this@AboutActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAboutBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        val filter = IntentFilter().apply {
            addAction(MessageHistoryBackupManager.ACTION_BACKUP_HISTORY_RESULT)
            addAction(MessageHistoryBackupManager.ACTION_RESTORE_HISTORY_RESULT)
        }
        ContextCompat.registerReceiver(this, historyResultReceiver, filter, ContextCompat.RECEIVER_EXPORTED)

        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        syncSwitches()

        binding.exportBtn.setOnClickListener {
            ConfigBackupManager.promptExportConfigs(this, saveDocLauncher)
        }

        binding.importBtn.setOnClickListener {
            ConfigBackupManager.launchImportPicker(this, openDocLauncher)
        }

        binding.saveDefaultBtn.setOnClickListener {
            ConfigBackupManager.saveAsPersistentDefault(this)
        }

        binding.resetBtn.setOnClickListener {
            ConfigBackupManager.promptResetConfigs(this) {
                syncSwitches()
            }
        }

        binding.btnBackupHistoryNow.setOnClickListener {
            triggerManualHistoryBackup()
        }

        binding.btnRestoreHistoryNow.setOnClickListener {
            if (!ConfigBackupManager.hasStorageAccess(this)) {
                App.showRequestStoragePermission(this)
                return@setOnClickListener
            }
            pickHistoryZipRestoreLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
        }

        binding.btnPickHistoryFolder.setOnClickListener {
            if (!ConfigBackupManager.hasStorageAccess(this)) {
                App.showRequestStoragePermission(this)
                return@setOnClickListener
            }
            pickHistoryFolderLauncher.launch(null)
        }

        binding.btnResetHistoryFolder.setOnClickListener {
            val defaultPath = MessageHistoryBackupManager.resetToDefaultDownloadFolder(this)
            syncSwitches()
            notifyPrefsChanged()
            Toast.makeText(
                this,
                getString(R.string.history_folder_saved_fmt, defaultPath),
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.switchAutoHistoryBackup.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit {
                putBoolean(MessageHistoryBackupManager.PREF_HISTORY_AUTO_BACKUP_ENABLED, isChecked)
            }
            binding.btnAutoHistoryInterval.visibility = if (isChecked) View.VISIBLE else View.GONE
            notifyPrefsChanged()
        }

        binding.btnAutoHistoryInterval.setOnClickListener {
            val values = arrayOf(
                MessageHistoryBackupManager.INTERVAL_DAILY,
                MessageHistoryBackupManager.INTERVAL_WEEKLY
            )
            val labels = arrayOf(
                getString(R.string.history_interval_daily),
                getString(R.string.history_interval_weekly)
            )
            val cur = prefs.getString(
                MessageHistoryBackupManager.PREF_HISTORY_AUTO_BACKUP_INTERVAL,
                MessageHistoryBackupManager.INTERVAL_DAILY
            )
            val checkedIdx = if (cur == MessageHistoryBackupManager.INTERVAL_WEEKLY) 1 else 0
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.history_interval_dialog_title)
                .setSingleChoiceItems(labels, checkedIdx) { dlg, which ->
                    prefs.edit {
                        putString(MessageHistoryBackupManager.PREF_HISTORY_AUTO_BACKUP_INTERVAL, values[which])
                    }
                    syncSwitches()
                    notifyPrefsChanged()
                    dlg.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        binding.btnBackupStickersNow.setOnClickListener {
            if (!ConfigBackupManager.hasStorageAccess(this)) {
                App.showRequestStoragePermission(this)
                return@setOnClickListener
            }
            promptTargetAndBackupStickers()
        }

        binding.btnRestoreStickersZip.setOnClickListener {
            if (!ConfigBackupManager.hasStorageAccess(this)) {
                App.showRequestStoragePermission(this)
                return@setOnClickListener
            }
            pickStickersZipRestoreLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
        }

        binding.btnUpdateInstallMode.setOnClickListener {
            showUpdateInstallModeDialog()
        }

        binding.switchWaShare.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit { putBoolean(ConfigBackupManager.PREF_ENABLE_WA_SHARE, isChecked) }
            binding.switchAutoImport.isEnabled = isChecked
        }

        binding.switchAutoImport.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit { putBoolean(ConfigBackupManager.PREF_AUTO_IMPORT_WA, isChecked) }
        }

        binding.btnTelegram.setOnClickListener { openUrl("https://t.me/NickC137") }
        binding.btnGithub.setOnClickListener { openUrl("https://github.com/NICKZZIN/WA-NI-ULTRA") }
    }

    private fun triggerManualHistoryBackup() {
        if (!ConfigBackupManager.hasStorageAccess(this)) {
            App.showRequestStoragePermission(this)
            return
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val outDir = MessageHistoryBackupManager.resolveTargetBackupDirectory(prefs)
        binding.btnBackupHistoryNow.isEnabled = false
        waitingManualHistoryResult.set(true)

        val req = Intent(MessageHistoryBackupManager.ACTION_BACKUP_HISTORY_NOW).apply {
            putExtra(MessageHistoryBackupManager.EXTRA_TARGET_DIR, outDir.absolutePath)
        }
        sendBroadcast(req)

        // If WhatsApp is closed/not running in background after 2.4s, try root fallback automatically
        mainHandler.postDelayed({
            if (!waitingManualHistoryResult.compareAndSet(true, false)) return@postDelayed
            lifecycleScope.launch(Dispatchers.IO) {
                val (ok, msg) = MessageHistoryBackupManager.tryRootFallbackBackup(outDir)
                withContext(Dispatchers.Main) {
                    if (isDestroyed) return@withContext
                    binding.btnBackupHistoryNow.isEnabled = true
                    if (ok) {
                        val safCopy = MessageHistoryBackupManager.copyZipToSafTreeIfNeeded(this@AboutActivity, File(msg))
                        Toast.makeText(
                            this@AboutActivity,
                            getString(R.string.history_backup_success_fmt, safCopy ?: msg),
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(this@AboutActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }, 2400L)
    }

    private fun startHistoryRestoreFromUri(uri: android.net.Uri) {
        binding.btnRestoreHistoryNow.isEnabled = false
        lifecycleScope.launch(Dispatchers.IO) {
            val stageDir = MessageHistoryBackupManager.resolveDefaultDownloadDirectory()
            val stageFile = File(stageDir, ".wa_ni_restore_staging.zip")
            val copied = runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(stageFile).use { output -> input.copyTo(output) }
                }
                stageFile.exists() && stageFile.length() > 0L
            }.getOrDefault(false)

            withContext(Dispatchers.Main) {
                if (!copied) {
                    binding.btnRestoreHistoryNow.isEnabled = true
                    Toast.makeText(this@AboutActivity, "Não foi possível ler o arquivo selecionado.", Toast.LENGTH_LONG).show()
                    return@withContext
                }
                val req = Intent(MessageHistoryBackupManager.ACTION_RESTORE_HISTORY_NOW).apply {
                    putExtra(MessageHistoryBackupManager.EXTRA_ZIP_PATH, stageFile.absolutePath)
                }
                sendBroadcast(req)
                mainHandler.postDelayed({
                    if (!isDestroyed) binding.btnRestoreHistoryNow.isEnabled = true
                }, 3000L)
            }
        }
    }

    private fun syncSwitches() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val shareEnabled = prefs.getBoolean(ConfigBackupManager.PREF_ENABLE_WA_SHARE, true)
        val autoImport = prefs.getBoolean(ConfigBackupManager.PREF_AUTO_IMPORT_WA, false)
        binding.switchWaShare.isChecked = shareEnabled
        binding.switchAutoImport.isChecked = autoImport
        binding.switchAutoImport.isEnabled = shareEnabled

        binding.tvHistoryBackupFolder.text = getString(
            R.string.history_current_folder_fmt,
            MessageHistoryBackupManager.getDisplayFolderLabel(this)
        )
        val autoHistory = prefs.getBoolean(MessageHistoryBackupManager.PREF_HISTORY_AUTO_BACKUP_ENABLED, false)
        binding.switchAutoHistoryBackup.isChecked = autoHistory
        binding.btnAutoHistoryInterval.visibility = if (autoHistory) View.VISIBLE else View.GONE

        val interval = prefs.getString(
            MessageHistoryBackupManager.PREF_HISTORY_AUTO_BACKUP_INTERVAL,
            MessageHistoryBackupManager.INTERVAL_DAILY
        )
        binding.btnAutoHistoryInterval.text = if (interval == MessageHistoryBackupManager.INTERVAL_WEEKLY) {
            getString(R.string.history_interval_weekly)
        } else {
            getString(R.string.history_interval_daily)
        }

        val updateMode = ApkUpdater.getInstallMode(this)
        binding.tvUpdateInstallMode.text = "Modo atual: ${ApkUpdater.getModeDisplayLabel(updateMode)}"
    }

    private fun showUpdateInstallModeDialog() {
        val modes = arrayOf(
            ApkUpdater.MODE_ASK,
            ApkUpdater.MODE_AUTO_ROOT,
            ApkUpdater.MODE_MANUAL
        )
        val labels = modes.map { ApkUpdater.getModeDisplayLabel(it) }.toTypedArray()
        val curIdx = modes.indexOf(ApkUpdater.getInstallMode(this)).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("Modo de instalação de atualizações")
            .setSingleChoiceItems(labels, curIdx) { dlg, which ->
                ApkUpdater.setInstallMode(this, modes[which])
                syncSwitches()
                dlg.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun promptTargetAndBackupStickers() {
        binding.btnBackupStickersNow.isEnabled = false
        lifecycleScope.launch(Dispatchers.IO) {
            val targets = if (StickerRestore.isRootAvailable) StickerRestore.findTargets() else null
            withContext(Dispatchers.Main) {
                if (isDestroyed) return@withContext
                binding.btnBackupStickersNow.isEnabled = true
                when {
                    targets == null -> Toast.makeText(this@AboutActivity, R.string.restore_stickers_no_root, Toast.LENGTH_LONG).show()
                    targets.isEmpty() -> Toast.makeText(this@AboutActivity, R.string.restore_stickers_not_found, Toast.LENGTH_LONG).show()
                    targets.size == 1 -> runStickerBackup(targets.first())
                    else -> showStickerTargetChooser(targets) { chosen -> runStickerBackup(chosen) }
                }
            }
        }
    }

    private fun runStickerBackup(target: StickerRestore.StickerTarget) {
        binding.btnBackupStickersNow.isEnabled = false
        Toast.makeText(this, "Criando backup completo das figurinhas e áudios...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch(Dispatchers.IO) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(this@AboutActivity)
            val outDir = MessageHistoryBackupManager.resolveTargetBackupDirectory(prefs)
            val res = StickerRestore.backupAllStickersToZip(this@AboutActivity, target, outDir)
            val safCopy = if (res.ok && res.zipFile != null) {
                MessageHistoryBackupManager.copyZipToSafTreeIfNeeded(this@AboutActivity, res.zipFile)
            } else null
            withContext(Dispatchers.Main) {
                if (isDestroyed) return@withContext
                binding.btnBackupStickersNow.isEnabled = true
                val msg = if (res.ok && safCopy != null) "${res.message}\nCópia em: $safCopy" else res.message
                Toast.makeText(this@AboutActivity, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun promptTargetAndRestoreStickersZip(uri: android.net.Uri) {
        binding.btnRestoreStickersZip.isEnabled = false
        lifecycleScope.launch(Dispatchers.IO) {
            val targets = if (StickerRestore.isRootAvailable) StickerRestore.findTargets() else null
            withContext(Dispatchers.Main) {
                if (isDestroyed) return@withContext
                binding.btnRestoreStickersZip.isEnabled = true
                when {
                    targets == null -> Toast.makeText(this@AboutActivity, R.string.restore_stickers_no_root, Toast.LENGTH_LONG).show()
                    targets.isEmpty() -> Toast.makeText(this@AboutActivity, R.string.restore_stickers_not_found, Toast.LENGTH_LONG).show()
                    targets.size == 1 -> confirmAndRunStickerZipRestore(targets.first(), uri)
                    else -> showStickerTargetChooser(targets) { chosen -> confirmAndRunStickerZipRestore(chosen, uri) }
                }
            }
        }
    }

    private fun confirmAndRunStickerZipRestore(target: StickerRestore.StickerTarget, uri: android.net.Uri) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Restaurar backup de figurinhas?")
            .setMessage("O WhatsApp será fechado temporariamente para restaurar todas as figurinhas, áudios 🔊 e Favoritas deste arquivo.")
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton("Restaurar") { _, _ ->
                binding.btnRestoreStickersZip.isEnabled = false
                Toast.makeText(this, "Restaurando figurinhas e áudios...", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch(Dispatchers.IO) {
                    val stageFile = File(cacheDir, "sticker_restore_input.zip")
                    val copied = runCatching {
                        contentResolver.openInputStream(uri)?.use { input ->
                            FileOutputStream(stageFile).use { output -> input.copyTo(output) }
                        }
                        stageFile.exists() && stageFile.length() > 0L
                    }.getOrDefault(false)
                    val res = if (copied) {
                        StickerRestore.restoreAllStickersFromZip(this@AboutActivity, target, stageFile)
                    } else {
                        StickerRestore.RestoreZipResult(false, 0, 0, 0, "Não foi possível ler o arquivo ZIP selecionado.")
                    }
                    runCatching { stageFile.delete() }
                    withContext(Dispatchers.Main) {
                        if (isDestroyed) return@withContext
                        binding.btnRestoreStickersZip.isEnabled = true
                        Toast.makeText(this@AboutActivity, res.message, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
    }

    private fun showStickerTargetChooser(
        targets: List<StickerRestore.StickerTarget>,
        onSelected: (StickerRestore.StickerTarget) -> Unit
    ) {
        val labels = targets.map { t ->
            val pkg = if (t.packageName.endsWith(".w4b")) "WhatsApp Business" else "WhatsApp"
            val who = listOfNotNull(t.name, t.phone).joinToString(" · ").ifBlank { "Conta principal" }
            "$pkg — $who${if (t.isActive) " (Ativa)" else ""}"
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.restore_stickers_choose_account)
            .setItems(labels) { _, which -> onSelected(targets[which]) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun notifyPrefsChanged() {
        sendBroadcast(Intent("${BuildConfig.APPLICATION_ID}.PREFS_CHANGED"))
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(historyResultReceiver) }
        super.onDestroy()
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    private fun openUrl(url: String) {
        startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
    }
}
