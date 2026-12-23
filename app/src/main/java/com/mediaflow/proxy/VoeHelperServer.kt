package com.mediaflow.proxy

import android.util.Base64
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Lightweight local HTTP helper running on (proxyPort + 1) that resolves Voe embeds
 * (including JS redirects + Altcha PBKDF2/SHA-256 anti-bot challenges) directly on the
 * user's phone using their home IP, then 302-redirects Stremio to MediaFlow Proxy Light.
 *
 * Endpoint: GET /voe?d=<embed_url>&api_password=<password>
 */
class VoeHelperServer(private val onLog: (String) -> Unit) {

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var running = false
    @Volatile
    private var proxyPort = 8888
    @Volatile
    private var apiPassword = "mediaflow"

    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "voe-helper").apply { isDaemon = true }
    }

    private data class CacheEntry(val redirectUrl: String, val expiresAt: Long)
    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val locks = ConcurrentHashMap<String, Any>()

    fun start(proxyPort: Int, apiPassword: String) {
        stop()
        this.proxyPort = proxyPort
        this.apiPassword = apiPassword.ifEmpty { "mediaflow" }
        val helperPort = proxyPort + 1
        try {
            val ss = ServerSocket(helperPort)
            serverSocket = ss
            running = true
            onLog("INFO voe_helper: Resolvedor Voe+Altcha activo en 0.0.0.0:$helperPort")
            executor.submit {
                while (running && !ss.isClosed) {
                    try {
                        val client = ss.accept()
                        executor.submit { handleClient(client) }
                    } catch (_: Exception) {
                        if (!running) break
                    }
                }
            }
        } catch (e: Exception) {
            onLog("ERROR voe_helper: No se pudo iniciar en puerto $helperPort: ${e.message}")
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        cache.clear()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 25_000
            try {
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                var hostHeader = "127.0.0.1:${proxyPort + 1}"
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Host:", ignoreCase = true)) {
                        hostHeader = line.substring(5).trim()
                    }
                }

                val parts = requestLine.split(" ")
                if (parts.size < 2) {
                    sendText(s, 400, "Bad Request", "Bad request")
                    return
                }
                val rawTarget = parts[1]
                val qIdx = rawTarget.indexOf('?')
                val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
                val query = if (qIdx >= 0) parseQuery(rawTarget.substring(qIdx + 1)) else emptyMap()

                if (path == "/health") {
                    sendText(s, 200, "OK", "ok")
                    return
                }
                if (path != "/voe") {
                    sendText(s, 404, "Not Found", "Not found")
                    return
                }

                val pw = query["api_password"] ?: ""
                if (pw != apiPassword) {
                    sendText(s, 401, "Unauthorized", "Invalid api_password")
                    return
                }

                val embedUrl = (query["d"] ?: query["url"] ?: "").trim()
                if (!embedUrl.startsWith("http://", true) && !embedUrl.startsWith("https://", true)) {
                    sendText(s, 400, "Bad Request", "Missing d param")
                    return
                }

                val reqHost = extractHostOnly(hostHeader)
                val redirectUrl = resolveCached(embedUrl, reqHost)
                if (redirectUrl != null) {
                    onLog("INFO voe_helper: OK -> redirigiendo a MediaFlow ($embedUrl)")
                    sendRedirect(s, redirectUrl)
                } else {
                    onLog("ERROR voe_helper: No se pudo extraer Voe ($embedUrl)")
                    sendText(s, 502, "Bad Gateway", "VOE resolution failed")
                }
            } catch (e: Exception) {
                try { sendText(s, 502, "Bad Gateway", "Error: ${e.message}") } catch (_: Exception) {}
            }
        }
    }

    private fun resolveCached(embedUrl: String, reqHost: String): String? {
        val cacheKey = "$reqHost|$embedUrl"
        val now = System.currentTimeMillis()
        cache[cacheKey]?.let { if (it.expiresAt > now) return it.redirectUrl }

        val lock = locks.computeIfAbsent(cacheKey) { Any() }
        synchronized(lock) {
            cache[cacheKey]?.let { if (it.expiresAt > System.currentTimeMillis()) return it.redirectUrl }
            val resolved = resolveVoe(embedUrl) ?: return null
            val isHls = resolved.url.contains(".m3u8", ignoreCase = true) ||
                resolved.url.contains("/hls", ignoreCase = true) ||
                resolved.url.contains("/master.txt", ignoreCase = true)
            val endpoint = if (isHls) "/proxy/hls/manifest.m3u8" else "/proxy/stream"
            val redirect = buildString {
                append("http://").append(reqHost).append(':').append(proxyPort).append(endpoint)
                append("?d=").append(enc(resolved.url))
                append("&api_password=").append(enc(apiPassword))
                append("&h_User-Agent=").append(enc(USER_AGENT))
                append("&h_Referer=").append(enc(resolved.referer))
            }
            cache[cacheKey] = CacheEntry(redirect, System.currentTimeMillis() + 5 * 60_000L)
            return redirect
        }
    }

    private data class ResolvedVoe(val url: String, val referer: String)

    private fun resolveVoe(initialUrl: String): ResolvedVoe? {
        val cookies = LinkedHashMap<String, String>()
        var url = initialUrl
        val firstRef = "https://voe.sx/"

        var resp = httpRequest(url, cookies, firstRef) ?: return null
        var html = resp.body

        // Follow up to 5 JS redirects (window.location.href = '...')
        for (i in 0 until 5) {
            val m = JS_REDIRECT_RE.find(html) ?: break
            if (m.value.contains("currentUrl.toString")) break
            val next = resolveRelative(url, m.groupValues[1]) ?: break
            if (next == url) break
            url = next
            resp = httpRequest(url, cookies, firstRef) ?: return null
            html = resp.body
        }

        // Solve Altcha anti-bot challenge if present
        if (html.contains("altcha-widget")) {
            onLog("INFO voe_helper: Resolviendo Altcha en el teléfono ($url)…")
            val chMatch = ALTCHA_CHALLENGE_RE.find(html) ?: return null
            val chUrl = resolveRelative(url, chMatch.groupValues[1]) ?: return null
            val chResp = httpRequest(chUrl, cookies, url, accept = "application/json") ?: return null
            if (chResp.status != 200) return null
            val challenge = try { JSONObject(chResp.body) } catch (_: Exception) { return null }
            val payload = solveAltcha(challenge)
            if (payload.isEmpty()) {
                onLog("ERROR voe_helper: Altcha sin solución dentro del tiempo límite")
                return null
            }

            val formParams = LinkedHashMap<String, String>()
            for (im in HIDDEN_INPUT_RE.findAll(html)) {
                val tag = im.value
                val name = ATTR_NAME_RE.find(tag)?.groupValues?.get(1) ?: ""
                val value = ATTR_VALUE_RE.find(tag)?.groupValues?.get(1) ?: ""
                if (name.isNotEmpty()) formParams[name] = decodeHtml(value)
            }
            val csrf = CSRF_RE.find(html)?.groupValues?.get(1) ?: formParams["_token"] ?: ""
            if (csrf.isNotEmpty() && !formParams.containsKey("_token")) {
                formParams["_token"] = csrf
            }
            formParams["altcha"] = payload

            val actionRaw = FORM_ACTION_RE.find(html)?.groupValues?.get(1) ?: url
            val actionUrl = resolveRelative(url, actionRaw) ?: url
            val origin = try {
                val u = URI(actionUrl)
                "${u.scheme}://${u.authority}"
            } catch (_: Exception) { "" }

            val postBody = formParams.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
            val pr = httpRequest(
                actionUrl,
                cookies,
                url,
                method = "POST",
                postBody = postBody,
                origin = origin,
                csrf = csrf,
            ) ?: return null
            if (pr.status >= 400) return null
            html = pr.body
            if (html.contains("altcha-widget")) return null
        }

        // Extract obfuscated payload + decoder script
        var pick = ""
        val pm = VOE_PAYLOAD_RE.find(html)
        if (pm != null) {
            val encodedPayload = pm.groupValues[1]
            val scriptUrl = resolveRelative(url, pm.groupValues[2])
            if (scriptUrl != null) {
                val sr = httpRequest(scriptUrl, cookies, url, accept = "application/javascript,*/*")
                if (sr != null && sr.status < 400) {
                    val luts = VOE_LUTS_RE.find(sr.body)?.groupValues?.get(1)
                    if (luts != null) {
                        val data = try { voeDecode(encodedPayload, luts) } catch (_: Exception) { null }
                        if (data != null) {
                            for (k in listOf("source", "direct_access_url", "file", "hls", "mp4")) {
                                val v = data.optString(k, "")
                                if (v.startsWith("http://", true) || v.startsWith("https://", true)) {
                                    pick = v
                                    if (k == "source") break
                                }
                            }
                        }
                    }
                }
            }
        }

        // Fallback: direct .m3u8/.mp4 URL in HTML
        if (pick.isEmpty()) {
            val um = DIRECT_MEDIA_RE.find(html)
            if (um != null) {
                pick = um.groupValues[1]
                    .replace("\\/", "/")
                    .replace("\\u0026", "&")
                    .replace("&amp;", "&")
            }
        }

        if (pick.isEmpty()) return null
        return ResolvedVoe(pick, url)
    }

    private fun voeDecode(ct: String, luts: String): JSONObject {
        val items = luts.drop(2).dropLast(2).split("','")
        val rot = StringBuilder(ct.length)
        for (ch in ct) {
            val x = ch.code
            val r = when {
                x in 65..90 -> (x - 52) % 26 + 65
                x in 97..122 -> (x - 84) % 26 + 97
                else -> x
            }
            rot.append(r.toChar())
        }
        var txt = rot.toString()
        for (l in items) {
            if (l.isNotEmpty()) txt = txt.replace(l, "")
        }
        val clean = txt.replace(Regex("[^A-Za-z0-9+/=]"), "")
        val bin = Base64.decode(clean, Base64.DEFAULT)
        val shifted = CharArray(bin.size) { i -> ((bin[i].toInt() and 0xFF) - 3 and 0xFF).toChar() }
        val rev = String(shifted).reversed()
        val finalClean = rev.replace(Regex("[^A-Za-z0-9+/=]"), "")
        val jsonBytes = Base64.decode(finalClean, Base64.DEFAULT)
        return JSONObject(String(jsonBytes, StandardCharsets.UTF_8))
    }

    private fun solveAltcha(challenge: JSONObject): String {
        val params = challenge.optJSONObject("parameters") ?: challenge
        val alg = params.optString("algorithm", "SHA-256").uppercase()
        val hashName = when {
            alg.contains("512") -> "HmacSHA512"
            alg.contains("384") -> "HmacSHA384"
            else -> "HmacSHA256"
        }
        val digestName = when {
            alg.contains("512") -> "SHA-512"
            alg.contains("384") -> "SHA-384"
            else -> "SHA-256"
        }
        val t0 = System.currentTimeMillis()
        val deadline = 14_000L
        val maxTries = 5000

        if (alg.startsWith("PBKDF2")) {
            val nonceHex = params.optString("nonce", "").ifEmpty { params.optString("salt", "") }
            val saltHex = params.optString("salt", "")
            val cost = params.optInt("cost", 10_000)
            val keyLen = params.optInt(
                "keyLength",
                when {
                    alg.contains("512") -> 64
                    alg.contains("384") -> 48
                    else -> 32
                }
            )
            val prefix = hexToBytes(params.optString("keyPrefix", ""))
            val nonce = hexToBytes(nonceHex)
            val salt = hexToBytes(saltHex)

            for (counter in 0 until maxTries) {
                if (System.currentTimeMillis() - t0 > deadline) break
                val pw = ByteArray(nonce.size + 4)
                System.arraycopy(nonce, 0, pw, 0, nonce.size)
                ByteBuffer.wrap(pw, nonce.size, 4).putInt(counter)
                val dk = pbkdf2(hashName, pw, salt, cost, keyLen)
                if (startsWith(dk, prefix)) {
                    val elapsed = ((System.currentTimeMillis() - t0) * 10.0) / 10.0
                    val sol = JSONObject().apply {
                        put("counter", counter)
                        put("derivedKey", bytesToHex(dk))
                        put("time", elapsed)
                    }
                    return buildPayloadB64(challenge, params, sol)
                }
            }
            return ""
        }

        if (params.has("challenge") && params.has("salt") && alg == "SHA-256") {
            val salt = params.optString("salt", "")
            val target = params.optString("challenge", "").lowercase()
            val maxN = minOf(params.optInt("maxnumber", maxTries), 200_000)
            val md = MessageDigest.getInstance(digestName)
            for (c in 0 until maxN) {
                if (System.currentTimeMillis() - t0 > deadline) break
                md.reset()
                val h = bytesToHex(md.digest((salt + c).toByteArray(StandardCharsets.UTF_8)))
                if (h == target) {
                    val elapsed = ((System.currentTimeMillis() - t0) * 10.0) / 10.0
                    val sol = JSONObject().apply {
                        put("counter", c)
                        put("hash", h)
                        put("time", elapsed)
                    }
                    return buildPayloadB64(challenge, params, sol)
                }
            }
            return ""
        }

        // Fallback prefix-hash mode
        val nonce = hexToBytes(params.optString("nonce", "").ifEmpty { params.optString("salt", "") })
        val prefix = hexToBytes(params.optString("keyPrefix", ""))
        val md = MessageDigest.getInstance(digestName)
        for (c in 0 until maxTries) {
            if (System.currentTimeMillis() - t0 > deadline) break
            val pw = ByteArray(nonce.size + 4)
            System.arraycopy(nonce, 0, pw, 0, nonce.size)
            ByteBuffer.wrap(pw, nonce.size, 4).putInt(c)
            md.reset()
            val h = md.digest(pw)
            if (startsWith(h, prefix)) {
                val elapsed = ((System.currentTimeMillis() - t0) * 10.0) / 10.0
                val sol = JSONObject().apply {
                    put("counter", c)
                    put("derivedKey", bytesToHex(h))
                    put("time", elapsed)
                }
                return buildPayloadB64(challenge, params, sol)
            }
        }
        return ""
    }

    private fun pbkdf2(hmacAlg: String, password: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray {
        val mac = Mac.getInstance(hmacAlg)
        mac.init(SecretKeySpec(password, hmacAlg))
        val hLen = mac.macLength
        val blocks = (dkLen + hLen - 1) / hLen
        val out = ByteArray(dkLen)
        var offset = 0
        for (b in 1..blocks) {
            val blockIdx = byteArrayOf(
                ((b ushr 24) and 0xFF).toByte(),
                ((b ushr 16) and 0xFF).toByte(),
                ((b ushr 8) and 0xFF).toByte(),
                (b and 0xFF).toByte()
            )
            mac.reset()
            mac.update(salt)
            mac.update(blockIdx)
            var u = mac.doFinal()
            val t = u.clone()
            for (i in 1 until iterations) {
                mac.reset()
                u = mac.doFinal(u)
                for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
            }
            val copy = minOf(hLen, dkLen - offset)
            System.arraycopy(t, 0, out, offset, copy)
            offset += copy
        }
        return out
    }

    private fun buildPayloadB64(challenge: JSONObject, params: JSONObject, solution: JSONObject): String {
        val chObj = JSONObject().apply {
            put("parameters", params)
            if (challenge.has("signature")) put("signature", challenge.opt("signature"))
        }
        val obj = JSONObject().apply {
            put("challenge", chObj)
            put("solution", solution)
        }
        return Base64.encodeToString(obj.toString().toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
    }

    private data class HttpResp(val status: Int, val body: String)

    private fun httpRequest(
        urlStr: String,
        cookies: MutableMap<String, String>,
        referer: String,
        method: String = "GET",
        postBody: String? = null,
        accept: String = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        origin: String = "",
        csrf: String = "",
    ): HttpResp? {
        var current = urlStr
        for (hop in 0 until 6) {
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10_000
            conn.readTimeout = 12_000
            conn.requestMethod = method
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept", accept)
            conn.setRequestProperty("Accept-Language", "es-ES,es;q=0.9")
            if (referer.isNotEmpty()) conn.setRequestProperty("Referer", referer)
            if (origin.isNotEmpty()) conn.setRequestProperty("Origin", origin)
            if (csrf.isNotEmpty()) conn.setRequestProperty("X-CSRF-TOKEN", csrf)
            if (cookies.isNotEmpty()) {
                conn.setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            }
            if (method == "POST" && postBody != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                conn.outputStream.use { it.write(postBody.toByteArray(StandardCharsets.UTF_8)) }
            }

            val status = conn.responseCode
            conn.headerFields?.get("Set-Cookie")?.forEach { sc ->
                val kv = sc.substringBefore(';')
                val eq = kv.indexOf('=')
                if (eq > 0) cookies[kv.substring(0, eq).trim()] = kv.substring(eq + 1).trim()
            }

            if (status in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrEmpty()) return HttpResp(status, "")
                current = resolveRelative(current, loc) ?: return HttpResp(status, "")
                if (status == 303 || (method == "POST" && (status == 301 || status == 302))) {
                    return httpRequest(current, cookies, referer, "GET", null, accept)
                }
                continue
            }

            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: ""
            conn.disconnect()
            return HttpResp(status, body)
        }
        return null
    }

    private fun sendRedirect(socket: Socket, location: String) {
        val out = socket.getOutputStream()
        val resp = "HTTP/1.1 302 Found\r\n" +
            "Location: $location\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n" +
            "Content-Length: 0\r\n\r\n"
        out.write(resp.toByteArray(StandardCharsets.UTF_8))
        out.flush()
    }

    private fun sendText(socket: Socket, code: Int, reason: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val out = socket.getOutputStream()
        val resp = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Connection: close\r\n" +
            "Content-Length: ${bytes.size}\r\n\r\n"
        out.write(resp.toByteArray(StandardCharsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun parseQuery(qs: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (pair in qs.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                out[k] = v
            }
        }
        return out
    }

    private fun extractHostOnly(hostHeader: String): String {
        val h = hostHeader.trim()
        if (h.startsWith("[")) return h.substringBefore("]") + "]"
        return h.substringBefore(":")
    }

    private fun resolveRelative(base: String, rel: String): String? = try {
        URI(base).resolve(rel).toString()
    } catch (_: Exception) {
        if (rel.startsWith("http://", true) || rel.startsWith("https://", true)) rel else null
    }

    private fun decodeHtml(s: String): String = s
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#039;", "'")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim().lowercase()
        if (clean.isEmpty()) return ByteArray(0)
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean {
        if (prefix.isEmpty()) return true
        if (bytes.size < prefix.size) return false
        for (i in prefix.indices) if (bytes[i] != prefix[i]) return false
        return true
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private val JS_REDIRECT_RE = Regex("""window\.location\.href\s*=\s*'([^']+)'""")
        private val ALTCHA_CHALLENGE_RE = Regex("""altcha-widget[^>]*challenge="([^"]+)"""")
        private val HIDDEN_INPUT_RE = Regex("""<input[^>]*type=["']hidden["'][^>]*>""", RegexOption.IGNORE_CASE)
        private val ATTR_NAME_RE = Regex("""name=["']([^"']+)["']""")
        private val ATTR_VALUE_RE = Regex("""value=["']([^"']*)["']""")
        private val CSRF_RE = Regex("""name=["']_token["']\s+value=["']([^"']+)["']""")
        private val FORM_ACTION_RE = Regex("""<form[^>]*action=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val VOE_PAYLOAD_RE = Regex("""json">\["([^"]+)"]</script>.*?<script\s*src="([^"]+)"""", RegexOption.DOT_MATCHES_ALL)
        private val VOE_LUTS_RE = Regex("""(\[(?:'\W{2}'[,\]]){1,9})""")
        private val DIRECT_MEDIA_RE = Regex("""["'](https?://[^"']+\.(?:m3u8|mp4)[^"']*)["']""", RegexOption.IGNORE_CASE)
    }
}
