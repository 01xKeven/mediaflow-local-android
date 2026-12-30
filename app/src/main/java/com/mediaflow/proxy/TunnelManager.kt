package com.mediaflow.proxy

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.regex.Pattern

private const val TAG = "TunnelManager"
private const val PREFS_NAME = "mediaflow_tunnel_prefs"
private const val KEY_TUNNEL_ID = "tunnel_id"
private const val KEY_TUNNEL_SECRET = "tunnel_secret"
private const val WORKER_BASE = "https://mb-addon-test.worker-vidhide.workers.dev"
private val TRY_CF_PATTERN = Pattern.compile("https://(?!api\\.)[a-z0-9-]+\\.trycloudflare\\.com", Pattern.CASE_INSENSITIVE)

class TunnelManager(
    private val context: Context,
    private val onLog: (String) -> Unit,
    private val onUrlReady: ((String) -> Unit)? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val tunnelId: String
    private val tunnelSecret: String
    val aliasUrl: String

    init {
        var id = prefs.getString(KEY_TUNNEL_ID, null)
        var sec = prefs.getString(KEY_TUNNEL_SECRET, null)
        if (id.isNullOrBlank() || sec.isNullOrBlank()) {
            val rnd = SecureRandom()
            val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
            id = buildString { repeat(10) { append(alphabet[rnd.nextInt(alphabet.length)]) } }
            val bytes = ByteArray(16)
            rnd.nextBytes(bytes)
            sec = bytes.joinToString("") { "%02x".format(it) }
            prefs.edit()
                .putString(KEY_TUNNEL_ID, id)
                .putString(KEY_TUNNEL_SECRET, sec)
                .apply()
        }
        tunnelId = id
        tunnelSecret = sec
        aliasUrl = "$WORKER_BASE/t/$tunnelId"
    }

    @Volatile
    private var process: Process? = null
    private var readJob: Job? = null
    private var probeJob: Job? = null

    private val _tunnelUrl = MutableStateFlow<String?>(null)
    val tunnelUrlFlow: StateFlow<String?> = _tunnelUrl.asStateFlow()

    private val _tunnelReady = MutableStateFlow(false)
    val tunnelReadyFlow: StateFlow<Boolean> = _tunnelReady.asStateFlow()

    val tunnelUrl: String?
        get() = _tunnelUrl.value

    val tunnelReady: Boolean
        get() = _tunnelReady.value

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

        val tunnelPort = port + 1
        onLog("tunnel: Iniciando túnel público Cloudflare para http://127.0.0.1:$tunnelPort …")
        try {
            val certFile = ensureCaBundle()
            val pb = ProcessBuilder(
                binary.absolutePath,
                "tunnel",
                "--no-autoupdate",
                "--protocol", "http2",
                "--url", "http://127.0.0.1:$tunnelPort"
            )
            pb.redirectErrorStream(true)
            pb.environment()["HOME"] = context.filesDir.absolutePath
            pb.environment()["TMPDIR"] = context.cacheDir.absolutePath
            if (certFile != null) {
                pb.environment()["SSL_CERT_FILE"] = certFile.absolutePath
                onLog("tunnel: Usando certificados CA: ${certFile.name}")
            } else {
                val apex = File("/apex/com.android.conscrypt/cacerts")
                val sys = File("/system/etc/security/cacerts")
                val dir = when {
                    apex.isDirectory -> apex
                    sys.isDirectory -> sys
                    else -> null
                }
                if (dir != null) pb.environment()["SSL_CERT_DIR"] = dir.absolutePath
            }

            val proc = pb.start()
            process = proc

            readJob = scope.launch {
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        var linesSeen = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            val clean = line.trim()
                            if (clean.isEmpty()) continue
                            linesSeen++

                            val m = TRY_CF_PATTERN.matcher(clean)
                            if (m.find()) {
                                val found = m.group(0)
                                if (found != null && _tunnelUrl.value != found) {
                                    _tunnelReady.value = false
                                    _tunnelUrl.value = found
                                    onLog("tunnel: URL temporal lista: $found (verificando DNS…)")
                                    syncAlias(found)
                                    startReadyProbe(found)
                                }
                            } else if (
                                _tunnelUrl.value == null ||
                                linesSeen <= 40 ||
                                clean.contains("ERR", ignoreCase = true) ||
                                clean.contains("WRN", ignoreCase = true) ||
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
                    val exitCode = try { proc.waitFor() } catch (_: Exception) { -1 }
                    val exited = proc === process
                    if (exited) {
                        process = null
                        _tunnelReady.value = false
                        _tunnelUrl.value = null
                        probeJob?.cancel()
                        probeJob = null
                        onLog("tunnel: proceso finalizado (codigo=$exitCode)")
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start cloudflared: ${t.message}", t)
            onLog("tunnel: error al iniciar (${t.message})")
            process = null
            _tunnelReady.value = false
            _tunnelUrl.value = null
        }
    }

    private fun ensureCaBundle(): File? {
        return try {
            val out = File(context.filesDir, "cacert.pem")
            if (!out.exists() || out.length() < 10_000L) {
                context.assets.open("cacert.pem").use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                }
            }
            if (out.exists() && out.length() >= 10_000L) out else null
        } catch (t: Throwable) {
            onLog("tunnel: no se pudo cargar cacert.pem (${t.message})")
            null
        }
    }

    private fun syncAlias(liveUrl: String) {
        scope.launch {
            val payload = JSONObject()
                .put("id", tunnelId)
                .put("secret", tunnelSecret)
                .put("url", liveUrl)
                .toString()

            for (attempt in 1..3) {
                try {
                    val conn = URL("$WORKER_BASE/_mb/tunnel").openConnection() as HttpURLConnection
                    conn.requestMethod = "POST"
                    conn.connectTimeout = 10_000
                    conn.readTimeout = 10_000
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload) }
                    val code = conn.responseCode
                    conn.disconnect()
                    if (code in 200..299) {
                        onLog("tunnel: URL fija sincronizada: $aliasUrl")
                        return@launch
                    } else {
                        onLog("tunnel: aviso sync HTTP $code (intento $attempt/3)")
                    }
                } catch (t: Throwable) {
                    onLog("tunnel: error sync (${t.message}) intento $attempt/3")
                }
                delay(2000L * attempt)
            }
        }
    }

    private fun startReadyProbe(liveUrl: String) {
        probeJob?.cancel()
        probeJob = scope.launch {
            delay(2_000L)
            var attempt = 0
            while (_tunnelUrl.value == liveUrl && !_tunnelReady.value) {
                attempt++
                val ok = try {
                    val conn = URL("$liveUrl/health").openConnection() as HttpURLConnection
                    conn.requestMethod = "GET"
                    conn.connectTimeout = 5_000
                    conn.readTimeout = 5_000
                    conn.instanceFollowRedirects = true
                    conn.useCaches = false
                    val code = conn.responseCode
                    conn.disconnect()
                    code in 200..299
                } catch (_: Exception) {
                    false
                }
                if (ok && _tunnelUrl.value == liveUrl) {
                    _tunnelReady.value = true
                    onLog("tunnel: DNS listo y /health OK (túnel disponible en intento $attempt)")
                    onUrlReady?.invoke(aliasUrl)
                    return@launch
                }
                if (attempt == 1 || attempt % 6 == 0) {
                    onLog("tunnel: esperando DNS público de Cloudflare (intento $attempt)…")
                }
                delay(5_000L)
            }
        }
    }

    @Synchronized
    fun stop() {
        val proc = process
        process = null
        _tunnelReady.value = false
        _tunnelUrl.value = null
        probeJob?.cancel()
        probeJob = null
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
