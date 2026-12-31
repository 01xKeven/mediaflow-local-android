package com.mediaflow.proxy.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import kotlinx.coroutines.delay
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mediaflow.proxy.AdSessionManager
import com.mediaflow.proxy.BatteryOptimization
import com.mediaflow.proxy.MainActivity
import com.mediaflow.proxy.MonetagAds
import com.mediaflow.proxy.NetworkUtils
import com.mediaflow.proxy.ProxyConfig
import com.mediaflow.proxy.ProxyService
import com.mediaflow.proxy.R
import com.mediaflow.proxy.StartIoAds
import com.mediaflow.proxy.databinding.FragmentStatusBinding
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class StatusFragment : Fragment() {

    private var _binding: FragmentStatusBinding? = null
    private val binding get() = _binding!!
    private val vm: MainViewModel by activityViewModels()

    private var awaitingBatteryExemptionForSvc: ProxyService? = null
    private var showActivatedDialogOnNextRunning = false
    private var latestConfig: ProxyConfig = ProxyConfig()
    private var updatingToggleFromState = false

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        proceedWithBatteryCheck()
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentStatusBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        activity?.let { act ->
            MonetagAds.loadBanner(act, binding.bannerWebview)
        }

        binding.toggleMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || updatingToggleFromState || vm.isRunning.value) return@addOnButtonCheckedListener
            val wantLocal = checkedId == R.id.btn_mode_local
            if (wantLocal != latestConfig.localOnlyMode) {
                val updated = latestConfig.copy(localOnlyMode = wantLocal)
                latestConfig = updated
                vm.saveConfig(updated)
            }
            binding.tvModeDesc.text = getString(
                if (wantLocal) R.string.mode_local_desc else R.string.mode_tunnel_desc
            )
        }

        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(vm.isRunning, vm.config, vm.tunnelUrl, vm.tunnelReady) { running, cfg, tunnelUrl, tunnelReady ->
                    StatusUiState(running, cfg, tunnelUrl, tunnelReady)
                }.collect { (running, cfg, tunnelUrl, tunnelReady) ->
                    latestConfig = cfg
                    val localOnly = cfg.localOnlyMode
                    val isConnected = running && (localOnly || (tunnelUrl != null && tunnelReady))
                    val password = cfg.apiPassword.ifEmpty { "mediaflow" }

                    // Sync mode toggle with persisted config and lock while running
                    updatingToggleFromState = true
                    val targetBtn = if (localOnly) R.id.btn_mode_local else R.id.btn_mode_tunnel
                    if (binding.toggleMode.checkedButtonId != targetBtn) {
                        binding.toggleMode.check(targetBtn)
                    }
                    updatingToggleFromState = false
                    binding.toggleMode.isEnabled = !running
                    binding.btnModeTunnel.isEnabled = !running
                    binding.btnModeLocal.isEnabled = !running
                    binding.tvModeDesc.text = getString(
                        if (localOnly) R.string.mode_local_desc else R.string.mode_tunnel_desc
                    )

                    binding.btnToggle.text = getString(if (running) R.string.btn_stop else R.string.btn_start)
                    binding.btnRetryTunnel.visibility =
                        if (running && !localOnly && tunnelUrl != null && !tunnelReady) View.VISIBLE else View.GONE
                    binding.btnRetryTunnel.setOnClickListener {
                        val svc = (activity as? MainActivity)?.proxyService ?: return@setOnClickListener
                        binding.btnRetryTunnel.isEnabled = false
                        vm.setTunnelReady(false)
                        Toast.makeText(requireContext(), getString(R.string.toast_retrying_tunnel), Toast.LENGTH_SHORT).show()
                        svc.tunnelManager.start(cfg.port)
                        binding.btnRetryTunnel.postDelayed({
                            if (_binding != null) binding.btnRetryTunnel.isEnabled = true
                        }, 3_000L)
                    }

                    updateStatusTexts(running, localOnly, tunnelUrl, tunnelReady)
                    updateExtendButtonState(isConnected)

                    // Connection details card
                    binding.cardConnection.visibility = if (running) View.VISIBLE else View.GONE
                    val activeUrl: String?
                    if (localOnly) {
                        val localUrl = NetworkUtils.buildAccessUrl(cfg.port)
                        activeUrl = localUrl
                        binding.tvConnWarning.text = getString(R.string.conn_warning_local)
                        binding.tvConnUrlLabel.text = getString(R.string.conn_label_local_url)
                        binding.tvTunnelUrl.text = localUrl
                        binding.btnCopyTunnel.isEnabled = true
                        binding.btnCopyTunnel.setOnClickListener {
                            copyText(getString(R.string.label_local_url), localUrl)
                        }
                    } else {
                        val fixedUrl = (activity as? MainActivity)?.proxyService?.tunnelManager?.aliasUrl
                        activeUrl = fixedUrl ?: tunnelUrl
                        binding.tvConnWarning.text = getString(R.string.conn_warning_tunnel)
                        binding.tvConnUrlLabel.text = getString(R.string.conn_label_tunnel_url)
                        binding.tvTunnelUrl.text = fixedUrl ?: (tunnelUrl ?: getString(R.string.conn_generating_tunnel))
                        binding.btnCopyTunnel.isEnabled = !fixedUrl.isNullOrBlank()
                        binding.btnCopyTunnel.setOnClickListener {
                            if (!fixedUrl.isNullOrBlank()) copyText(getString(R.string.label_fixed_url), fixedUrl)
                        }
                    }

                    binding.tvProxyPassword.text = password
                    binding.btnOpenBrowser.isEnabled = running
                    binding.btnOpenBrowser.setOnClickListener {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:${cfg.port}")))
                    }
                    binding.btnCopyPassword.setOnClickListener {
                        copyText(getString(R.string.label_password), password)
                    }

                    if (isConnected && !activeUrl.isNullOrBlank() && showActivatedDialogOnNextRunning) {
                        showActivatedDialogOnNextRunning = false
                        showActivatedDialog(activeUrl, password, localOnly)
                    }
                }
            }
        }

        // Periodic UI refresh so remaining time and "+6h" button stay accurate.
        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    delay(60_000L)
                    if (_binding != null && vm.isRunning.value) {
                        val localOnly = latestConfig.localOnlyMode
                        val tunnelUrl = vm.tunnelUrl.value
                        val tunnelReady = vm.tunnelReady.value
                        val isConnected = localOnly || (tunnelUrl != null && tunnelReady)
                        updateStatusTexts(true, localOnly, tunnelUrl, tunnelReady)
                        updateExtendButtonState(isConnected)
                    }
                }
            }
        }

        // Logs
        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.logs.collect { lines ->
                    binding.tvLogs.text = lines.joinToString("\n")
                    binding.scrollLogs.post { binding.scrollLogs.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }

        binding.btnToggle.setOnClickListener {
            val svc = (activity as? MainActivity)?.proxyService
            if (vm.isRunning.value) {
                showActivatedDialogOnNextRunning = false
                svc?.stopProxy()
                return@setOnClickListener
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                proceedWithBatteryCheck()
            }
        }

        binding.btnExtendSession.setOnClickListener {
            extendSessionWithAd()
        }

        binding.btnClearLogs.setOnClickListener { vm.clearLogs() }

        binding.btnExportLogs.setOnClickListener {
            val text = vm.logs.value.joinToString("\n")
            if (text.isBlank()) {
                Toast.makeText(requireContext(), getString(R.string.toast_no_logs), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val ctx = requireContext()
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val file = File(ctx.cacheDir, "mediaflow-logs-$stamp.txt").apply { writeText(text) }
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "MediaFlow Local Logs")
                clipData = ClipData.newRawUri("MediaFlow Local Logs", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.chooser_export_logs)))
        }
    }

    private fun proceedWithBatteryCheck() {
        val svc = (activity as? MainActivity)?.proxyService
        if (BatteryOptimization.isIgnored(requireContext())) {
            activateWithAd(svc)
        } else {
            requireBatteryExemption(svc)
        }
    }

    private fun updateExtendButtonState(isConnected: Boolean) {
        if (_binding == null || !isAdded) return
        val canExtend = isConnected && AdSessionManager.canExtendSession(requireContext())
        binding.btnExtendSession.visibility = if (canExtend) View.VISIBLE else View.GONE
    }

    private data class StatusUiState(
        val running: Boolean,
        val config: ProxyConfig,
        val tunnelUrl: String?,
        val tunnelReady: Boolean,
    )

    private fun updateStatusTexts(running: Boolean, localOnly: Boolean, tunnelUrl: String?, tunnelReady: Boolean) {
        if (_binding == null || !isAdded) return
        val dotColor = when {
            !running -> "#F44336"
            localOnly -> "#4CAF50"
            tunnelUrl == null -> "#F9A825"
            !tunnelReady -> "#FB8C00"
            else -> "#4CAF50"
        }
        binding.statusDot.background?.mutate()?.setTint(Color.parseColor(dotColor))

        binding.tvStatus.text = when {
            !running -> getString(R.string.status_stopped)
            localOnly -> getString(R.string.status_active_local)
            tunnelUrl == null -> getString(R.string.status_starting_tunnel)
            !tunnelReady -> getString(R.string.status_connecting_dns)
            else -> getString(R.string.status_active_tunnel)
        }
        binding.tvSubtitle.text = if (running) {
            when {
                localOnly -> {
                    val remaining = AdSessionManager.remainingFormatted(requireContext())
                    getString(R.string.subtitle_active_local, remaining)
                }
                tunnelUrl == null -> getString(R.string.subtitle_starting_tunnel)
                !tunnelReady -> getString(R.string.subtitle_connecting_dns)
                else -> {
                    val remaining = AdSessionManager.remainingFormatted(requireContext())
                    getString(R.string.subtitle_active_tunnel, remaining)
                }
            }
        } else {
            getString(R.string.subtitle_stopped)
        }
    }

    private fun refreshRunningSubtitle() {
        if (_binding == null || !isAdded) return
        val running = vm.isRunning.value
        val localOnly = latestConfig.localOnlyMode
        val tunnelUrl = vm.tunnelUrl.value
        val tunnelReady = vm.tunnelReady.value
        val isConnected = running && (localOnly || (tunnelUrl != null && tunnelReady))
        if (running) {
            updateStatusTexts(true, localOnly, tunnelUrl, tunnelReady)
        }
        updateExtendButtonState(isConnected)
    }

    private fun extendSessionWithAd() {
        val act = activity ?: return
        if (!AdSessionManager.canExtendSession(act)) {
            refreshRunningSubtitle()
            return
        }
        val useDirectLink = AdSessionManager.shouldUseDirectLinkForExtend(act)
        val format = if (useDirectLink) AdSessionManager.FORMAT_DIRECTLINK else AdSessionManager.FORMAT_VIGNETTE
        binding.btnExtendSession.isEnabled = false
        binding.btnExtendSession.text = getString(R.string.btn_loading_ad)

        val resetExtendBtn = {
            if (_binding != null && isAdded) {
                binding.btnExtendSession.isEnabled = true
                binding.btnExtendSession.text = getString(R.string.btn_extend_session)
            }
        }

        MonetagAds.showRequiredAdThenRun(
            activity = act,
            title = getString(R.string.ad_title_extend),
            useDirectLink = useDirectLink,
            continueLabel = getString(R.string.ad_btn_add_time),
            onSuccess = {
                AdSessionManager.extendSession(act, AdSessionManager.BASE_SESSION_DURATION_MS, format)
                (act as? MainActivity)?.proxyService?.rescheduleSessionExpiry()
                resetExtendBtn()
                refreshRunningSubtitle()
                if (isAdded) {
                    val remaining = AdSessionManager.remainingFormatted(requireContext())
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.toast_ad_extend_ok, remaining),
                        Toast.LENGTH_LONG
                    ).show()
                }
            },
            onFailed = {
                resetExtendBtn()
                if (isAdded) {
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.toast_ad_extend_fail),
                        Toast.LENGTH_LONG
                    ).show()
                }
            },
        )
    }

    private fun activateWithAd(svc: ProxyService?) {
        val act = activity ?: return
        if (AdSessionManager.isSessionActive(act)) {
            showActivatedDialogOnNextRunning = true
            startProxyNow(svc)
            return
        }

        val dialogView = layoutInflater.inflate(R.layout.dialog_activate_mediaflow, null)
        val dialog = MaterialAlertDialogBuilder(act)
            .setView(dialogView)
            .create()

        dialogView.findViewById<View>(R.id.card_option_6h).setOnClickListener {
            dialog.dismiss()
            runSingleAdActivation(svc)
        }
        dialogView.findViewById<View>(R.id.card_option_12h).setOnClickListener {
            dialog.dismiss()
            runDoubleAdActivation(svc)
        }
        dialogView.findViewById<View>(R.id.btn_cancel_activate).setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun runSingleAdActivation(svc: ProxyService?) {
        val act = activity ?: return
        binding.btnToggle.isEnabled = false
        binding.btnToggle.text = getString(R.string.btn_loading_ad)

        val resetButton = {
            if (_binding != null && isAdded) {
                binding.btnToggle.isEnabled = true
                if (!vm.isRunning.value) {
                    binding.btnToggle.text = getString(R.string.btn_start)
                }
            }
        }

        val onAdSuccess = {
            AdSessionManager.grantPendingSession(
                act,
                AdSessionManager.BASE_SESSION_DURATION_MS,
                AdSessionManager.FORMAT_VIGNETTE,
            )
            resetButton()
            showActivatedDialogOnNextRunning = true
            startProxyNow(svc)
        }

        val onAdFailed = {
            resetButton()
            if (isAdded) {
                Toast.makeText(
                    requireContext(),
                    getString(R.string.toast_ad_activate_fail),
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        StartIoAds.showIfReadyThenRun(act) { startIoShown ->
            if (startIoShown) {
                onAdSuccess()
            } else {
                MonetagAds.showRequiredAdThenRun(
                    activity = act,
                    title = getString(R.string.ad_title_6h),
                    useDirectLink = false,
                    continueLabel = getString(R.string.ad_btn_activate_6h),
                    onSuccess = onAdSuccess,
                    onFailed = onAdFailed,
                )
            }
        }
    }

    private fun runDoubleAdActivation(svc: ProxyService?) {
        val act = activity ?: return
        binding.btnToggle.isEnabled = false
        binding.btnToggle.text = getString(R.string.btn_loading_ad)

        val resetButton = {
            if (_binding != null && isAdded) {
                binding.btnToggle.isEnabled = true
                if (!vm.isRunning.value) {
                    binding.btnToggle.text = getString(R.string.btn_start)
                }
            }
        }

        MonetagAds.showDoubleAdThenRun(
            activity = act,
            onCompleteBoth = {
                AdSessionManager.grantPendingSession(
                    act,
                    AdSessionManager.MAX_SESSION_DURATION_MS,
                    AdSessionManager.FORMAT_DIRECTLINK,
                )
                resetButton()
                showActivatedDialogOnNextRunning = true
                startProxyNow(svc)
            },
            onCompleteFirstOnly = {
                AdSessionManager.grantPendingSession(
                    act,
                    AdSessionManager.BASE_SESSION_DURATION_MS,
                    AdSessionManager.FORMAT_VIGNETTE,
                )
                resetButton()
                if (isAdded) {
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.toast_ad_first_only),
                        Toast.LENGTH_LONG
                    ).show()
                }
                showActivatedDialogOnNextRunning = true
                startProxyNow(svc)
            },
            onFailed = {
                resetButton()
                if (isAdded) {
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.toast_ad_activate_fail),
                        Toast.LENGTH_LONG
                    ).show()
                }
            },
        )
    }

    private fun startProxyNow(svc: ProxyService?) {
        val intent = Intent(requireContext(), ProxyService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            requireContext().startForegroundService(intent)
        } else {
            requireContext().startService(intent)
        }
        if (svc != null && !svc.proxyManager.isRunning) {
            svc.startProxy()
        }
    }

    private fun requireBatteryExemption(svc: ProxyService?) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.dialog_battery_title))
            .setMessage(getString(R.string.dialog_battery_msg))
            .setCancelable(false)
            .setPositiveButton(getString(R.string.btn_allow)) { _, _ ->
                awaitingBatteryExemptionForSvc = svc
                BatteryOptimization.requestExemption(requireContext())
            }
            .setNegativeButton(getString(R.string.btn_cancel)) { _, _ ->
                Toast.makeText(
                    requireContext(),
                    getString(R.string.toast_battery_cancelled),
                    Toast.LENGTH_LONG
                ).show()
            }
            .show()
    }

    private fun showActivatedDialog(url: String, password: String, localOnly: Boolean) {
        if (!isAdded) return
        val msg = getString(
            if (localOnly) R.string.dialog_activated_msg_local else R.string.dialog_activated_msg_tunnel,
            url,
            password,
        )
        val urlLabel = getString(if (localOnly) R.string.label_local_url else R.string.label_fixed_url)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.dialog_activated_title))
            .setMessage(msg)
            .setPositiveButton(getString(R.string.btn_copy_url)) { _, _ -> copyText(urlLabel, url) }
            .setNeutralButton(getString(R.string.btn_copy_password)) { _, _ -> copyText(getString(R.string.label_password), password) }
            .setNegativeButton(getString(R.string.btn_close), null)
            .show()
    }

    private fun copyText(label: String, text: String) {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(requireContext(), getString(R.string.toast_copied, label), Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        val svc = awaitingBatteryExemptionForSvc ?: return
        awaitingBatteryExemptionForSvc = null
        if (BatteryOptimization.isIgnored(requireContext())) {
            activateWithAd(svc)
        } else {
            Toast.makeText(
                requireContext(),
                getString(R.string.toast_battery_not_disabled),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onDestroyView() {
        try {
            _binding?.bannerWebview?.stopLoading()
            _binding?.bannerWebview?.loadUrl("about:blank")
            _binding?.bannerWebview?.destroy()
        } catch (_: Throwable) {}
        super.onDestroyView()
        _binding = null
    }
}
