package com.universalpos.pos

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight multi-phone sync engine (zero external dependencies):
 * - Host mode: embeds an HTTP/1.1 ServerSocket on port 8080 (`GET /ping`, `POST /sync`)
 *   so other staff phones on the same Wi-Fi network can sync directly with no internet.
 * - Client mode: HTTP/HTTPS POST `/sync` to either a host phone's LAN URL (e.g.
 *   `http://192.168.1.12:8080`) or a public HTTPS relay URL (for mobile data sync).
 */
class SyncManager(
    private val onSyncRequest: (remoteJson: String) -> String
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newFixedThreadPool(8)

    fun isHosting(): Boolean = running.get()

    fun startHost(port: Int): Result<String> {
        stopHost()
        return try {
            val safePort = port.coerceIn(1025, 65535)
            val ss = ServerSocket(safePort)
            ss.reuseAddress = true
            serverSocket = ss
            running.set(true)

            executor.execute {
                while (running.get()) {
                    try {
                        val client = ss.accept()
                        executor.execute { handleClient(client) }
                    } catch (_: Exception) {
                        if (!running.get()) break
                    }
                }
            }

            val ip = getLocalWifiIp() ?: "127.0.0.1"
            Result.success("http://$ip:$safePort")
        } catch (e: Exception) {
            running.set(false)
            Result.failure(e)
        }
    }

    fun stopHost() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 12_000
                val inp = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()

                // Read HTTP headers byte-by-byte until \r\n\r\n
                val headerBuf = ByteArrayOutputStream(512)
                var state = 0
                while (true) {
                    val ch = inp.read()
                    if (ch == -1) return
                    headerBuf.write(ch)
                    state = when {
                        state == 0 && ch == '\r'.code -> 1
                        state == 1 && ch == '\n'.code -> 2
                        state == 2 && ch == '\r'.code -> 3
                        state == 3 && ch == '\n'.code -> 4
                        ch == '\r'.code -> 1
                        else -> 0
                    }
                    if (state == 4) break
                    if (headerBuf.size() > 16_384) return
                }

                val headerText = headerBuf.toString(Charsets.UTF_8.name())
                val lines = headerText.split("\r\n")
                val requestLine = lines.firstOrNull()?.split(" ") ?: return
                val method = requestLine.getOrNull(0)?.uppercase() ?: return
                val path = requestLine.getOrNull(1)?.substringBefore("?") ?: "/"

                var contentLength = 0L
                for (ln in lines.drop(1)) {
                    val idx = ln.indexOf(':')
                    if (idx > 0) {
                        val key = ln.substring(0, idx).trim().lowercase()
                        val value = ln.substring(idx + 1).trim()
                        if (key == "content-length") {
                            contentLength = value.toLongOrNull() ?: 0L
                        }
                    }
                }

                val maxBody = 4_000_000L
                val (statusCode, statusText, responseBody) = when {
                    path.contains("..") || path.contains('\\') || path.contains('\u0000') ->
                        Triple(400, "Bad Request", """{"error":"Invalid path"}""")
                    method == "GET" && path == "/ping" ->
                        Triple(200, "OK", """{"ok":true,"app":"UniversalRestaurantPOS","version":"2.5.0"}""")
                    method == "POST" && path == "/sync" -> {
                        if (contentLength < 0 || contentLength > maxBody) {
                            Triple(413, "Payload Too Large", """{"error":"Sync payload too large"}""")
                        } else {
                            val bodyLen = contentLength.toInt()
                            val bodyBytes = ByteArray(bodyLen)
                            var readTotal = 0
                            while (readTotal < bodyLen) {
                                val n = inp.read(bodyBytes, readTotal, bodyLen - readTotal)
                                if (n <= 0) break
                                readTotal += n
                            }
                            val payload = String(bodyBytes, 0, readTotal, Charsets.UTF_8)
                            val merged = onSyncRequest(payload)
                            Triple(200, "OK", merged)
                        }
                    }
                    else -> Triple(404, "Not Found", """{"error":"Not found"}""")
                }

                val respBytes = responseBody.toByteArray(Charsets.UTF_8)
                val headers = buildString {
                    append("HTTP/1.1 $statusCode $statusText\r\n")
                    append("Content-Type: application/json; charset=utf-8\r\n")
                    append("Content-Length: ${respBytes.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }.toByteArray(Charsets.US_ASCII)

                out.write(headers)
                out.write(respBytes)
                out.flush()
            } catch (_: Exception) {
                // Ignore dropped client sockets
            }
        }
    }

    suspend fun fetchStaffOtpRequired(remoteUrl: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val base = normalizeUrl(remoteUrl) ?: return@withContext false
            val conn = (URL("$base/api/auth/status").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3500
                readTimeout = 4000
            }
            try {
                if (conn.responseCode !in 200..299) return@withContext false
                val txt = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                org.json.JSONObject(txt).optBoolean("staffOtpRequired", false)
            } finally { conn.disconnect() }
        } catch (_: Exception) { false }
    }

    suspend fun sendStaffOtp(remoteUrl: String, name: String, target: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val base = normalizeUrl(remoteUrl) ?: return@withContext Result.failure(IllegalArgumentException("Invalid Master URL"))
            val body = org.json.JSONObject().put("name", name.trim()).put("target", target.trim()).put("purpose", "staff").toString().toByteArray(Charsets.UTF_8)
            val conn = (URL("$base/api/auth/staff-otp/send").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; connectTimeout = 5000; readTimeout = 8000; doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            try {
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                val txt = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                val j = try { org.json.JSONObject(txt) } catch (_: Exception) { org.json.JSONObject() }
                if (code in 200..299) Result.success(j.optString("message", "OTP sent"))
                else Result.failure(RuntimeException(j.optString("error", "OTP send failed (HTTP $code)")))
            } finally { conn.disconnect() }
        } catch (e: Exception) { Result.failure(e) }
    }

    suspend fun verifyStaffLoginOtp(remoteUrl: String, name: String, target: String, otpCode: String, deviceName: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val base = normalizeUrl(remoteUrl) ?: return@withContext Result.failure(IllegalArgumentException("Invalid Master URL"))
            val body = org.json.JSONObject().put("name", name.trim()).put("target", target.trim()).put("otpCode", otpCode.trim()).toString().toByteArray(Charsets.UTF_8)
            val conn = (URL("$base/api/auth/login-user").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; connectTimeout = 5000; readTimeout = 8000; doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("X-INV-Device", deviceName.replace(Regex("[^\\x20-\\x7E]"), "").take(60))
            }
            try {
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                if (code in 200..299) Result.success(Unit)
                else {
                    val txt = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    val msg = try { org.json.JSONObject(txt).optString("error", "Invalid OTP") } catch (_: Exception) { "Invalid OTP" }
                    Result.failure(RuntimeException(msg))
                }
            } finally { conn.disconnect() }
        } catch (e: Exception) { Result.failure(e) }
    }

    suspend fun syncWith(remoteUrl: String, localJson: String, deviceName: String = "", staffName: String = "", apiKey: String = ""): Result<String> = withContext(Dispatchers.IO) {
        try {
            val base = normalizeUrl(remoteUrl)
                ?: return@withContext Result.failure(IllegalArgumentException("Enter valid Host URL (e.g. http://192.168.1.12:8080)"))
            val url = URL("$base/sync")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 10_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                if (apiKey.isNotBlank()) setRequestProperty("X-BM-Sync-Key", apiKey.trim())
                if (deviceName.isNotBlank()) setRequestProperty("X-INV-Device", deviceName.replace(Regex("[^\\x20-\\x7E]"), "").take(60))
                if (staffName.isNotBlank()) setRequestProperty("X-INV-Staff", staffName.replace(Regex("[^\\x20-\\x7E]"), "").take(40))
            }
            try {
                val payload = localJson.toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(payload.size)
                conn.outputStream.use { it.write(payload) }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""

                if (code !in 200..299) {
                    return@withContext Result.failure(RuntimeException("Sync HTTP $code: ${body.take(120)}"))
                }
                Result.success(body)
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        fun normalizeUrl(raw: String): String? {
            var s = raw.trim().trimEnd('/')
            if (s.isEmpty()) return null
            if (!s.startsWith("http://", ignoreCase = true) && !s.startsWith("https://", ignoreCase = true)) {
                s = "http://$s"
            }
            if (s.endsWith("/sync", ignoreCase = true)) s = s.dropLast(5).trimEnd('/')
            return if (s.length > 8) s else null
        }

        fun getLocalWifiIp(): String? {
            return try {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
                var fallback: String? = null
                for (ni in ifaces) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (addr in ni.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (ni.name.contains("wlan", ignoreCase = true) ||
                                ni.name.contains("ap", ignoreCase = true) ||
                                ni.name.contains("rndis", ignoreCase = true)
                            ) {
                                return ip
                            }
                            if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                                fallback = ip
                            }
                        }
                    }
                }
                fallback
            } catch (_: Exception) {
                null
            }
        }
    }
}
