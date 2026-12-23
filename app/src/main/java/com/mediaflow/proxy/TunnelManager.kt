package com.mediaflow.proxy

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.regex.Pattern

private const val TAG = "TunnelManager"
private val TRY_CF_PATTERN = Pattern.compile("https://[a-z0-9-]+\\.trycloudflare\\.com", Pattern.CASE_INSENSITIVE)

class TunnelManager(
    private val context: Context,
    private val onLog: (String) -> Unit,
    private val onUrlReady: ((String) -> Unit)? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var process: Process? = null
    private var readJob: Job? = null

    private val _tunnelUrl = MutableStateFlow<String?>(null)
    val tunnelUrlFlow: StateFlow<String?> = _tunnelUrl.asStateFlow()

    val tunnelUrl: String?
        get() = _tunnelUrl.value

    val isRunning: Boolean
        get() = process?.isAlive == true

    @Synchronized
    fun start(port: Int) {
        stop()

        val binary = File(context.applicationInfo.nativeLibraryDir, "libcloudflared.so")
        if (!binary.exists()) {
            val msg = "tunnel: libcloudflared.so no encontrado en ${binary.absolutePath}"
            Log.e(TAG, msg)
            onLog(msg)
            return
        }

        if (!binary.canExecute()) {
            try { binary.setExecutable(true) } catch (_: Exception) {}
        }

        onLog("tunnel: Iniciando túnel público Cloudflare para http://127.0.0.1:$port …")
        try {
            val pb = ProcessBuilder(
                binary.absolutePath,
                "tunnel",
                "--no-autoupdate",
                "--protocol", "http2",
                "--url", "http://127.0.0.1:$port"
            )
            pb.redirectErrorStream(true)
            pb.environment()["HOME"] = context.filesDir.absolutePath
            pb.environment()["TMPDIR"] = context.cacheDir.absolutePath

            val proc = pb.start()
            process = proc

            readJob = scope.launch {
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            val clean = line.trim()
                            if (clean.isEmpty()) continue

                            val m = TRY_CF_PATTERN.matcher(clean)
                            if (m.find()) {
                                val found = m.group(0)
                                if (found != null && _tunnelUrl.value != found) {
                                    _tunnelUrl.value = found
                                    onLog("tunnel: URL pública lista: $found")
                                    onUrlReady?.invoke(found)
                                }
                            } else if (
                                clean.contains("ERR", ignoreCase = true) ||
                                clean.contains("Registered tunnel connection", ignoreCase = true) ||
                                clean.contains("failed", ignoreCase = true)
                            ) {
                                onLog("tunnel: $clean")
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (process != null) {
                        onLog("tunnel: lectura detenida (${t.message})")
                    }
                } finally {
                    val exited = proc === process
                    if (exited) {
                        process = null
                        _tunnelUrl.value = null
                        onLog("tunnel: proceso finalizado")
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start cloudflared: ${t.message}", t)
            onLog("tunnel: error al iniciar (${t.message})")
            process = null
            _tunnelUrl.value = null
        }
    }

    @Synchronized
    fun stop() {
        val proc = process
        process = null
        _tunnelUrl.value = null
        readJob?.cancel()
        readJob = null
        if (proc != null) {
            try { proc.destroy() } catch (_: Exception) {}
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O && proc.isAlive) {
                    proc.destroyForcibly()
                }
            } catch (_: Exception) {}
            onLog("tunnel: detenido")
        }
    }
}
