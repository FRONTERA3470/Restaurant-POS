import Foundation
import CryptoKit
import CommonCrypto
import Security

/// Zero-dependency security & cloud adapters for iOS Master Control App:
/// - PBKDF2-HMAC-SHA256 password hashing (100k iterations, random 16-byte salt)
/// - RFC 6238 TOTP generator/verifier (Google Authenticator / Authy)
/// - Timing-safe Razorpay HMAC-SHA256 checkout & webhook verification
/// - 6 single-use Emergency Recovery Codes (salted SHA-256)
/// - First-login safe Master OTP gate + Online-Mode validator
enum CloudAdapters {
    private static let base32Alphabet = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZ234567")

    struct PendingOtp {
        let salt: Data
        let hash: Data
        let expiresAt: Date
        var fails: Int = 0
    }

    private static var otpStore: [String: PendingOtp] = [:]
    private static var domainSessions: [String: Date] = [:]
    private static let lock = NSLock()

    static func randomBytes(_ count: Int) -> Data {
        var bytes = [UInt8](repeating: 0, count: count)
        _ = SecRandomCopyBytes(kSecRandomDefault, count, &bytes)
        return Data(bytes)
    }

    static func generateHexKey(bytes: Int = 24) -> String {
        randomBytes(bytes).map { String(format: "%02x", $0) }.joined()
    }

    static func fixedTimeEquals(_ a: Data, _ b: Data) -> Bool {
        guard a.count == b.count, !a.isEmpty else { return false }
        var diff: UInt8 = 0
        for (x, y) in zip(a, b) { diff |= x ^ y }
        return diff == 0
    }

    static func fixedTimeEquals(_ a: String, _ b: String) -> Bool {
        fixedTimeEquals(Data(a.utf8), Data(b.utf8))
    }

    // MARK: - PBKDF2-HMAC-SHA256 Password Hashing
    static func hashPassword(_ password: String) -> String {
        let salt = randomBytes(16)
        let derived = pbkdf2(password: password, salt: salt, rounds: 100_000, keyLength: 32)
        return "\(hex(salt)):\(hex(derived))"
    }

    static func verifyPassword(storedHash: String, provided: String) -> Bool {
        let parts = storedHash.split(separator: ":")
        guard parts.count == 2, !provided.isEmpty,
              let salt = fromHex(String(parts[0])),
              let expected = fromHex(String(parts[1])) else { return false }
        let actual = pbkdf2(password: provided, salt: salt, rounds: 100_000, keyLength: expected.count)
        return fixedTimeEquals(expected, actual)
    }

    private static func pbkdf2(password: String, salt: Data, rounds: UInt32, keyLength: Int) -> Data {
        var out = Data(count: keyLength)
        let pwData = Data(password.utf8)
        out.withUnsafeMutableBytes { outPtr in
            salt.withUnsafeBytes { saltPtr in
                pwData.withUnsafeBytes { pwPtr in
                    CCKeyDerivationPBKDF(
                        CCPBKDFAlgorithm(kCCPBKDF2),
                        pwPtr.bindMemory(to: Int8.self).baseAddress, pwData.count,
                        saltPtr.bindMemory(to: UInt8.self).baseAddress, salt.count,
                        CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256),
                        rounds,
                        outPtr.bindMemory(to: UInt8.self).baseAddress, keyLength
                    )
                }
            }
        }
        return out
    }

    // MARK: - RFC 6238 TOTP
    static func generateTotpSecret(bytes: Int = 20) -> String {
        base32Encode(randomBytes(bytes))
    }

    static func computeTotp(secret: String, unixSeconds: Int64 = Int64(Date().timeIntervalSince1970)) -> String {
        let key = base32Decode(secret)
        guard !key.isEmpty else { return "" }
        var counter = (unixSeconds / 30).bigEndian
        let msg = Data(bytes: &counter, count: 8)
        let mac = HMAC<Insecure.SHA1>.authenticationCode(for: msg, using: SymmetricKey(data: key))
        let h = Array(mac)
        let off = Int(h[h.count - 1] & 0x0F)
        let bin = ((Int(h[off]) & 0x7F) << 24)
            | ((Int(h[off + 1]) & 0xFF) << 16)
            | ((Int(h[off + 2]) & 0xFF) << 8)
            | (Int(h[off + 3]) & 0xFF)
        return String(format: "%06d", bin % 1_000_000)
    }

    static func verifyTotp(secret: String, code: String, driftSteps: Int64 = 1) -> Bool {
        let clean = code.trimmingCharacters(in: .whitespacesAndNewlines)
        guard clean.count == 6, clean.allSatisfy({ $0.isNumber }), !secret.isEmpty else { return false }
        let now = Int64(Date().timeIntervalSince1970)
        for d in -driftSteps...driftSteps {
            let expected = computeTotp(secret: secret, unixSeconds: now + d * 30)
            if !expected.isEmpty && fixedTimeEquals(clean, expected) { return true }
        }
        return false
    }

    // MARK: - First-Login Safe Master OTP Rules
    static func availableAdminChannels(_ cfg: OtpConfig) -> [String] {
        var list: [String] = []
        if !cfg.adminOtpMobile.trimmingCharacters(in: .whitespaces).isEmpty { list.append("mobile") }
        if !cfg.adminOtpEmail.trimmingCharacters(in: .whitespaces).isEmpty { list.append("email") }
        if !cfg.totpSecret.trimmingCharacters(in: .whitespaces).isEmpty || cfg.provider.lowercased() == "totp" { list.append("totp") }
        return list
    }

    static func isAdminOtpRequired(_ cfg: OtpConfig) -> Bool {
        let chans = availableAdminChannels(cfg)
        if cfg.enabled && cfg.requireOtpOnAdminLogin && !chans.isEmpty { return true }
        if cfg.firstMasterLoginCompleted && !chans.isEmpty { return true }
        return false
    }

    static func maskTarget(_ raw: String) -> String {
        let s = raw.trimmingCharacters(in: .whitespaces)
        if s.isEmpty { return "" }
        if s.contains("@") {
            let p = s.split(separator: "@", maxSplits: 1)
            let shown = String(p[0].prefix(2))
            return "\(shown)•••@\(p[1])"
        }
        let d = s.filter { $0.isNumber }
        return d.count >= 4 ? "••••••\(d.suffix(4))" : "••••"
    }

    // MARK: - Local Salted SHA-256 OTP
    @discardableResult
    static func issueLocalOtp(purpose: String, target: String, ttlSeconds: Int = 300) -> String {
        let code = String(format: "%06d", Int.random(in: 100_000...999_999))
        let salt = randomBytes(16)
        let hash = Data(SHA256.hash(data: salt + Data(code.utf8)))
        let key = "\(purpose):\(target.trimmingCharacters(in: .whitespaces).lowercased())"
        lock.lock(); defer { lock.unlock() }
        otpStore[key] = PendingOtp(salt: salt, hash: hash, expiresAt: Date().addingTimeInterval(TimeInterval(max(60, min(900, ttlSeconds)))))
        return code
    }

    static func verifyOtp(purpose: String, target: String, code: String, cfg: OtpConfig) -> (Bool, String) {
        let clean = code.trimmingCharacters(in: .whitespaces)
        guard clean.count == 6, clean.allSatisfy({ $0.isNumber }) else { return (false, "Enter the 6-digit OTP code.") }
        if cfg.provider.lowercased() == "totp" {
            return verifyTotp(secret: cfg.totpSecret, code: clean) ? (true, "Verified.") : (false, "Invalid authenticator code.")
        }
        let key = "\(purpose):\(target.trimmingCharacters(in: .whitespaces).lowercased())"
        lock.lock(); defer { lock.unlock() }
        guard var rec = otpStore[key] else { return (false, "No active OTP found. Request a new code.") }
        if Date() > rec.expiresAt { otpStore.removeValue(forKey: key); return (false, "OTP expired.") }
        if rec.fails >= 5 { otpStore.removeValue(forKey: key); return (false, "Too many wrong attempts.") }
        let actual = Data(SHA256.hash(data: rec.salt + Data(clean.utf8)))
        if fixedTimeEquals(rec.hash, actual) {
            otpStore.removeValue(forKey: key)
            return (true, "Verified.")
        }
        rec.fails += 1
        if rec.fails >= 5 { otpStore.removeValue(forKey: key) } else { otpStore[key] = rec }
        return (false, "Incorrect OTP code.")
    }

    // MARK: - Single-Use Emergency Recovery Codes
    static func generateRecoveryCodes(count: Int = 6) -> (plain: [String], hashes: [String]) {
        let alphabet = Array("ABCDEFGHJKLMNPQRSTUVWXYZ23456789")
        var plain: [String] = []
        var hashes: [String] = []
        for _ in 0..<count {
            let raw = String((0..<8).map { _ in alphabet[Int.random(in: 0..<alphabet.count)] })
            plain.append("\(raw.prefix(4))-\(raw.dropFirst(4))")
            let salt = randomBytes(16)
            let h = Data(SHA256.hash(data: salt + Data(raw.utf8)))
            hashes.append("\(hex(salt)):\(hex(h))")
        }
        return (plain, hashes)
    }

    static func consumeRecoveryCode(hashes: inout [String], provided: String) -> Bool {
        let norm = provided.trimmingCharacters(in: .whitespaces).uppercased().replacingOccurrences(of: "-", with: "").replacingOccurrences(of: " ", with: "")
        guard norm.count >= 6 else { return false }
        let normData = Data(norm.utf8)
        for (idx, stored) in hashes.enumerated() {
            let parts = stored.split(separator: ":")
            guard parts.count == 2, let salt = fromHex(String(parts[0])), let exp = fromHex(String(parts[1])) else { continue }
            let actual = Data(SHA256.hash(data: salt + normData))
            if fixedTimeEquals(exp, actual) {
                hashes.remove(at: idx)
                return true
            }
        }
        return false
    }

    // MARK: - Razorpay HMAC-SHA256
    static func hmacSha256Hex(payload: String, secret: String) -> String {
        let mac = HMAC<SHA256>.authenticationCode(for: Data(payload.utf8), using: SymmetricKey(data: Data(secret.utf8)))
        return mac.map { String(format: "%02x", $0) }.joined()
    }

    static func verifyRazorpaySignature(orderId: String, paymentId: String, signature: String, keySecret: String) -> Bool {
        guard !orderId.isEmpty, !paymentId.isEmpty, !signature.isEmpty, !keySecret.isEmpty else { return false }
        return fixedTimeEquals(hmacSha256Hex(payload: "\(orderId)|\(paymentId)", secret: keySecret), signature.lowercased())
    }

    static func verifyWebhookSignature(rawBody: String, signature: String, webhookSecret: String) -> Bool {
        guard !rawBody.isEmpty, !signature.isEmpty, !webhookSecret.isEmpty else { return false }
        return fixedTimeEquals(hmacSha256Hex(payload: rawBody, secret: webhookSecret), signature.lowercased())
    }

    // MARK: - Domain OTP Session Token
    static func issueDomainToken(hours: Double = 4) -> String {
        let tok = generateHexKey(bytes: 24)
        lock.lock(); domainSessions[tok] = Date().addingTimeInterval(hours * 3600); lock.unlock()
        return tok
    }

    static func validateDomainToken(_ token: String?) -> Bool {
        guard let t = token, !t.isEmpty else { return false }
        lock.lock(); defer { lock.unlock() }
        guard let exp = domainSessions[t] else { return false }
        if Date() > exp { domainSessions.removeValue(forKey: t); return false }
        return true
    }

    // MARK: - Online Mode Validator
    static func validateEcosystemForOnline(_ cfg: MasterConfig) -> [String] {
        var errs: [String] = []
        if !cfg.ecosystem.publicDomain.lowercased().hasPrefix("https://") || cfg.ecosystem.publicDomain.count < 12 {
            errs.append("Public Domain / Cloudflare URL must start with https://")
        }
        if cfg.ecosystem.requireSyncApiKeyOnline && cfg.ecosystem.syncApiKey.trimmingCharacters(in: .whitespaces).count < 16 {
            errs.append("Sync API Key must be at least 16 characters in Online mode.")
        }
        if cfg.paymentGateway.enabled && ["razorpay", "cashfree", "phonepe", "stripe"].contains(cfg.paymentGateway.provider.lowercased()) {
            if cfg.paymentGateway.keyId.isEmpty { errs.append("\(cfg.paymentGateway.provider) Key ID is required.") }
            if cfg.paymentGateway.keySecret.isEmpty { errs.append("\(cfg.paymentGateway.provider) Key Secret is required.") }
        } else if cfg.paymentGateway.enabled && cfg.paymentGateway.provider == "upi" && !cfg.upiId.contains("@") {
            errs.append("Valid UPI ID (containing @) is required for UPI mode.")
        }
        if cfg.otp.enabled && cfg.otp.provider == "totp" && cfg.otp.totpSecret.isEmpty {
            errs.append("TOTP Secret is required (tap Generate TOTP Secret).")
        }
        return errs
    }

    // MARK: - Helpers
    private static func hex(_ data: Data) -> String { data.map { String(format: "%02x", $0) }.joined() }
    private static func fromHex(_ s: String) -> Data? {
        guard s.count % 2 == 0 else { return nil }
        var data = Data(capacity: s.count / 2)
        var i = s.startIndex
        while i < s.endIndex {
            let next = s.index(i, offsetBy: 2)
            guard let b = UInt8(s[i..<next], radix: 16) else { return nil }
            data.append(b)
            i = next
        }
        return data
    }

    private static func base32Encode(_ data: Data) -> String {
        var out = ""
        var buffer = 0
        var bits = 0
        for byte in data {
            buffer = (buffer << 8) | Int(byte)
            bits += 8
            while bits >= 5 {
                out.append(base32Alphabet[(buffer >> (bits - 5)) & 0x1F])
                bits -= 5
            }
        }
        if bits > 0 { out.append(base32Alphabet[(buffer << (5 - bits)) & 0x1F]) }
        return out
    }

    private static func base32Decode(_ input: String) -> Data {
        let clean = input.uppercased().replacingOccurrences(of: "=", with: "").replacingOccurrences(of: " ", with: "")
        var out = Data()
        var buffer = 0
        var bits = 0
        for ch in clean {
            guard let idx = base32Alphabet.firstIndex(of: ch) else { continue }
            buffer = (buffer << 5) | idx
            bits += 5
            if bits >= 8 {
                out.append(UInt8((buffer >> (bits - 8)) & 0xFF))
                bits -= 8
            }
        }
        return out
    }
}
