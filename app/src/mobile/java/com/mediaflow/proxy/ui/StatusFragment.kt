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

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Continue regardless of choice so the proxy still starts.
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

        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(vm.isRunning, vm.config, vm.tunnelUrl, vm.tunnelReady) { running, cfg, tunnelUrl, tunnelReady ->
                    StatusUiState(running, cfg, tunnelUrl, tunnelReady)
                }.collect { (running, cfg, tunnelUrl, tunnelReady) ->
                    val password = cfg.apiPassword.ifEmpty { "mediaflow" }

                    binding.btnToggle.text = if (running) "Detener MediaFlow" else "Activar MediaFlow"
                    binding.btnRetryTunnel.visibility =
                        if (running && tunnelUrl != null && !tunnelReady) View.VISIBLE else View.GONE
                    binding.btnRetryTunnel.setOnClickListener {
                        val svc = (activity as? MainActivity)?.proxyService ?: return@setOnClickListener
                        binding.btnRetryTunnel.isEnabled = false
                        vm.setTunnelReady(false)
                        Toast.makeText(requireContext(), "Solicitando nuevo túnel…", Toast.LENGTH_SHORT).show()
                        svc.tunnelManager.start(cfg.port)
                        binding.btnRetryTunnel.postDelayed({
                            if (_binding != null) binding.btnRetryTunnel.isEnabled = true
                        }, 3_000L)
                    }

                    updateStatusTexts(running, tunnelUrl, tunnelReady)

                    updateExtendButtonState(running)

                    val fixedUrl = (activity as? MainActivity)?.proxyService?.tunnelManager?.aliasUrl
                    binding.cardConnection.visibility = if (running) View.VISIBLE else View.GONE
                    binding.tvTunnelUrl.text = fixedUrl ?: (tunnelUrl ?: "Generando túnel público…")
                    binding.btnCopyTunnel.isEnabled = !fixedUrl.isNullOrBlank()
                    binding.btnCopyTunnel.setOnClickListener {
                        if (!fixedUrl.isNullOrBlank()) copyText("URL fija de MediaFlow", fixedUrl)
                    }

                    binding.tvProxyPassword.text = password

                    binding.btnOpenBrowser.isEnabled = running
                    binding.btnOpenBrowser.setOnClickListener {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:${cfg.port}")))
                    }

                    binding.btnCopyPassword.setOnClickListener {
                        copyText("Contraseña de MediaFlow", password)
                    }

                    if (running && tunnelUrl != null && tunnelReady && showActivatedDialogOnNextRunning) {
                        showActivatedDialogOnNextRunning = false
                        showActivatedDialog(fixedUrl ?: tunnelUrl, password)
                    }
                }
            }
        }

        // Periodic UI refresh so remaining time and "+6 h" button stay accurate.
        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    delay(60_000L)
                    if (_binding != null && vm.isRunning.value) {
                        updateStatusTexts(true, vm.tunnelUrl.value, vm.tunnelReady.value)
                        updateExtendButtonState(true)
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
                Toast.makeText(requireContext(), "No hay registro para exportar", Toast.LENGTH_SHORT).show()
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
            startActivity(Intent.createChooser(send, "Exportar registro"))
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

    private fun updateExtendButtonState(running: Boolean) {
        if (_binding == null) return
        val canExtend = running && AdSessionManager.canExtendSession(requireContext())
        binding.btnExtendSession.visibility = if (canExtend) View.VISIBLE else View.GONE
    }

    private data class StatusUiState(
        val running: Boolean,
        val config: com.mediaflow.proxy.ProxyConfig,
        val tunnelUrl: String?,
        val tunnelReady: Boolean,
    )

    private fun updateStatusTexts(running: Boolean, tunnelUrl: String?, tunnelReady: Boolean) {
        if (_binding == null || !isAdded) return
        val dotColor = when {
            !running -> "#F44336"
            tunnelUrl != null && tunnelReady -> "#4CAF50"
            else -> "#F9A825"
        }
        binding.statusDot.background?.mutate()?.setTint(Color.parseColor(dotColor))

        binding.tvStatus.text = when {
            !running -> "Detenido"
            tunnelUrl == null -> "Activo (iniciando túnel…)"
            !tunnelReady -> "Conectando DNS…"
            else -> "Activo con túnel público"
        }
        binding.tvSubtitle.text = if (running) {
            val remaining = AdSessionManager.remainingFormatted(requireContext())
            when {
                tunnelUrl == null ->
                    "Sesión activa: $remaining restantes · Conectando al servicio público de túnel."
                !tunnelReady ->
                    "Sesión activa: $remaining restantes · Al ser un servicio público, puede tardar varios minutos en estar disponible. No cierres la app."
                else ->
                    "Sesión activa: $remaining restantes · Reproducción directa lista en tu celular, TV o PC."
            }
        } else {
            "Elige 1 anuncio (6 h) o 2 anuncios (12 h) para activar MediaFlow."
        }
    }

    private fun refreshRunningSubtitle() {
        if (_binding == null || !isAdded) return
        val running = vm.isRunning.value
        if (running) {
            updateStatusTexts(true, vm.tunnelUrl.value, vm.tunnelReady.value)
        }
        updateExtendButtonState(running)
    }

    private fun extendSessionWithAd() {
        val act = activity ?: return
        if (!AdSessionManager.canExtendSession(act)) {
            updateExtendButtonState(vm.isRunning.value)
            return
        }
        val useDirectLink = AdSessionManager.shouldUseDirectLinkForExtend(act)
        val format = if (useDirectLink) AdSessionManager.FORMAT_DIRECTLINK else AdSessionManager.FORMAT_VIGNETTE
        binding.btnExtendSession.isEnabled = false
        binding.btnExtendSession.text = "Cargando anuncio…"

        val resetExtendBtn = {
            if (_binding != null) {
                binding.btnExtendSession.isEnabled = true
                binding.btnExtendSession.text = "+6 h viendo un anuncio (máx. 12 h)"
            }
        }

        MonetagAds.showRequiredAdThenRun(
            activity = act,
            title = "Sumar +6 h (máx. 12 h)",
            useDirectLink = useDirectLink,
            continueLabel = "✓ Sumar tiempo",
            onSuccess = {
                AdSessionManager.extendSession(act, AdSessionManager.BASE_SESSION_DURATION_MS, format)
                resetExtendBtn()
                refreshRunningSubtitle()
                if (isAdded) {
                    val remaining = AdSessionManager.remainingFormatted(requireContext())
                    Toast.makeText(
                        requireContext(),
                        "¡Tiempo sumado! Sesión activa: $remaining restantes.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            },
            onFailed = {
                resetExtendBtn()
                if (isAdded) {
                    Toast.makeText(
                        requireContext(),
                        "No se sumó tiempo: completa el anuncio (desactiva bloqueadores/DNS si los usas).",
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
        binding.btnToggle.text = "Cargando anuncio…"

        val resetButton = {
            if (_binding != null) {
                binding.btnToggle.isEnabled = true
                if (!vm.isRunning.value) {
                    binding.btnToggle.text = "Activar MediaFlow"
                }
            }
        }

        val onAdSuccess = {
            AdSessionManager.grantSession(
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
                    "No se activó: completa el anuncio (desactiva bloqueadores/DNS si los usas).",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        // Use Start.io immediately only if already preloaded (0ms wait when no fill).
        StartIoAds.showIfReadyThenRun(act) { startIoShown ->
            if (startIoShown) {
                onAdSuccess()
            } else {
                MonetagAds.showRequiredAdThenRun(
                    activity = act,
                    title = "Activar sesión de 6 h",
                    useDirectLink = false,
                    continueLabel = "✓ Activar 6 horas",
                    onSuccess = onAdSuccess,
                    onFailed = onAdFailed,
                )
            }
        }
    }

    private fun runDoubleAdActivation(svc: ProxyService?) {
        val act = activity ?: return
        binding.btnToggle.isEnabled = false
        binding.btnToggle.text = "Cargando anuncio…"

        val resetButton = {
            if (_binding != null) {
                binding.btnToggle.isEnabled = true
                if (!vm.isRunning.value) {
                    binding.btnToggle.text = "Activar MediaFlow"
                }
            }
        }

        MonetagAds.showDoubleAdThenRun(
            activity = act,
            onCompleteBoth = {
                AdSessionManager.grantSession(
                    act,
                    AdSessionManager.MAX_SESSION_DURATION_MS,
                    AdSessionManager.FORMAT_DIRECTLINK,
                )
                resetButton()
                showActivatedDialogOnNextRunning = true
                startProxyNow(svc)
            },
            onCompleteFirstOnly = {
                // Keep the 6 hours earned from the first completed ad so users aren't penalized.
                AdSessionManager.grantSession(
                    act,
                    AdSessionManager.BASE_SESSION_DURATION_MS,
                    AdSessionManager.FORMAT_VIGNETTE,
                )
                resetButton()
                if (isAdded) {
                    Toast.makeText(
                        requireContext(),
                        "Completaste el 1er anuncio: MediaFlow activado por 6 horas.",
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
                        "No se activó: completa el anuncio (desactiva bloqueadores/DNS si los usas).",
                        Toast.LENGTH_LONG
                    ).show()
                }
            },
        )
    }

    private fun startProxyNow(svc: ProxyService?) {
        // Always promote ProxyService to a started foreground service so Android
        // keeps it alive after the user swipes the app away from Recent Apps.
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
            .setTitle("Permiso necesario")
            .setMessage(
                "Para que Android no cierre MediaFlow en segundo plano, " +
                    "pulsa 'Permitir' y desactiva el ahorro de batería para esta app.\n\n" +
                    "Así tus videos no se cortarán al cambiar a Stremio."
            )
            .setCancelable(false)
            .setPositiveButton("Permitir") { _, _ ->
                awaitingBatteryExemptionForSvc = svc
                BatteryOptimization.requestExemption(requireContext())
            }
            .setNegativeButton("Cancelar") { _, _ ->
                Toast.makeText(
                    requireContext(),
                    "No se activó: se necesita quitar el ahorro de batería.",
                    Toast.LENGTH_LONG
                ).show()
            }
            .show()
    }

    private fun showActivatedDialog(tunnelUrl: String, password: String) {
        if (!isAdded) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("¡MediaFlow está activo!")
            .setMessage(
                "Mantén el celular conectado a internet para que funcione en tu celular, TV o PC.\n\n" +
                    "URL fija para Stremio (nunca cambia):\n$tunnelUrl\n\n" +
                    "Contraseña:\n$password"
            )
            .setPositiveButton("Copiar URL") { _, _ -> copyText("URL fija de MediaFlow", tunnelUrl) }
            .setNeutralButton("Copiar clave") { _, _ -> copyText("Contraseña de MediaFlow", password) }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun copyText(label: String, text: String) {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(requireContext(), "$label copiada", Toast.LENGTH_SHORT).show()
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
                "No se quitó el ahorro de batería — MediaFlow no se activó.",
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
