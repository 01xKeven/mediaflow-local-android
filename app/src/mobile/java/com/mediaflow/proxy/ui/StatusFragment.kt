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
                combine(vm.isRunning, vm.config, vm.tunnelUrl) { running, cfg, tunnelUrl ->
                    Triple(running, cfg, tunnelUrl)
                }.collect { (running, cfg, tunnelUrl) ->
                    val password = cfg.apiPassword.ifEmpty { "mediaflow" }

                    binding.btnToggle.text = if (running) "Detener MediaFlow" else "Activar MediaFlow"
                    binding.statusDot.background?.mutate()?.setTint(
                        if (running) Color.parseColor("#4CAF50") else Color.parseColor("#F44336")
                    )

                    binding.tvStatus.text = if (running) {
                        if (tunnelUrl != null) "Activo con túnel público" else "Activo (conectando túnel…)"
                    } else {
                        "Detenido"
                    }
                    binding.tvSubtitle.text = if (running) {
                        val remaining = AdSessionManager.remainingFormatted(requireContext())
                        if (tunnelUrl != null) {
                            "Sesión activa: $remaining restantes · Funciona con Voe, Byse y todos los servidores."
                        } else {
                            "Sesión activa: $remaining restantes · Preparando URL pública de Cloudflare…"
                        }
                    } else {
                        "Pulsa el botón para ver un anuncio y activar MediaFlow por 12 horas."
                    }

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

                    if (running && tunnelUrl != null && showActivatedDialogOnNextRunning) {
                        showActivatedDialogOnNextRunning = false
                        showActivatedDialog(fixedUrl ?: tunnelUrl, password)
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

    private fun activateWithAd(svc: ProxyService?) {
        val act = activity ?: return
        if (AdSessionManager.isSessionActive(act)) {
            showActivatedDialogOnNextRunning = true
            startProxyNow(svc)
            return
        }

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
            AdSessionManager.grantSession(act)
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
                    title = "Activar sesión de 12 h",
                    onSuccess = onAdSuccess,
                    onFailed = onAdFailed,
                )
            }
        }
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
