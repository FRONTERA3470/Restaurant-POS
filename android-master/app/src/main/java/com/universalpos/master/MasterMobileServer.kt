package com.universalpos.master

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Standalone PC-Free Master Server running directly on an Android tablet or phone.
 * Bounded thread pool (12), path traversal guard, 16 KB guest API cap, per-IP rate limiting,
 * Sync API Key enforcement in Online mode, OTP cookie gate, and Razorpay HMAC webhook verifier.
 */
class MasterMobileServer(
    private val configProvider: () -> MasterConfig,
    private val menuProvider: () -> List<SimpleMenuItem>,
    private val spacesProvider: () -> List<SimpleSpace>,
    private val onSync: (remoteJson: String, deviceName: String, staffName: String, remoteIp: String) -> String,
    private val onNewQrOrder: (MasterQrOrder) -> Unit,
    private val onPaymentWebhookPaid: (orderId: String, paymentId: String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newFixedThreadPool(12)
    private val orderCooldown = ConcurrentHashMap<String, Long>()

    fun isRunning(): Boolean = running.get()

    fun start(port: Int): Result<String> {
        stop()
        return try {
            val safePort = port.coerceIn(1025, 65535)
            val ss = ServerSocket(safePort).apply { reuseAddress = true }
            serverSocket = ss
            running.set(true)
            executor.execute {
                while (running.get()) {
                    try {
                        val client = ss.accept()
                        executor.execute { handle(client) }
                    } catch (_: Exception) {
                        if (!running.get()) break
                    }
                }
            }
            Result.success("http://${localWifiIp() ?: "127.0.0.1"}:$safePort")
        } catch (e: Exception) {
            running.set(false)
            Result.failure(e)
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 12_000
                val inp = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()

                val hdrBuf = ByteArrayOutputStream(512)
                var st = 0
                while (true) {
                    val b = inp.read()
                    if (b == -1) return
                    hdrBuf.write(b)
                    st = when {
                        st == 0 && b == 13 -> 1
                        st == 1 && b == 10 -> 2
                        st == 2 && b == 13 -> 3
                        st == 3 && b == 10 -> 4
                        b == 13 -> 1
                        else -> 0
                    }
                    if (st == 4) break
                    if (hdrBuf.size() > 16_384) return
                }

                val lines = hdrBuf.toString(Charsets.UTF_8.name()).split("\r\n")
                val reqParts = lines.firstOrNull()?.split(" ") ?: return
                val method = reqParts.getOrNull(0)?.uppercase() ?: return
                val rawTarget = reqParts.getOrNull(1) ?: "/"
                val rawPath = rawTarget.substringBefore("?").lowercase()
                if (rawPath.contains("..") || rawPath.contains('\\') || rawPath.contains("%2e") ||
                    rawPath.contains("%2f") || rawPath.contains("%5c") || rawPath.contains("//") || rawPath.contains('\u0000')
                ) {
                    sendJson(out, 400, "Bad Request", """{"error":"Invalid request path."}""")
                    return
                }
                val path = rawPath.trimEnd('/')
                val headers = HashMap<String, String>()
                for (ln in lines.drop(1)) {
                    val idx = ln.indexOf(':')
                    if (idx > 0) headers[ln.substring(0, idx).trim().lowercase()] = ln.substring(idx + 1).trim()
                }

                val cfg = configProvider()
                val eco = cfg.ecosystem
                val isOnline = eco.mode.equals("online", true)
                val host = (headers["host"] ?: "").substringBefore(":").lowercase()
                val allowedHosts = eco.allowedDomains.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
                val viaTunnel = headers.containsKey("cf-connecting-ip") || headers.containsKey("x-forwarded-for") ||
                    host.endsWith(".trycloudflare.com") || allowedHosts.contains(host)

                val isPublicRoute = path == "/order" || path.startsWith("/api/public/")
                val isWebhook = path.startsWith("/api/webhooks/")
                if (viaTunnel) {
                    val ok = (method == "GET" && path == "/ping") ||
                        (method == "POST" && path == "/sync") ||
                        (isOnline && isWebhook && method == "POST") ||
                        (isOnline && eco.allowPublicQrOrders && isPublicRoute)
                    if (!ok) {
                        sendJson(out, 403, "Forbidden", """{"error":"Route blocked in current ecosystem mode."}""")
                        return
                    }
                }

                val contentLen = headers["content-length"]?.toLongOrNull() ?: 0L
                val maxLen = if (path.startsWith("/api/public/")) 16_384L else 4_000_000L
                if (contentLen < 0 || contentLen > maxLen) {
                    sendJson(out, 413, "Payload Too Large", """{"error":"Payload too large."}""")
                    return
                }
                val bodyBytes = ByteArray(contentLen.toInt())
                var read = 0
                while (read < bodyBytes.size) {
                    val n = inp.read(bodyBytes, read, bodyBytes.size - read)
                    if (n <= 0) break
                    read += n
                }
                val body = String(bodyBytes, 0, read, Charsets.UTF_8)
                val remoteIp = headers["cf-connecting-ip"] ?: s.inetAddress?.hostAddress ?: "lan"

                when {
                    method == "GET" && path == "/ping" -> {
                        val resp = JSONObject()
                            .put("ok", true)
                            .put("app", "UniversalPOSMasterMobile")
                            .put("version", "1.0.0")
                            .put("ecosystemMode", eco.mode)
                            .put("time", System.currentTimeMillis())
                        sendJson(out, 200, "OK", resp.toString())
                    }
                    method == "POST" && path == "/sync" -> {
                        if (isOnline && eco.requireSyncApiKeyOnline) {
                            val provided = headers["x-bm-sync-key"]
                                ?: headers["authorization"]?.removePrefix("Bearer ")?.trim().orEmpty()
                            if (!CloudAdapters.fixedTimeEquals(eco.syncApiKey, provided)) {
                                sendJson(out, 401, "Unauthorized", """{"error":"Valid Sync API Key required."}""")
                                return
                            }
                        }
                        val merged = onSync(body, headers["x-inv-device"] ?: "Android ($remoteIp)", headers["x-inv-staff"] ?: "", remoteIp)
                        sendJson(out, 200, "OK", merged)
                    }
                    method == "GET" && path == "/order" -> {
                        sendHtml(out, buildSimpleGuestOrderHtml(cfg))
                    }
                    method == "GET" && path == "/api/public/menu" -> {
                        val items = JSONArray().apply {
                            menuProvider().filter { it.available }.forEach { m ->
                                put(JSONObject().put("id", m.id).put("name", m.name).put("category", m.categoryName).put("price", m.price).put("diet", m.diet))
                            }
                        }
                        val spaces = JSONArray().apply {
                            spacesProvider().forEach { sp ->
                                put(JSONObject().put("id", sp.id).put("name", sp.name).put("type", sp.type))
                            }
                        }
                        val resp = JSONObject()
                            .put("restaurantName", cfg.restaurantName)
                            .put("ecosystemMode", eco.mode)
                            .put("otpRequired", cfg.otp.enabled && (cfg.otp.requireOtpOnQrOrder || cfg.otp.requireOtpOnDomainAccess))
                            .put("paymentEnabled", cfg.paymentGateway.enabled)
                            .put("paymentProvider", cfg.paymentGateway.provider)
                            .put("spaces", spaces)
                            .put("menuItems", items)
                        sendJson(out, 200, "OK", resp.toString())
                    }
                    method == "POST" && path == "/api/public/otp/verify" -> {
                        val j = JSONObject(body)
                        val (ok, msg) = CloudAdapters.verifyOtp("public", j.optString("target"), j.optString("code"), cfg.otp)
                        if (!ok) {
                            sendJson(out, 401, "Unauthorized", JSONObject().put("ok", false).put("error", msg).toString())
                        } else {
                            val tok = CloudAdapters.issueDomainToken()
                            sendJson(out, 200, "OK", JSONObject().put("ok", true).put("message", msg).toString(), "bm_domain_otp=$tok; HttpOnly; SameSite=Strict; Path=/")
                        }
                    }
                    method == "POST" && path == "/api/public/order" -> {
                        if (cfg.otp.enabled && (cfg.otp.requireOtpOnQrOrder || cfg.otp.requireOtpOnDomainAccess)) {
                            val cookieTok = headers["cookie"]?.split(";")?.map { it.trim() }
                                ?.firstOrNull { it.startsWith("bm_domain_otp=") }?.substringAfter("=")
                            if (!CloudAdapters.validateDomainToken(cookieTok)) {
                                sendJson(out, 401, "Unauthorized", """{"error":"OTP verification required."}""")
                                return
                            }
                        }
                        val now = System.currentTimeMillis()
                        val prev = orderCooldown.put(remoteIp, now) ?: 0L
                        if (now - prev < 8_000L) {
                            orderCooldown[remoteIp] = prev
                            sendJson(out, 429, "Too Many Requests", """{"error":"Please wait a few seconds before sending another order."}""")
                            return
                        }
                        val j = JSONObject(body)
                        val spId = j.optString("spaceId")
                        val sp = spacesProvider().firstOrNull { it.id.equals(spId, true) }
                        if (sp == null || sp.type == "outdoor") {
                            sendJson(out, 400, "Bad Request", """{"error":"QR ordering is allowed for Cabins, Tables & Parcel only."}""")
                            return
                        }
                        val reqItems = j.optJSONArray("items") ?: JSONArray()
                        var total = 0.0
                        val summaryParts = mutableListOf<String>()
                        val catalog = menuProvider().associateBy { it.id }
                        for (i in 0 until minOf(reqItems.length(), 40)) {
                            val it = reqItems.optJSONObject(i) ?: continue
                            val m = catalog[it.optString("menuItemId")] ?: continue
                            val qty = it.optInt("quantity", 1).coerceIn(1, 25)
                            total += m.price * qty
                            summaryParts += "${qty}x ${m.name}"
                        }
                        if (summaryParts.isEmpty()) {
                            sendJson(out, 400, "Bad Request", """{"error":"No valid available dishes selected."}""")
                            return
                        }
                        var payStatus = "pay_at_counter"
                        if (cfg.paymentGateway.enabled && cfg.paymentGateway.requirePrepayForQr) {
                            if (cfg.paymentGateway.provider.equals("razorpay", true)) {
                                val okSig = CloudAdapters.verifyRazorpayCheckoutSignature(
                                    j.optString("paymentOrderId"), j.optString("paymentId"),
                                    j.optString("paymentSignature"), cfg.paymentGateway.keySecret
                                )
                                if (!okSig) {
                                    sendJson(out, 400, "Bad Request", """{"error":"Online payment verification failed."}""")
                                    return
                                }
                                payStatus = "paid"
                            } else payStatus = "pending"
                        }
                        val ord = MasterQrOrder(
                            id = "qr-" + UUID.randomUUID().toString().replace("-", "").take(12),
                            spaceId = sp.id,
                            spaceName = sp.name,
                            customerName = j.optString("customerName").trim().take(40),
                            customerPhone = j.optString("customerPhone").trim().take(18),
                            itemsSummary = summaryParts.joinToString(", "),
                            estimatedTotal = total,
                            paymentStatus = payStatus,
                            paymentProvider = if (cfg.paymentGateway.enabled) cfg.paymentGateway.provider else "none",
                            otpVerified = cfg.otp.enabled
                        )
                        onNewQrOrder(ord)
                        sendJson(out, 200, "OK", JSONObject().put("ok", true).put("orderId", ord.id).put("estimatedTotal", total).toString())
                    }
                    method == "POST" && path == "/api/webhooks/razorpay" -> {
                        val sig = headers["x-razorpay-signature"] ?: ""
                        if (!CloudAdapters.verifyWebhookSignature(body, sig, cfg.paymentGateway.webhookSecret)) {
                            sendJson(out, 401, "Unauthorized", """{"error":"Invalid webhook signature."}""")
                            return
                        }
                        val j = JSONObject(body)
                        val evt = j.optString("event")
                        if (evt == "payment.captured" || evt == "order.paid") {
                            val ent = j.optJSONObject("payload")?.optJSONObject("payment")?.optJSONObject("entity")
                            val oid = ent?.optString("order_id").orEmpty()
                            val pid = ent?.optString("id").orEmpty()
                            if (oid.isNotBlank()) onPaymentWebhookPaid(oid, pid)
                        }
                        sendJson(out, 200, "OK", """{"ok":true}""")
                    }
                    else -> sendJson(out, 404, "Not Found", """{"error":"Not found"}""")
                }
            } catch (_: Exception) {
                // ignore broken client socket
            }
        }
    }

    private fun sendJson(out: java.io.OutputStream, code: Int, text: String, json: String, setCookie: String? = null) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val hdr = buildString {
            append("HTTP/1.1 $code $text\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("X-Frame-Options: DENY\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            if (setCookie != null) append("Set-Cookie: $setCookie\r\n")
            append("Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
        }.toByteArray(Charsets.US_ASCII)
        out.write(hdr); out.write(bytes); out.flush()
    }

    private fun sendHtml(out: java.io.OutputStream, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val hdr = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("X-Frame-Options: DENY\r\n")
            append("Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
        }.toByteArray(Charsets.US_ASCII)
        out.write(hdr); out.write(bytes); out.flush()
    }

    private fun buildSimpleGuestOrderHtml(cfg: MasterConfig): String {
        val safeName = cfg.restaurantName.replace("<", "&lt;").replace(">", "&gt;")
        return """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"><title>$safeName</title>
<style>body{background:#0b0a09;color:#f6f1e7;font-family:system-ui,sans-serif;max-width:520px;margin:0 auto;padding:16px}h1{color:#e4c590}button{background:#e4c590;color:#111;border:0;border-radius:10px;padding:10px 14px;font-weight:700}</style></head>
<body><h1>$safeName</h1><p>Mobile Master Live QR Menu</p><div id="app">Loading…</div>
<script>fetch('/api/public/menu'+location.search).then(r=>r.json()).then(d=>{document.getElementById('app').innerHTML=d.menuItems.map(i=>'<div style="padding:10px;border:1px solid #443929;border-radius:10px;margin:8px 0"><b>'+i.name+'</b> — ₹'+i.price+'</div>').join('');});</script></body></html>"""
    }

    companion object {
        fun localWifiIp(): String? = try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ni.name.contains("wlan", true) || ni.name.contains("ap", true)) return ip
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) fallback = ip
                    }
                }
            }
            fallback
        } catch (_: Exception) { null }
    }
}
