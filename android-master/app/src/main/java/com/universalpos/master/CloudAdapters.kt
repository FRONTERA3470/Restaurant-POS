package com.universalpos.master

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure JVM (zero external deps) security & cloud adapters for the PC-free Master Control Mobile App:
 * - RFC 6238 TOTP generator/verifier (Google Authenticator / Authy compatible)
 * - Salted SHA-256 OTP store with TTL, single-use & 5-attempt lockout
 * - Timing-safe Razorpay HMAC-SHA256 checkout & webhook verification
 * - Strict Online-Mode validation gate matching PC Master exactly
 */
object CloudAdapters {
    private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private val rng = SecureRandom()

    private data class PendingOtp(val salt: ByteArray, val hash: ByteArray, val expiresAtMs: Long, var fails: Int = 0)
    private val otpStore = ConcurrentHashMap<String, PendingOtp>()
    private val domainSessions = ConcurrentHashMap<String, Long>()

    fun generateSyncApiKey(bytes: Int = 24): String {
        val raw = ByteArray(bytes)
        rng.nextBytes(raw)
        return raw.joinToString("") { "%02x".format(it) }
    }

    fun generateTotpSecret(bytes: Int = 20): String {
        val raw = ByteArray(bytes)
        rng.nextBytes(raw)
        return base32Encode(raw)
    }

    fun computeTotp(base32Secret: String, unixSeconds: Long = System.currentTimeMillis() / 1000L): String {
        val key = base32Decode(base32Secret)
        if (key.isEmpty()) return ""
        val counter = unixSeconds / 30L
        val msg = ByteArray(8)
        for (i in 7 downTo 0) {
            msg[i] = (counter shr ((7 - i) * 8)).toByte()
        }
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        val hash = mac.doFinal(msg)
        val off = hash.last().toInt() and 0x0F
        val bin = ((hash[off].toInt() and 0x7F) shl 24) or
            ((hash[off + 1].toInt() and 0xFF) shl 16) or
            ((hash[off + 2].toInt() and 0xFF) shl 8) or
            (hash[off + 3].toInt() and 0xFF)
        return (bin % 1_000_000).toString().padStart(6, '0')
    }

    fun verifyTotp(base32Secret: String, code: String, driftSteps: Int = 1): Boolean {
        val clean = code.trim()
        if (clean.length != 6 || !clean.all(Char::isDigit) || base32Secret.isBlank()) return false
        val now = System.currentTimeMillis() / 1000L
        for (d in -driftSteps..driftSteps) {
            val expected = computeTotp(base32Secret, now + d * 30L)
            if (expected.isNotEmpty() && MessageDigest.isEqual(clean.toByteArray(), expected.toByteArray())) return true
        }
        return false
    }

    fun availableAdminChannels(cfg: OtpConfig): List<String> = buildList {
        if (cfg.adminOtpMobile.isNotBlank()) add("mobile")
        if (cfg.adminOtpEmail.isNotBlank()) add("email")
        if (cfg.totpSecret.isNotBlank() || cfg.provider.equals("totp", true)) add("totp")
    }

    fun isAdminOtpRequired(cfg: OtpConfig): Boolean {
        val chans = availableAdminChannels(cfg)
        if (cfg.enabled && cfg.requireOtpOnAdminLogin && chans.isNotEmpty()) return true
        if (cfg.firstMasterLoginCompleted && chans.isNotEmpty()) return true
        return false
    }

    fun maskTarget(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        if (s.contains('@')) {
            val parts = s.split('@', limit = 2)
            val shown = parts[0].take(minOf(2, parts[0].length))
            return "$shown•••@${parts[1]}"
        }
        val d = s.filter(Char::isDigit)
        return if (d.length >= 4) "••••••${d.takeLast(4)}" else "••••"
    }

    fun isValidEmail(raw: String): Boolean {
        val s = raw.trim()
        return s.length in 5..120 && Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$").matches(s)
    }

    fun issueLocalOtp(purpose: String, target: String, ttlSeconds: Int = 300): String {
        val code = (100_000 + rng.nextInt(900_000)).toString()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val hash = MessageDigest.getInstance("SHA-256").digest(salt + code.toByteArray(Charsets.UTF_8))
        otpStore["$purpose:${target.trim().lowercase()}"] =
            PendingOtp(salt, hash, System.currentTimeMillis() + ttlSeconds.coerceIn(60, 900) * 1000L)
        return code
    }

    fun verifyOtp(purpose: String, target: String, code: String, cfg: OtpConfig): Pair<Boolean, String> {
        val clean = code.trim()
        if (clean.length != 6 || !clean.all(Char::isDigit)) return false to "Enter the 6-digit OTP code."
        if (cfg.provider.equals("totp", ignoreCase = true)) {
            return if (verifyTotp(cfg.totpSecret, clean)) true to "Verified." else false to "Invalid authenticator code."
        }
        val key = "$purpose:${target.trim().lowercase()}"
        val rec = otpStore[key] ?: return false to "No active OTP found. Request a new code."
        if (System.currentTimeMillis() > rec.expiresAtMs) {
            otpStore.remove(key)
            return false to "OTP expired."
        }
        if (rec.fails >= 5) {
            otpStore.remove(key)
            return false to "Too many wrong attempts."
        }
        val actual = MessageDigest.getInstance("SHA-256").digest(rec.salt + clean.toByteArray(Charsets.UTF_8))
        return if (MessageDigest.isEqual(rec.hash, actual)) {
            otpStore.remove(key)
            true to "Verified."
        } else {
            rec.fails++
            if (rec.fails >= 5) otpStore.remove(key)
            false to "Incorrect OTP code."
        }
    }

    fun issueDomainToken(hours: Int = 4): String {
        val tok = generateSyncApiKey(24)
        domainSessions[tok] = System.currentTimeMillis() + hours * 3_600_000L
        return tok
    }

    fun validateDomainToken(token: String?): Boolean {
        if (token.isNullOrBlank()) return false
        val exp = domainSessions[token] ?: return false
        if (System.currentTimeMillis() > exp) {
            domainSessions.remove(token)
            return false
        }
        return true
    }

    fun hmacSha256Hex(payload: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    fun verifyRazorpayCheckoutSignature(orderId: String, paymentId: String, signature: String, keySecret: String): Boolean {
        if (orderId.isBlank() || paymentId.isBlank() || signature.isBlank() || keySecret.isBlank()) return false
        val expected = hmacSha256Hex("$orderId|$paymentId", keySecret)
        val actual = signature.trim().lowercase()
        return expected.length == actual.length && MessageDigest.isEqual(expected.toByteArray(), actual.toByteArray())
    }

    fun verifyWebhookSignature(rawBody: String, signatureHeader: String, webhookSecret: String): Boolean {
        if (rawBody.isBlank() || signatureHeader.isBlank() || webhookSecret.isBlank()) return false
        val expected = hmacSha256Hex(rawBody, webhookSecret)
        val actual = signatureHeader.trim().lowercase()
        return expected.length == actual.length && MessageDigest.isEqual(expected.toByteArray(), actual.toByteArray())
    }

    fun fixedTimeEquals(expected: String, provided: String): Boolean {
        if (expected.isEmpty() || expected.length != provided.length) return false
        return MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), provided.toByteArray(Charsets.UTF_8))
    }

    // PBKDF2-HMAC-SHA256 password hashing (100k iterations, random 16-byte salt — matches PC Master!)
    fun hashPassword(password: String): String {
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val spec = javax.crypto.spec.PBEKeySpec(password.toCharArray(), salt, 100_000, 256)
        val hash = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return salt.joinToString("") { "%02x".format(it) } + ":" + hash.joinToString("") { "%02x".format(it) }
    }

    fun verifyPassword(storedHash: String, provided: String): Boolean {
        val parts = storedHash.split(":")
        if (parts.size != 2 || provided.isEmpty()) return false
        return try {
            val salt = parts[0].chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val expected = parts[1].chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val spec = javax.crypto.spec.PBEKeySpec(provided.toCharArray(), salt, 100_000, 256)
            val actual = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            MessageDigest.isEqual(expected, actual)
        } catch (_: Exception) { false }
    }

    // 6 single-use Emergency Recovery Codes (XXXX-XXXX), stored as salted SHA-256 hashes only
    fun generateRecoveryCodes(count: Int = 6): Pair<List<String>, Set<String>> {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val plain = mutableListOf<String>()
        val hashes = mutableSetOf<String>()
        repeat(count) {
            val raw = (0 until 8).map { chars[rng.nextInt(chars.length)] }.joinToString("")
            val code = "${raw.take(4)}-${raw.drop(4)}"
            plain += code
            val salt = ByteArray(16).also { rng.nextBytes(it) }
            val h = MessageDigest.getInstance("SHA-256").digest(salt + raw.toByteArray(Charsets.UTF_8))
            hashes += salt.joinToString("") { "%02x".format(it) } + ":" + h.joinToString("") { "%02x".format(it) }
        }
        return plain to hashes
    }

    fun consumeRecoveryCode(storedHashes: MutableSet<String>, provided: String): Boolean {
        val norm = provided.trim().uppercase().replace("-", "").replace(" ", "")
        if (norm.length < 6) return false
        val it = storedHashes.iterator()
        while (it.hasNext()) {
            val parts = it.next().split(":")
            if (parts.size != 2) continue
            try {
                val salt = parts[0].chunked(2).map { b -> b.toInt(16).toByte() }.toByteArray()
                val expected = parts[1].chunked(2).map { b -> b.toInt(16).toByte() }.toByteArray()
                val actual = MessageDigest.getInstance("SHA-256").digest(salt + norm.toByteArray(Charsets.UTF_8))
                if (MessageDigest.isEqual(expected, actual)) {
                    it.remove()
                    return true
                }
            } catch (_: Exception) {}
        }
        return false
    }

    fun validateEcosystemForOnline(cfg: MasterConfig): List<String> {
        val errs = mutableListOf<String>()
        val eco = cfg.ecosystem
        if (!eco.publicDomain.trim().startsWith("https://", ignoreCase = true) || eco.publicDomain.trim().length < 12) {
            errs += "Public Domain / Cloudflare URL must start with https://"
        }
        if (eco.requireSyncApiKeyOnline && eco.syncApiKey.trim().length < 16) {
            errs += "Sync API Key must be at least 16 characters in Online mode."
        }
        val pg = cfg.paymentGateway
        if (pg.enabled && pg.provider in listOf("razorpay", "cashfree", "phonepe", "stripe")) {
            if (pg.keyId.isBlank()) errs += "${pg.provider} Key ID / App ID is required."
            if (pg.keySecret.isBlank()) errs += "${pg.provider} Key Secret is required."
        } else if (pg.enabled && pg.provider == "upi" && !cfg.upiId.contains('@')) {
            errs += "Valid UPI ID (containing @) is required for UPI payment mode."
        }
        val otp = cfg.otp
        if (otp.enabled) {
            if (otp.provider in listOf("msg91", "twilio", "fast2sms") && otp.apiKey.isBlank()) {
                errs += "OTP gateway API key is required for ${otp.provider}."
            }
            if (otp.provider == "webhook" && !otp.webhookUrl.trim().startsWith("https://", ignoreCase = true)) {
                errs += "OTP Webhook URL must start with https://"
            }
            if (otp.provider == "totp" && otp.totpSecret.isBlank()) {
                errs += "TOTP Secret is required (tap Generate TOTP Secret)."
            }
        }
        return errs
    }

    private fun base32Encode(data: ByteArray): String {
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                sb.append(BASE32[(buffer shr (bits - 5)) and 0x1F])
                bits -= 5
            }
        }
        if (bits > 0) sb.append(BASE32[(buffer shl (5 - bits)) and 0x1F])
        return sb.toString()
    }

    private fun base32Decode(input: String): ByteArray {
        val clean = input.trim().trimEnd('=').uppercase().replace(" ", "")
        val out = ArrayList<Byte>()
        var buffer = 0
        var bits = 0
        for (c in clean) {
            val v = BASE32.indexOf(c)
            if (v < 0) continue
            buffer = (buffer shl 5) or v
            bits += 5
            if (bits >= 8) {
                out.add(((buffer shr (bits - 8)) and 0xFF).toByte())
                bits -= 8
            }
        }
        return out.toByteArray()
    }
}
