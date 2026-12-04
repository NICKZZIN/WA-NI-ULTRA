package com.wmods.wppenhacer.activities

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.MotionEvent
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
import com.wmods.wppenhacer.databinding.ActivityStickerBotBinding
import com.wmods.wppenhacer.service.SoundStickerBotService
import com.wmods.wppenhacer.utils.SoundBotClient
import com.wmods.wppenhacer.utils.StickerBotConsole
import com.wmods.wppenhacer.utils.WebpStickerEncoder
import com.wmods.wppenhacer.xposed.features.others.StickerBotFeature
import com.wmods.wppenhacer.xposed.utils.AudioOpusConverter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class StickerBotActivity : BaseActivity() {

    private lateinit var binding: ActivityStickerBotBinding
    private var statusPollerJob: Job? = null
    private val seenDaemonLogs = LinkedHashSet<String>()

    private val logListener: (List<String>) -> Unit = { lines ->
        runOnUiThread {
            renderLogs(lines)
        }
    }

    private val xposedLogReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                StickerBotConsole.ACTION_BOT_LOG -> {
                    val line = intent.getStringExtra(StickerBotConsole.EXTRA_LOG_LINE) ?: return
                    StickerBotConsole.appendRaw(line)
                }
                SoundStickerBotService.ACTION_ENGINE_STATE_CHANGED -> {
                    syncSoundSwitchFromPrefs()
                }
            }
        }
    }

    private val notificationPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    private val pickMediaLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) {
                convertPickedMediaAndShare(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityStickerBotBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        val prefs = PreferenceManager.getDefaultSharedPreferences(this)

        binding.switchBotEnabled.isChecked =
            prefs.getBoolean(StickerBotFeature.PREF_BOT_ENABLED, true)
        val selfOnly = prefs.getBoolean(StickerBotFeature.PREF_BOT_SELF_ONLY, false)
        val allowPrivate = prefs.getBoolean(StickerBotFeature.PREF_BOT_ALLOW_PRIVATE, true)
        val allowGroups = prefs.getBoolean(StickerBotFeature.PREF_BOT_ALLOW_GROUPS, false)
        binding.switchSelfOnly.isChecked = selfOnly
        binding.switchAllowPrivate.isChecked = !selfOnly && allowPrivate
        binding.switchAllowGroups.isChecked = !selfOnly && allowGroups
        binding.switchContextMenuShortcut.isChecked =
            prefs.getBoolean(StickerBotFeature.PREF_BOT_CONTEXT_SHORTCUT, true)
        binding.editPackName.setText(
            prefs.getString(StickerBotFeature.PREF_BOT_PACK, "WA-NI-ULTRA")
        )
        binding.editAuthorName.setText(
            prefs.getString(StickerBotFeature.PREF_BOT_AUTHOR, "@NickC137")
        )
        val savedPhone = prefs.getString(PREF_SAVED_SELF_PHONE, "+55") ?: "+55"
        binding.editSelfPhone.setText(savedPhone)
        binding.editPairPhone.setText(savedPhone)

        val soundEngineEnabled = prefs.getBoolean(StickerBotFeature.PREF_SOUND_ENGINE_ENABLED, true)
        binding.switchSoundEngineEnabled.isChecked = soundEngineEnabled

        // If not paired yet on disk, wake daemon when opening the panel so generating the 8-digit code is instant;
        // if ALREADY paired on disk, keep it hibernating at 0% battery until a command or logout is triggered!
        val (hasDiskSession, diskPhone) = SoundBotClient.readSavedSessionFromDisk(this)
        if (hasDiskSession) {
            renderHibernatingPairedState(diskPhone)
        } else {
            requestNotificationPermissionIfNeeded()
            SoundStickerBotService.start(this)
        }

        var updatingSwitches = false
        var syncingPhones = false

        binding.switchBotEnabled.setOnCheckedChangeListener { _, checked ->
            prefs.edit { putBoolean(StickerBotFeature.PREF_BOT_ENABLED, checked) }
            StickerBotConsole.append(
                if (checked) "Bot integrado ATIVADO (/fig, /s, /figsom, /ss)."
                else "Bot integrado DESATIVADO."
            )
            notifyPrefsUpdated()
        }

        binding.switchSoundEngineEnabled.setOnCheckedChangeListener { _, checked ->
            if (updatingSwitches) return@setOnCheckedChangeListener
            prefs.edit { putBoolean(StickerBotFeature.PREF_SOUND_ENGINE_ENABLED, checked) }
            StickerBotConsole.append(
                if (checked) "Figurinhas com Som (/figsom e /ss) PERMITIDAS."
                else "Figurinhas com Som DESATIVADAS (apenas /fig e /s sem som ativos)."
            )
            notifyPrefsUpdated()
        }

        binding.btnGeneratePairCode.setOnClickListener {
            val rawPhone = binding.editPairPhone.text?.toString().orEmpty()
            val digits = rawPhone.filter { it.isDigit() }
            if (digits.length < 10) {
                Toast.makeText(this, R.string.sticker_bot_phone_hint, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            requestNotificationPermissionIfNeeded()
            SoundStickerBotService.start(this)

            binding.btnGeneratePairCode.isEnabled = false
            binding.tvSoundEngineStatus.setText(R.string.sound_engine_status_starting)
            StickerBotConsole.append("Solicitando código de pareamento de 8 dígitos para +$digits...")
            lifecycleScope.launch(Dispatchers.IO) {
                for (attempt in 1..16) {
                    if (SoundBotClient.getStatus(700, keepAwake = true) != null) break
                    delay(500L)
                }
                val pairRes = SoundBotClient.requestPairingCode(digits)
                withContext(Dispatchers.Main) {
                    binding.btnGeneratePairCode.isEnabled = true
                    if (!pairRes.ok) {
                        StickerBotConsole.append("Aviso pareamento: ${pairRes.error}")
                        Toast.makeText(this@StickerBotActivity, pairRes.error, Toast.LENGTH_LONG).show()
                        return@withContext
                    }
                    if (pairRes.alreadyConnected) {
                        renderConnectedActiveState(pairRes.userPhone)
                        Toast.makeText(
                            this@StickerBotActivity,
                            "Já conectado em +${pairRes.userPhone}!",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@withContext
                    }
                    binding.tvPairingCodeValue.text = pairRes.pairingCode
                    binding.cardPairingCodeBox.visibility = View.VISIBLE
                    copyTextToClipboard("Código WhatsApp", pairRes.pairingCode.replace("-", ""))
                    StickerBotConsole.append("Código gerado: ${pairRes.pairingCode} (copiado! Toque na notificação do WhatsApp e cole).")
                    Toast.makeText(
                        this@StickerBotActivity,
                        "Código ${pairRes.pairingCode} copiado! Cole no WhatsApp › Aparelhos conectados.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        binding.btnCopyPairCode.setOnClickListener {
            val code = binding.tvPairingCodeValue.text?.toString().orEmpty().replace("-", "")
            if (code.isNotEmpty()) {
                copyTextToClipboard("Código WhatsApp", code)
                Toast.makeText(this, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnLogoutSoundEngine.setOnClickListener {
            binding.btnLogoutSoundEngine.isEnabled = false
            SoundStickerBotService.start(this)
            lifecycleScope.launch(Dispatchers.IO) {
                for (attempt in 1..12) {
                    if (SoundBotClient.getStatus(700, keepAwake = true) != null) break
                    delay(450L)
                }
                SoundBotClient.logout()
                // Also wipe disk mirrors directly in case daemon was hibernating
                runCatching {
                    File(filesDir, "soundbot_data/sessao").deleteRecursively()
                    File(filesDir, "soundbot_data/sessao_mirror").deleteRecursively()
                    for (ext in SoundStickerBotService.collectExternalSessionBackupDirs(this@StickerBotActivity)) {
                        ext.deleteRecursively()
                    }
                }
                withContext(Dispatchers.Main) {
                    binding.btnLogoutSoundEngine.isEnabled = true
                    renderUnpairedWaitingState("")
                    StickerBotConsole.append("Sessão desconectada. Gere um novo código de 8 dígitos quando quiser conectar.")
                }
            }
        }

        binding.switchSelfOnly.setOnCheckedChangeListener { _, checked ->
            if (updatingSwitches) return@setOnCheckedChangeListener
            updatingSwitches = true
            if (checked) {
                binding.switchAllowPrivate.isChecked = false
                binding.switchAllowGroups.isChecked = false
                prefs.edit {
                    putBoolean(StickerBotFeature.PREF_BOT_SELF_ONLY, true)
                    putBoolean(StickerBotFeature.PREF_BOT_ALLOW_PRIVATE, false)
                    putBoolean(StickerBotFeature.PREF_BOT_ALLOW_GROUPS, false)
                }
                StickerBotConsole.append("Modo Só Eu ativado: respondendo apenas aos seus próprios comandos.")
            } else {
                binding.switchAllowPrivate.isChecked = true
                prefs.edit {
                    putBoolean(StickerBotFeature.PREF_BOT_SELF_ONLY, false)
                    putBoolean(StickerBotFeature.PREF_BOT_ALLOW_PRIVATE, true)
                }
                StickerBotConsole.append("Modo Privado ativado: contatos podem usar comandos no seu chat privado.")
            }
            updatingSwitches = false
            notifyPrefsUpdated()
        }

        binding.switchAllowPrivate.setOnCheckedChangeListener { _, checked ->
            if (updatingSwitches) return@setOnCheckedChangeListener
            updatingSwitches = true
            if (checked) {
                binding.switchSelfOnly.isChecked = false
                prefs.edit {
                    putBoolean(StickerBotFeature.PREF_BOT_SELF_ONLY, false)
                    putBoolean(StickerBotFeature.PREF_BOT_ALLOW_PRIVATE, true)
                }
                StickerBotConsole.append("Outras pessoas agora podem usar /fig, /s, /figsom, /ss e /limites no privado!")
            } else {
                val groupsActive = binding.switchAllowGroups.isChecked
                binding.switchSelfOnly.isChecked = !groupsActive
                prefs.edit {
                    putBoolean(StickerBotFeature.PREF_BOT_ALLOW_PRIVATE, false)
                    putBoolean(StickerBotFeature.PREF_BOT_SELF_ONLY, !groupsActive)
                }
                StickerBotConsole.append("Comandos de outras pessoas no privado desativados.")
            }
            updatingSwitches = false
            notifyPrefsUpdated()
        }

        binding.switchAllowGroups.setOnCheckedChangeListener { _, checked ->
            if (updatingSwitches) return@setOnCheckedChangeListener
            updatingSwitches = true
            if (checked) {
                binding.switchSelfOnly.isChecked = false
                prefs.edit {
                    putBoolean(StickerBotFeature.PREF_BOT_SELF_ONLY, false)
                    putBoolean(StickerBotFeature.PREF_BOT_ALLOW_GROUPS, true)
                }
                StickerBotConsole.append("Comandos de outras pessoas em grupos ATIVADOS.")
            } else {
                val privActive = binding.switchAllowPrivate.isChecked
                binding.switchSelfOnly.isChecked = !privActive
                prefs.edit {
                    putBoolean(StickerBotFeature.PREF_BOT_ALLOW_GROUPS, false)
                    putBoolean(StickerBotFeature.PREF_BOT_SELF_ONLY, !privActive)
                }
                StickerBotConsole.append("Comandos de outras pessoas em grupos desativados.")
            }
            updatingSwitches = false
            notifyPrefsUpdated()
        }

        binding.switchContextMenuShortcut.setOnCheckedChangeListener { _, checked ->
            prefs.edit { putBoolean(StickerBotFeature.PREF_BOT_CONTEXT_SHORTCUT, checked) }
            StickerBotConsole.append(
                if (checked) "Botões 'Figurinha' e 'Fig. c/ Som' ao segurar mídia/álbum ATIVADOS."
                else "Botões ao segurar mídia DESATIVADOS (apenas comandos ativos)."
            )
            notifyPrefsUpdated()
        }

        val initialMaxAge = prefs.getInt(StickerBotFeature.PREF_BOT_MAX_AGE_MINUTES, 30).coerceIn(1, 30)
        updateMaxAgeButtonLabel(initialMaxAge)
        binding.btnMaxCaptureAge.setOnClickListener {
            val ageValues = intArrayOf(5, 10, 15, 20, 30)
            val ageLabels = arrayOf(
                "Até 5 minutos",
                "Até 10 minutos",
                "Até 15 minutos",
                "Até 20 minutos",
                "Até 30 minutos (Máximo)"
            )
            val currentAge = prefs.getInt(StickerBotFeature.PREF_BOT_MAX_AGE_MINUTES, 30).coerceIn(1, 30)
            val checkedIdx = ageValues.indexOfFirst { it == currentAge }.let { if (it >= 0) it else ageValues.lastIndex }
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.sticker_bot_max_age_dialog_title)
                .setSingleChoiceItems(ageLabels, checkedIdx) { dlg, which ->
                    val chosen = ageValues[which]
                    prefs.edit { putInt(StickerBotFeature.PREF_BOT_MAX_AGE_MINUTES, chosen) }
                    updateMaxAgeButtonLabel(chosen)
                    StickerBotConsole.append("Limite de idade das mensagens captadas ajustado para $chosen min.")
                    notifyPrefsUpdated()
                    dlg.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        setupTerminalScrollTouch()

        binding.editPackName.addTextChangedListener(SimpleTextWatcher { value ->
            prefs.edit { putString(StickerBotFeature.PREF_BOT_PACK, value) }
        })

        binding.editAuthorName.addTextChangedListener(SimpleTextWatcher { value ->
            prefs.edit { putString(StickerBotFeature.PREF_BOT_AUTHOR, value) }
        })

        binding.editSelfPhone.addTextChangedListener(SimpleTextWatcher { value ->
            if (syncingPhones) return@SimpleTextWatcher
            syncingPhones = true
            prefs.edit { putString(PREF_SAVED_SELF_PHONE, value) }
            if (binding.editPairPhone.text?.toString() != value) {
                binding.editPairPhone.setText(value)
            }
            syncingPhones = false
        })

        binding.editPairPhone.addTextChangedListener(SimpleTextWatcher { value ->
            if (syncingPhones) return@SimpleTextWatcher
            syncingPhones = true
            prefs.edit { putString(PREF_SAVED_SELF_PHONE, value) }
            if (binding.editSelfPhone.text?.toString() != value) {
                binding.editSelfPhone.setText(value)
            }
            syncingPhones = false
        })

        binding.btnOpenWaMe.setOnClickListener {
            val digits = binding.editSelfPhone.text?.toString().orEmpty()
                .filter { it.isDigit() }
            if (digits.length < 10) {
                Toast.makeText(this, R.string.sticker_bot_phone_hint, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            StickerBotConsole.append("Abrindo chat seguro wa.me/$digits...")
            val waIntent = Intent(Intent.ACTION_VIEW, "https://wa.me/$digits".toUri())
            startActivity(waIntent)
        }

        binding.btnPickMediaCreate.setOnClickListener {
            try {
                pickMediaLauncher.launch("*/*")
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, R.string.no_file_picker, Toast.LENGTH_LONG).show()
            }
        }

        binding.btnClearTerminal.setOnClickListener {
            StickerBotConsole.clear()
            StickerBotConsole.append("Console limpo. Pronto.")
        }

        binding.btnCopyTerminal.setOnClickListener {
            copyTextToClipboard("WA-NI-ULTRA Bot Logs", binding.tvTerminalOutput.text?.toString().orEmpty())
            Toast.makeText(this, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
        }

        val filter = IntentFilter().apply {
            addAction(StickerBotConsole.ACTION_BOT_LOG)
            addAction(SoundStickerBotService.ACTION_ENGINE_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(
            this,
            xposedLogReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )

        if (StickerBotConsole.getAll().isEmpty()) {
            StickerBotConsole.append("WA-NI-ULTRA Bot Sob Demanda pronto — comandos: /fig (/s), /figsom (/ss) e /limites.")
        }
        StickerBotConsole.addListener(logListener)
        renderLogs(StickerBotConsole.getAll())
    }

    override fun onResume() {
        super.onResume()
        syncSoundSwitchFromPrefs()
        startStatusPoller()
    }

    override fun onPause() {
        statusPollerJob?.cancel()
        statusPollerJob = null
        super.onPause()
    }

    private fun syncSoundSwitchFromPrefs() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val enabled = prefs.getBoolean(StickerBotFeature.PREF_SOUND_ENGINE_ENABLED, true)
        if (binding.switchSoundEngineEnabled.isChecked != enabled) {
            binding.switchSoundEngineEnabled.isChecked = enabled
        }
    }

    private fun renderHibernatingPairedState(phone: String) {
        binding.tvSoundEngineStatus.text = getString(R.string.sound_engine_status_hibernating, phone)
        binding.cardPairingCodeBox.visibility = View.GONE
        binding.tilPairPhone.visibility = View.GONE
        binding.btnGeneratePairCode.visibility = View.GONE
        binding.tvSoundPairDesc.visibility = View.GONE
        binding.btnLogoutSoundEngine.visibility = View.VISIBLE
    }

    private fun renderConnectedActiveState(phone: String) {
        binding.tvSoundEngineStatus.text = getString(R.string.sound_engine_status_connected, phone)
        binding.cardPairingCodeBox.visibility = View.GONE
        binding.tilPairPhone.visibility = View.GONE
        binding.btnGeneratePairCode.visibility = View.GONE
        binding.tvSoundPairDesc.visibility = View.GONE
        binding.btnLogoutSoundEngine.visibility = View.VISIBLE
    }

    private fun renderUnpairedWaitingState(pairingCode: String) {
        binding.tvSoundEngineStatus.setText(R.string.sound_engine_status_waiting)
        binding.tilPairPhone.visibility = View.VISIBLE
        binding.btnGeneratePairCode.visibility = View.VISIBLE
        binding.tvSoundPairDesc.visibility = View.VISIBLE
        binding.btnLogoutSoundEngine.visibility = View.GONE
        if (pairingCode.isNotBlank()) {
            binding.tvPairingCodeValue.text = pairingCode
            binding.cardPairingCodeBox.visibility = View.VISIBLE
        } else {
            binding.cardPairingCodeBox.visibility = View.GONE
        }
    }

    private fun startStatusPoller() {
        statusPollerJob?.cancel()
        statusPollerJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                val st = SoundBotClient.getStatus(1000, keepAwake = false)
                val (hasSavedDisk, diskPhone) = if (st == null) {
                    SoundBotClient.readSavedSessionFromDisk(this@StickerBotActivity)
                } else {
                    Pair(false, "")
                }

                withContext(Dispatchers.Main) {
                    if (st == null) {
                        if (hasSavedDisk) {
                            renderHibernatingPairedState(diskPhone)
                        } else {
                            renderUnpairedWaitingState("")
                        }
                    } else {
                        for (line in st.logs) {
                            if (seenDaemonLogs.add(line)) {
                                StickerBotConsole.appendRaw(line)
                            }
                        }
                        when (st.state) {
                            "connected" -> renderConnectedActiveState(st.userPhone)
                            "hibernating" -> {
                                if (st.userPhone.isNotBlank()) {
                                    renderHibernatingPairedState(st.userPhone)
                                } else {
                                    renderUnpairedWaitingState("")
                                }
                            }
                            "connecting" -> {
                                binding.tvSoundEngineStatus.setText(R.string.sound_engine_status_connecting)
                                binding.btnLogoutSoundEngine.visibility = View.VISIBLE
                            }
                            else -> renderUnpairedWaitingState(st.pairingCode)
                        }
                    }
                }
                delay(2000L)
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun copyTextToClipboard(label: String, text: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTerminalScrollTouch() {
        val disallowParentIntercept = View.OnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }
        binding.terminalScroll.setOnTouchListener(disallowParentIntercept)
        binding.tvTerminalOutput.setOnTouchListener(disallowParentIntercept)
    }

    private fun renderLogs(lines: List<String>) {
        binding.tvTerminalOutput.text = lines.joinToString("\n")
        binding.terminalScroll.post {
            binding.terminalScroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun convertPickedMediaAndShare(uri: Uri) {
        val withSound = binding.switchWithSound.isChecked
        val fullFrame = binding.switchFullFrame.isChecked
        val pack = binding.editPackName.text?.toString().orEmpty().ifBlank { "WA-NI-ULTRA" }
        val author = binding.editAuthorName.text?.toString().orEmpty().ifBlank { "@NickC137" }

        SoundStickerBotService.start(this)
        binding.btnPickMediaCreate.isEnabled = false
        lifecycleScope.launch(Dispatchers.IO) {
            var tempInput: File? = null
            var opusOut: File? = null
            try {
                val mime = contentResolver.getType(uri).orEmpty().lowercase(Locale.ROOT)
                val isGif = mime == "image/gif"
                val isVideo = mime.startsWith("video/") || isGif

                if (withSound && (!isVideo || isGif)) {
                    throw IllegalStateException("Figurinhas com som são exclusivas para vídeos com áudio! Desmarque a opção de áudio para imagens ou GIFs.")
                }

                val ext = when {
                    isGif -> "gif"
                    isVideo -> "mp4"
                    else -> "jpg"
                }
                val workDir = File(cacheDir, "sticker_studio").apply { mkdirs() }
                tempInput = File(workDir, "input_${System.currentTimeMillis()}.$ext")

                contentResolver.openInputStream(uri)?.use { input ->
                    tempInput.outputStream().use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("Não foi possível ler o arquivo selecionado.")

                StickerBotConsole.append("Mídia carregada (${tempInput.length() / 1024} KB) — tipo: ${if (isGif) "GIF" else if (isVideo) "Vídeo" else "Imagem"}")

                val opts = WebpStickerEncoder.StickerOptions(
                    fitMode = if (fullFrame) WebpStickerEncoder.FitMode.CONTAIN else WebpStickerEncoder.FitMode.CROP,
                    durationMs = if (isVideo && withSound) WebpStickerEncoder.DEFAULT_SOUND_ANIM_DURATION_MS else WebpStickerEncoder.DEFAULT_ANIM_DURATION_MS,
                    keepDuration = withSound
                )
                val encoded = if (isVideo) {
                    WebpStickerEncoder.createAnimatedSticker(tempInput, fullFrame, pack, author, opts) {
                        StickerBotConsole.append(it)
                    }
                } else {
                    WebpStickerEncoder.createStaticSticker(tempInput, fullFrame, pack, author, opts) {
                        StickerBotConsole.append(it)
                    }
                }

                val sharedDir = runCatching {
                    File(App.waEnhancerFolder, "Stickers").apply { mkdirs() }
                }.getOrNull()?.takeIf { it.exists() && it.canWrite() } ?: workDir

                val ts = System.currentTimeMillis()
                var finalWebpBytes = encoded.webpBytes

                if (isVideo && !isGif && withSound) {
                    val maxAudioMs = if (encoded.isAnimated && encoded.durationMs > 200L) {
                        (encoded.durationMs - 30L).coerceAtLeast(200L)
                    } else {
                        WebpStickerEncoder.DEFAULT_SOUND_ANIM_DURATION_MS
                    }
                    StickerBotConsole.append("Convertendo áudio para Ogg/Opus 48kHz (sincronizado em ${maxAudioMs / 1000f}s)...")
                    val converted = AudioOpusConverter.convert(
                        tempInput.absolutePath,
                        maxAudioMs * 1000L,
                        workDir
                    )
                    if (converted != null && converted.exists() && converted.length() > 0) {
                        val sharedOpus = File(sharedDir, "figurinha_som_$ts.opus")
                        converted.copyTo(sharedOpus, overwrite = true)
                        converted.delete()
                        opusOut = sharedOpus
                        finalWebpBytes = WebpStickerEncoder.tagSoundSticker(
                            finalWebpBytes,
                            sharedOpus.readBytes(),
                            pack,
                            author
                        )
                        StickerBotConsole.append("Áudio Opus gerado: ${sharedOpus.length() / 1024} KB (EXIF 🔊 + SHA-256 gravado)")
                    } else {
                        throw IllegalStateException("Este vídeo não possui áudio! Desmarque a opção de áudio para enviar sem som.")
                    }
                }

                val outWebp = File(sharedDir, "figurinha_$ts.webp")
                outWebp.writeBytes(finalWebpBytes)

                val targetPhone = withContext(Dispatchers.Main) {
                    binding.editSelfPhone.text?.toString().orEmpty()
                }
                val digits = targetPhone.filter { it.isDigit() }

                for (w in 1..20) {
                    val st = SoundBotClient.getStatus(700, keepAwake = true)
                    if (st != null && st.state == "connected") break
                    delay(450L)
                }

                val sendRes = if (opusOut != null && opusOut.exists()) {
                    SoundBotClient.sendSoundSticker(
                        chatJid = digits,
                        isSelfChat = digits.length < 10,
                        keyId = null,
                        webpBytes = finalWebpBytes,
                        opusBytes = opusOut.readBytes(),
                        durationMs = encoded.durationMs.coerceAtLeast(1000L),
                        isAnimated = encoded.isAnimated,
                        packName = pack,
                        author = author
                    )
                } else {
                    SoundBotClient.sendPlainSticker(
                        chatJid = digits,
                        isSelfChat = digits.length < 10,
                        keyId = null,
                        webpBytes = finalWebpBytes,
                        isAnimated = encoded.isAnimated,
                        packName = pack,
                        author = author
                    )
                }

                if (sendRes.ok) {
                    StickerBotConsole.append("Figurinha entregue no WhatsApp! (Motor hibernará em 90s sem uso)")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@StickerBotActivity,
                            "Figurinha enviada para o WhatsApp!",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else {
                    throw IllegalStateException(sendRes.error)
                }
            } catch (e: Throwable) {
                StickerBotConsole.append("Erro: ${e.message}")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@StickerBotActivity, e.message, Toast.LENGTH_LONG).show()
                }
            } finally {
                tempInput?.delete()
                withContext(Dispatchers.Main) {
                    binding.btnPickMediaCreate.isEnabled = true
                }
            }
        }
    }

    private fun updateMaxAgeButtonLabel(minutes: Int) {
        binding.btnMaxCaptureAge.text = getString(R.string.sticker_bot_max_age_fmt, minutes)
    }

    private fun notifyPrefsUpdated() {
        App.instance.sendBroadcast(Intent("${BuildConfig.APPLICATION_ID}.PREFS_CHANGED"))
    }

    override fun onDestroy() {
        statusPollerJob?.cancel()
        StickerBotConsole.removeListener(logListener)
        runCatching { unregisterReceiver(xposedLogReceiver) }
        super.onDestroy()
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    private class SimpleTextWatcher(private val onChanged: (String) -> Unit) : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            onChanged(s?.toString().orEmpty())
        }
    }

    companion object {
        private const val PREF_SAVED_SELF_PHONE = "sticker_bot_saved_self_phone"
    }
}
