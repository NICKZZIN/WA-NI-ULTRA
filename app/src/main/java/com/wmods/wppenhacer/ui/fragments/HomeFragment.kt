package com.wmods.wppenhacer.ui.fragments

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.highcapable.yukihookapi.YukiHook
import com.wmods.wppenhacer.App
import com.wmods.wppenhacer.BuildConfig
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.UpdateChecker
import com.wmods.wppenhacer.activities.StickerBotActivity
import com.wmods.wppenhacer.adapter.LogLineAdapter
import com.wmods.wppenhacer.databinding.DialogDiagnosticsLogBinding
import com.wmods.wppenhacer.databinding.FragmentHomeBinding
import com.wmods.wppenhacer.ui.fragments.base.BaseFragment
import com.wmods.wppenhacer.utils.RootDiagnostics
import com.wmods.wppenhacer.xposed.core.FeatureLoader
import com.wmods.wppenhacer.xposed.utils.Utils
import io.noties.markwon.Markwon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

class HomeFragment : BaseFragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!
    private var latestUpdateUrl: String = UpdateChecker.GITHUB_RELEASES_URL
    private var latestUpdateResult: UpdateChecker.UpdateResult? = null
    private var lastHomeUpdateCheckMs: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val intentFilter = IntentFilter("${BuildConfig.APPLICATION_ID}.RECEIVER_WPP")
        ContextCompat.registerReceiver(requireContext(), object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                try {
                    if (FeatureLoader.PACKAGE_WPP == intent.getStringExtra("PKG")) {
                        receiverBroadcastWpp(context, intent)
                    } else {
                        receiverBroadcastBusiness(context, intent)
                    }
                } catch (_: Exception) {
                }
            }
        }, intentFilter, ContextCompat.RECEIVER_EXPORTED)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)

        checkStateWpp(requireActivity())
        YukiHook.Status.observeFrameworkService(viewLifecycleOwner.lifecycle) {
            if (_binding != null) updateModuleStatus()
        }

        binding.rebootBtn.setOnClickListener { view ->
            animateClick(view)
            App.instance.restartApp(FeatureLoader.PACKAGE_WPP)
            disableWpp()
        }

        binding.scrollDiagBtn.setOnClickListener { view ->
            animateClick(view)
            binding.nestedScrollView.post {
                _binding?.let { b ->
                    b.nestedScrollView.smoothScrollTo(0, b.diagCard.top)
                }
            }
        }

        binding.rebootBtn2.setOnClickListener { view ->
            animateClick(view)
            App.instance.restartApp(FeatureLoader.PACKAGE_BUSINESS)
            disableBusiness()
        }

        binding.openStickerBotBtn.setOnClickListener { view ->
            animateClick(view)
            startActivity(Intent(requireContext(), StickerBotActivity::class.java))
        }

        binding.updateCard.setOnClickListener { view ->
            animateClick(view)
            val info = latestUpdateResult
            if (info != null && info.isNewVersion) {
                showHomeUpdateDialog(info)
            } else {
                Toast.makeText(requireContext(), "Verificando atualizações no GitHub...", Toast.LENGTH_SHORT).show()
                checkForUpdates(userInitiated = true)
            }
        }

        binding.diagBtn.setOnClickListener { view ->
            animateClick(view)
            showDiagnosticsDialog()
        }

        checkForUpdates()
        startCardAnimations()

        return binding.root
    }

    private fun startCardAnimations() {
        val context = context ?: return
        val slideUp = AnimationUtils.loadAnimation(context, R.anim.slide_up)
        val fadeIn = AnimationUtils.loadAnimation(context, R.anim.fade_in)

        binding.status.startAnimation(slideUp)

        binding.status2.postDelayed({
            if (!isAdded || _binding == null) return@postDelayed
            val anim = AnimationUtils.loadAnimation(requireContext(), R.anim.slide_up)
            binding.status2.startAnimation(anim)
        }, 100)

        binding.status3.postDelayed({
            if (!isAdded || _binding == null) return@postDelayed
            val anim = AnimationUtils.loadAnimation(requireContext(), R.anim.slide_up)
            binding.status3.startAnimation(anim)
        }, 200)

        binding.infoCard.postDelayed({
            if (!isAdded || _binding == null) return@postDelayed
            binding.infoCard.startAnimation(fadeIn)
        }, 300)

        binding.updateCard.postDelayed({
            if (!isAdded || _binding == null) return@postDelayed
            val anim = AnimationUtils.loadAnimation(requireContext(), R.anim.slide_up)
            binding.updateCard.startAnimation(anim)
        }, 400)
    }

    private fun animateClick(view: View) {
        val scaleIn = AnimationUtils.loadAnimation(context, R.anim.scale_in)
        view.startAnimation(scaleIn)
    }

    override fun onResume() {
        super.onResume()
        setDisplayHomeAsUpEnabled(false)
        updatePackageStatuses(requireContext())
        if (System.currentTimeMillis() - lastHomeUpdateCheckMs >= 20_000L) {
            checkForUpdates(userInitiated = false)
        }
    }

    private fun receiverBroadcastBusiness(context: Context, intent: Intent) {
        if (App.isOriginalPackage) binding.status3.visibility = View.VISIBLE
        binding.statusTitle3.setText(R.string.business_in_background)
        val version = intent.getStringExtra("VERSION")
        val blocked = intent.getBooleanExtra("BLOCKED_BY_VERSION", false)
        val supportedList =
            context.resources.getStringArray(R.array.supported_versions_business).toList()
        if (blocked) {
            binding.statusSummary3.text = getString(R.string.version_s_blocked, version)
            binding.status3.getChildAt(0).setBackgroundResource(R.drawable.gradient_error)
            binding.statusIcon3.setImageResource(R.drawable.ic_round_error_outline_24)
        } else if (isSupportedVersion(version, supportedList)) {
            binding.statusSummary3.text = getString(R.string.version_s, version)
            binding.status3.getChildAt(0).setBackgroundResource(R.drawable.gradient_success)
            binding.statusIcon3.setImageResource(R.drawable.ic_round_check_circle_24)
        } else {
            binding.statusSummary3.text = getString(R.string.version_s_not_listed, version)
            binding.status3.getChildAt(0).setBackgroundResource(R.drawable.gradient_warning)
            binding.statusIcon3.setImageResource(R.drawable.ic_round_warning_24)
        }
        binding.rebootBtn2.visibility = View.VISIBLE
        binding.statusSummary3.visibility = View.VISIBLE
    }

    private fun receiverBroadcastWpp(context: Context, intent: Intent) {
        binding.statusTitle2.setText(R.string.whatsapp_in_background)
        val version = intent.getStringExtra("VERSION")
        val blocked = intent.getBooleanExtra("BLOCKED_BY_VERSION", false)
        val supportedList =
            context.resources.getStringArray(R.array.supported_versions_wpp).toList()

        if (blocked) {
            binding.statusSummary1.text = getString(R.string.version_s_blocked, version)
            binding.status2.getChildAt(0).setBackgroundResource(R.drawable.gradient_error)
            binding.statusIcon2.setImageResource(R.drawable.ic_round_error_outline_24)
        } else if (isSupportedVersion(version, supportedList)) {
            binding.statusSummary1.text = getString(R.string.version_s, version)
            binding.status2.getChildAt(0).setBackgroundResource(R.drawable.gradient_success)
            binding.statusIcon2.setImageResource(R.drawable.ic_round_check_circle_24)
        } else {
            binding.statusSummary1.text = getString(R.string.version_s_not_listed, version)
            binding.status2.getChildAt(0).setBackgroundResource(R.drawable.gradient_warning)
            binding.statusIcon2.setImageResource(R.drawable.ic_round_warning_24)
        }
        binding.rebootBtn.visibility = View.VISIBLE
        binding.statusSummary1.visibility = View.VISIBLE
    }

    private fun updateModuleStatus() {
        if (YukiHook.Status.isModuleActive) {
            binding.statusIcon.setImageResource(R.drawable.ic_round_check_circle_24)
            binding.statusTitle.setText(R.string.module_enabled)
            binding.statusSummary.text =
                String.format(getString(R.string.version_s), BuildConfig.VERSION_NAME)
            binding.statusSummary.visibility = View.VISIBLE
            binding.status.getChildAt(0).setBackgroundResource(R.drawable.gradient_success)
        } else {
            binding.statusIcon.setImageResource(R.drawable.ic_round_error_outline_24)
            binding.statusTitle.setText(R.string.module_disabled)
            binding.status.getChildAt(0).setBackgroundResource(R.drawable.gradient_error)
            binding.statusSummary.visibility = View.GONE
        }
    }

    private fun checkStateWpp(activity: FragmentActivity) {
        updateModuleStatus()
        if (isInstalled(FeatureLoader.PACKAGE_WPP) && App.isOriginalPackage) {
            disableWpp()
        } else {
            binding.status2.visibility = View.GONE
        }
        if (App.isOriginalPackage) {
            binding.status3.visibility = View.GONE
        }
        checkWpp(activity)
        if (App.isOriginalPackage) {
            binding.listWpp.text =
                activity.resources.getStringArray(R.array.supported_versions_wpp).contentToString()
        } else {
            binding.listWppTitle.visibility = View.GONE
            binding.listWpp.visibility = View.GONE
        }
        binding.listBusiness.text =
            activity.resources.getStringArray(R.array.supported_versions_business).contentToString()
        updatePackageStatuses(activity)
    }

    private fun updatePackageStatuses(context: Context) {
        updatePackageStatus(
            context,
            binding.whatsappPackageSummary,
            binding.whatsappPackageIcon,
            FeatureLoader.PACKAGE_WPP,
            context.resources.getStringArray(R.array.supported_versions_wpp).toList()
        )
        updatePackageStatus(
            context,
            binding.businessPackageSummary,
            binding.businessPackageIcon,
            FeatureLoader.PACKAGE_BUSINESS,
            context.resources.getStringArray(R.array.supported_versions_business).toList()
        )
    }

    private fun updatePackageStatus(
        context: Context,
        summary: android.widget.TextView,
        icon: android.widget.ImageView,
        packageName: String,
        supportedVersions: List<String>
    ) {
        val packageInfo = try {
            context.packageManager.getPackageInfo(packageName, 0)
        } catch (_: Exception) {
            null
        }

        if (packageInfo == null) {
            summary.setText(R.string.app_not_installed)
            icon.setImageResource(R.drawable.ic_round_error_outline_24)
            return
        }

        val version = packageInfo.versionName
        if (version.isNullOrBlank()) {
            summary.setText(R.string.app_installed_version_unknown)
            icon.setImageResource(R.drawable.ic_round_warning_24)
            return
        }

        val supported = isSupportedVersion(version, supportedVersions)
        summary.text = getString(
            if (supported) R.string.app_version_s_supported else R.string.app_version_s_unsupported,
            version
        )
        icon.setImageResource(
            if (supported) R.drawable.ic_round_check_circle_24 else R.drawable.ic_round_warning_24
        )
    }

    @Suppress("SameParameterValue")
    private fun isInstalled(packageWpp: String): Boolean {
        return try {
            App.instance.packageManager.getPackageInfo(packageWpp, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun isSupportedVersion(version: String?, supportedVersions: List<String>): Boolean {
        return version != null && supportedVersions.any {
            version.startsWith(it.replace(".xx", ""))
        }
    }

    private fun disableBusiness() {
        binding.statusIcon3.setImageResource(R.drawable.ic_round_error_outline_24)
        binding.statusTitle3.setText(R.string.business_is_not_running_or_has_not_been_activated_in_lsposed)
        binding.status3.getChildAt(0).setBackgroundResource(R.drawable.gradient_error)
        binding.statusSummary3.visibility = View.GONE
        binding.rebootBtn2.visibility = View.GONE
    }

    private fun disableWpp() {
        binding.statusIcon2.setImageResource(R.drawable.ic_round_error_outline_24)
        binding.statusTitle2.setText(R.string.whatsapp_is_not_running_or_has_not_been_activated_in_lsposed)
        binding.status2.getChildAt(0).setBackgroundResource(R.drawable.gradient_error)
        binding.statusSummary1.visibility = View.GONE
        binding.rebootBtn.visibility = View.GONE
    }

    private fun checkWpp(activity: FragmentActivity) {
        val checkWpp = Intent("${BuildConfig.APPLICATION_ID}.CHECK_WPP")
        activity.sendBroadcast(checkWpp)
    }

    private fun checkForUpdates(userInitiated: Boolean = false) {
        val act = activity ?: return
        lastHomeUpdateCheckMs = System.currentTimeMillis()
        binding.updateSummary.text = getString(R.string.current_version_s, BuildConfig.VERSION_NAME)

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val installedTs = UpdateChecker.resolveInstalledModuleTimestampMs(act)
                val result = UpdateChecker.checkLatest(
                    currentVersionName = BuildConfig.VERSION_NAME,
                    installedTimestampMs = installedTs,
                    currentVersionCode = BuildConfig.VERSION_CODE
                )
                latestUpdateResult = result
                if (result == null) {
                    updateCardState(success = false, isUpToDate = false, newVersion = null)
                    if (userInitiated) {
                        withContext(Dispatchers.Main) {
                            if (isAdded) {
                                Toast.makeText(requireContext(), R.string.update_check_failed, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                } else {
                    latestUpdateUrl = if (result.isNewVersion) {
                        result.downloadUrl
                    } else {
                        UpdateChecker.GITHUB_RELEASES_URL
                    }
                    updateCardState(
                        success = true,
                        isUpToDate = !result.isNewVersion,
                        newVersion = result.versionLabel
                    )
                    if (userInitiated) {
                        withContext(Dispatchers.Main) {
                            if (!isAdded) return@withContext
                            if (result.isNewVersion) {
                                showHomeUpdateDialog(result)
                            } else {
                                Toast.makeText(requireContext(), R.string.up_to_date, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            } catch (_: UnknownHostException) {
                updateCardState(success = false, isUpToDate = false, newVersion = null)
            } catch (_: Exception) {
                updateCardState(success = false, isUpToDate = false, newVersion = null)
            }
        }
    }

    private fun showHomeUpdateDialog(info: UpdateChecker.UpdateResult) {
        val act = activity ?: return
        val markwon = Markwon.create(act)
        val md = buildString {
            append("📦 **Nova versão:** `").append(info.versionLabel).append("`\n")
            append("📱 **Instalada:** `").append(BuildConfig.VERSION_NAME).append("`\n\n")
            append("### Novidades\n\n").append(info.changelog)
        }
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.update_dialog_title)
            .setMessage(markwon.toMarkdown(md))
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton("Ver Release") { _, _ ->
                Utils.openLink(act, info.releasePageUrl)
            }
            .setPositiveButton("Baixar e Instalar") { _, _ ->
                com.wmods.wppenhacer.utils.ApkUpdater.startUpdateFlow(
                    act,
                    info.downloadUrl,
                    info.versionLabel
                )
            }
            .show()
    }

    private suspend fun updateCardState(
        success: Boolean,
        isUpToDate: Boolean,
        newVersion: String?
    ) {
        withContext(Dispatchers.Main) {
            if (_binding == null || !isAdded) return@withContext

            if (!success) {
                binding.updateIcon.setImageResource(R.drawable.ic_round_error_outline_24)
                binding.updateTitle.setText(R.string.update_check_failed)
                binding.updateSummary.setText(R.string.update_check_failed_summary)
                binding.updateCard.getChildAt(0).setBackgroundResource(R.drawable.gradient_warning)
            } else if (isUpToDate) {
                binding.updateIcon.setImageResource(R.drawable.ic_round_check_circle_24)
                binding.updateTitle.setText(R.string.up_to_date)
                binding.updateSummary.text =
                    getString(R.string.current_version_s, BuildConfig.VERSION_NAME)
                binding.updateCard.getChildAt(0).setBackgroundResource(R.drawable.gradient_success)
            } else {
                binding.updateIcon.setImageResource(R.drawable.ic_round_update_24)
                binding.updateTitle.setText(R.string.update_available)
                binding.updateSummary.text =
                    getString(R.string.update_available_summary, newVersion)
                binding.updateCard.getChildAt(0).setBackgroundResource(R.drawable.gradient_update)
            }
        }
    }

    private fun showDiagnosticsDialog() {
        val context = requireContext()
        val dialogBinding = DialogDiagnosticsLogBinding.inflate(LayoutInflater.from(context))
        val logAdapter = LogLineAdapter()

        dialogBinding.logRecycler.layoutManager = LinearLayoutManager(context)
        dialogBinding.logRecycler.adapter = logAdapter

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.diag_dialog_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.diag_close, null)
            .setCancelable(true)
            .show()

        val handler = Handler(Looper.getMainLooper())
        val queue = ConcurrentLinkedQueue<RootDiagnostics.LogEntry>()
        val finished = AtomicBoolean(false)

        val hmaBlockMessage = getString(R.string.diag_hma_disable)
        val denylistBlockMessage = getString(R.string.diag_denylist_disable)
        RootDiagnostics.runDiagnostics(context, { entry ->
            if (!isAdded) return@runDiagnostics
            queue.add(entry)
            if (entry.message == hmaBlockMessage) {
                handler.post { dialogBinding.fixHmaButton.visibility = View.VISIBLE }
            } else if (entry.message == denylistBlockMessage) {
                handler.post { dialogBinding.fixDenylistButton.visibility = View.VISIBLE }
            }
        }) { finished.set(true) }

        dialogBinding.fixDenylistButton.setOnClickListener {
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.diag_denylist_fix_confirm_title)
                .setMessage(R.string.diag_denylist_fix_confirm_message)
                .setPositiveButton(R.string.diag_hma_fix_confirm) { _, _ ->
                    dialogBinding.fixDenylistButton.isEnabled = false
                    fixMagiskDenylist(context, dialogBinding.fixDenylistButton)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        dialogBinding.fixHmaButton.setOnClickListener {
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.diag_hma_fix_confirm_title)
                .setMessage(R.string.diag_hma_fix_confirm_message)
                .setPositiveButton(R.string.diag_hma_fix_confirm) { _, _ ->
                    dialogBinding.fixHmaButton.isEnabled = false
                    fixHideMyAppList(context, dialog, dialogBinding.fixHmaButton)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        val poller = object : Runnable {
            private var emptyCycles = 0

            override fun run() {
                if (!isAdded || _binding == null || !dialog.isShowing) return

                val entry = queue.poll()
                if (entry != null) {
                    emptyCycles = 0
                    logAdapter.add(entry)
                    dialogBinding.logRecycler.smoothScrollToPosition(logAdapter.itemCount - 1)
                    handler.postDelayed(this, 120)
                } else if (!finished.get()) {
                    handler.postDelayed(this, 120)
                } else if (emptyCycles < 50) {
                    emptyCycles++
                    handler.postDelayed(this, 120)
                }
            }
        }
        handler.postDelayed(poller, 120)
    }

    private fun fixHideMyAppList(
        context: Context,
        diagnosticsDialog: androidx.appcompat.app.AlertDialog,
        button: View
    ) {
        lifecycleScope.launch(Dispatchers.IO) {
            val result = RootDiagnostics.fixHideMyAppList(context) { }
            withContext(Dispatchers.Main) {
                if (_binding == null || !isAdded) return@withContext
                button.isEnabled = true
                when (result) {
                    RootDiagnostics.FixResult.FIXED -> {
                        diagnosticsDialog.dismiss()
                        MaterialAlertDialogBuilder(context)
                            .setTitle(R.string.diag_hma_fix_reboot_title)
                            .setMessage(R.string.diag_hma_fix_reboot_message)
                            .setCancelable(false)
                            .setPositiveButton(R.string.diag_hma_fix_reboot_now) { _, _ ->
                                RootDiagnostics.rebootDevice()
                            }
                            .setNegativeButton(R.string.diag_hma_fix_later, null)
                            .show()
                    }

                    RootDiagnostics.FixResult.NOTHING_TO_FIX ->
                        Toast.makeText(context, R.string.diag_hma_fix_nothing, Toast.LENGTH_LONG).show()

                    RootDiagnostics.FixResult.FAILED ->
                        Toast.makeText(context, R.string.diag_hma_fix_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun fixMagiskDenylist(context: Context, button: View) {
        lifecycleScope.launch(Dispatchers.IO) {
            val result = RootDiagnostics.fixMagiskDenylist(context) { }
            withContext(Dispatchers.Main) {
                if (_binding == null || !isAdded) return@withContext
                val message = when (result) {
                    RootDiagnostics.FixResult.FIXED -> R.string.diag_denylist_fix_done
                    RootDiagnostics.FixResult.NOTHING_TO_FIX -> R.string.diag_denylist_fix_nothing
                    RootDiagnostics.FixResult.FAILED -> R.string.diag_denylist_fix_failed
                }
                if (result == RootDiagnostics.FixResult.FAILED) {
                    button.isEnabled = true
                } else {
                    button.visibility = View.GONE
                }
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
