using System.Collections.Concurrent;
using System.Net;
using System.Net.Http.Headers;
using System.Net.Mail;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace UniversalPos;

/// <summary>
/// Universal OTP &amp; RFC 6238 TOTP verification service (zero external packages).
/// - Offline: TOTP (Google Authenticator / Authy) and local CSPRNG OTP for unit/admin flows.
/// - Online: pluggable HTTP adapters for MSG91, Twilio, Fast2SMS, or any HTTPS webhook.
/// - Stores only salted SHA-256 hashes, enforces TTL, single-use, brute-force lockout &amp; rate limits.
/// </summary>
public sealed class OtpService
{
    private sealed class PendingOtp
    {
        public string SaltHex { get; init; } = "";
        public string HashHex { get; init; } = "";
        public long ExpiresAtMs { get; init; }
        public int FailedAttempts { get; set; }
    }

    private readonly ConcurrentDictionary<string, PendingOtp> _codes = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, (long WindowStartMs, int Count)> _sendLimits = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, (string Target, DateTime ExpiresAt)> _domainSessions = new(StringComparer.OrdinalIgnoreCase);
    private readonly HttpClient _http = new() { Timeout = TimeSpan.FromSeconds(8) };

    public static string GenerateTotpSecret(int bytes = 20) => Base32Encode(RandomNumberGenerator.GetBytes(bytes));

    public static string ComputeTotp(string base32Secret, long unixSeconds, int stepSeconds = 30, int digits = 6)
    {
        var key = Base32Decode(base32Secret);
        if (key.Length == 0) throw new ArgumentException("Invalid Base32 TOTP secret.");
        long counter = unixSeconds / stepSeconds;
        byte[] counterBytes = BitConverter.GetBytes(counter);
        if (BitConverter.IsLittleEndian) Array.Reverse(counterBytes);
        using var hmac = new HMACSHA1(key);
        var hash = hmac.ComputeHash(counterBytes);
        int offset = hash[^1] & 0x0F;
        int binary = ((hash[offset] & 0x7F) << 24) |
                     ((hash[offset + 1] & 0xFF) << 16) |
                     ((hash[offset + 2] & 0xFF) << 8) |
                     (hash[offset + 3] & 0xFF);
        int mod = (int)Math.Pow(10, digits);
        return (binary % mod).ToString().PadLeft(digits, '0');
    }

    public static bool VerifyTotp(string base32Secret, string code, long? unixSeconds = null, int driftSteps = 1)
    {
        if (string.IsNullOrWhiteSpace(base32Secret) || string.IsNullOrWhiteSpace(code)) return false;
        var clean = code.Trim();
        if (clean.Length != 6 || !clean.All(char.IsDigit)) return false;
        var nowSec = unixSeconds ?? DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var cleanBytes = Encoding.ASCII.GetBytes(clean);
        for (int delta = -driftSteps; delta <= driftSteps; delta++)
        {
            try
            {
                var expected = ComputeTotp(base32Secret, nowSec + delta * 30L);
                if (CryptographicOperations.FixedTimeEquals(cleanBytes, Encoding.ASCII.GetBytes(expected)))
                    return true;
            }
            catch { return false; }
        }
        return false;
    }

    public static List<string> AvailableAdminChannels(OtpSettings cfg)
    {
        var list = new List<string>();
        if (!string.IsNullOrWhiteSpace(cfg.AdminOtpMobile)) list.Add("mobile");
        if (!string.IsNullOrWhiteSpace(cfg.AdminOtpEmail)) list.Add("email");
        if (!string.IsNullOrWhiteSpace(cfg.TotpSecret) || cfg.Provider.Equals("totp", StringComparison.OrdinalIgnoreCase)) list.Add("totp");
        return list;
    }

    public static bool IsAdminOtpRequired(OtpSettings cfg)
    {
        var channels = AvailableAdminChannels(cfg);
        if (cfg.Enabled && cfg.RequireOtpOnAdminLogin && channels.Count > 0) return true;
        // After the first Master login, OTP is ALWAYS required whenever a Master mobile, email, or TOTP secret is configured!
        if (cfg.FirstMasterLoginCompleted && channels.Count > 0) return true;
        return false;
    }

    public static string MaskTarget(string? raw)
    {
        var s = (raw ?? "").Trim();
        if (s.Length == 0) return "";
        if (s.Contains('@'))
        {
            var p = s.Split('@', 2);
            var local = p[0];
            var shown = local.Length <= 2 ? local[..1] : local[..2];
            return $"{shown}•••@{p[1]}";
        }
        var digits = new string(s.Where(char.IsDigit).ToArray());
        if (digits.Length >= 4) return $"••••••{digits[^4..]}";
        return "••••";
    }

    public static bool IsValidEmail(string? email)
    {
        if (string.IsNullOrWhiteSpace(email)) return false;
        try { var addr = new MailAddress(email.Trim()); return addr.Address == email.Trim() && addr.Host.Contains('.'); }
        catch { return false; }
    }

    public async Task<(bool Ok, int StatusCode, string Message, string? DevCode)> SendOtpAsync(
        string purpose, string target, string clientIp, RestaurantSettings settings, bool allowDevCodeEcho = false, string? channel = null)
    {
        var cleanTarget = (target ?? "").Trim();
        var useChannel = (channel ?? "").Trim().ToLowerInvariant();
        if (string.IsNullOrEmpty(useChannel) || useChannel == "auto")
            useChannel = cleanTarget.Contains('@') ? "email"
                : (settings.Otp.Provider.Equals("totp", StringComparison.OrdinalIgnoreCase) && string.IsNullOrEmpty(cleanTarget) ? "totp" : "mobile");

        var key = $"{purpose}:{cleanTarget.ToLowerInvariant()}";
        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        PruneExpired(nowMs);

        var rateKey = $"{purpose}:{clientIp}";
        var rl = _sendLimits.AddOrUpdate(rateKey, _ => (nowMs, 1),
            (_, prev) => nowMs - prev.WindowStartMs > 60_000 ? (nowMs, 1) : (prev.WindowStartMs, prev.Count + 1));
        if (rl.Count > 5)
            return (false, 429, "Too many OTP requests. Please wait a minute before retrying.", null);

        var otpCfg = settings.Otp;
        if (useChannel == "totp")
            return (true, 200, "Enter the 6-digit code from your Authenticator app.", null);

        var code = RandomNumberGenerator.GetInt32(100_000, 1_000_000).ToString();
        var salt = RandomNumberGenerator.GetBytes(16);
        var hash = SHA256.HashData(salt.Concat(Encoding.UTF8.GetBytes(code)).ToArray());
        var ttlMs = Math.Clamp(otpCfg.OtpTtlSeconds, 60, 900) * 1000L;
        _codes[key] = new PendingOtp
        {
            SaltHex = Convert.ToHexString(salt),
            HashHex = Convert.ToHexString(hash),
            ExpiresAtMs = nowMs + ttlMs,
            FailedAttempts = 0
        };

        var isOnline = string.Equals(settings.Ecosystem.Mode, "online", StringComparison.OrdinalIgnoreCase);

        if (useChannel == "email")
        {
            if (!IsValidEmail(cleanTarget))
            {
                _codes.TryRemove(key, out _);
                return (false, 400, "Enter a valid email address for OTP.", null);
            }
            if (!string.IsNullOrWhiteSpace(otpCfg.SmtpHost) && !string.IsNullOrWhiteSpace(otpCfg.SmtpFromEmail))
            {
                var (sent, err) = await DispatchSmtpEmailAsync(otpCfg, cleanTarget, code, settings.Name);
                if (!sent)
                {
                    _codes.TryRemove(key, out _);
                    return (false, 502, err, null);
                }
                return (true, 200, $"OTP sent to {MaskTarget(cleanTarget)}.", null);
            }
            if (isOnline && otpCfg.Provider == "webhook")
            {
                var (sent, err) = await DispatchGatewayAsync(otpCfg, cleanTarget, code, settings.Name);
                if (!sent) { _codes.TryRemove(key, out _); return (false, 502, err, null); }
                return (true, 200, $"OTP sent to {MaskTarget(cleanTarget)}.", null);
            }
            return (true, 200, $"OTP generated for {MaskTarget(cleanTarget)}. Configure SMTP settings to deliver emails.", allowDevCodeEcho ? code : null);
        }

        if (isOnline && otpCfg.Provider is "msg91" or "twilio" or "fast2sms" or "webhook")
        {
            var (sent, err) = await DispatchGatewayAsync(otpCfg, cleanTarget, code, settings.Name);
            if (!sent)
            {
                _codes.TryRemove(key, out _);
                return (false, 502, err, null);
            }
            return (true, 200, $"OTP sent to {MaskTarget(cleanTarget)}.", null);
        }

        // Offline/local mode without SMS gateway: code is never leaked to public callers in production
        return (true, 200, "OTP generated locally. Configure an SMS/SMTP/Webhook gateway in Online mode or switch to TOTP.", allowDevCodeEcho ? code : null);
    }

    public (bool Ok, int StatusCode, string Message) VerifyOtp(string purpose, string target, string providedCode, OtpSettings otpCfg, string? channel = null)
    {
        var clean = (providedCode ?? "").Trim();
        if (clean.Length != 6 || !clean.All(char.IsDigit))
            return (false, 400, "Enter the 6-digit OTP code.");

        var ch = (channel ?? "").Trim().ToLowerInvariant();
        if (ch == "totp" || (string.IsNullOrEmpty(ch) && otpCfg.Provider.Equals("totp", StringComparison.OrdinalIgnoreCase) && !(target ?? "").Contains('@') && (target ?? "").Trim().ToLowerInvariant() is "" or "admin"))
        {
            return VerifyTotp(otpCfg.TotpSecret, clean)
                ? (true, 200, "Verified.")
                : (false, 401, "Invalid authenticator code.");
        }

        var key = $"{purpose}:{(target ?? "").Trim().ToLowerInvariant()}";
        if (!_codes.TryGetValue(key, out var rec))
            return (false, 400, "No active OTP found. Request a new code.");

        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (nowMs > rec.ExpiresAtMs)
        {
            _codes.TryRemove(key, out _);
            return (false, 400, "OTP expired. Request a new code.");
        }
        if (rec.FailedAttempts >= 5)
        {
            _codes.TryRemove(key, out _);
            return (false, 429, "Too many wrong OTP attempts. Request a new code.");
        }

        var salt = Convert.FromHexString(rec.SaltHex);
        var expected = Convert.FromHexString(rec.HashHex);
        var actual = SHA256.HashData(salt.Concat(Encoding.UTF8.GetBytes(clean)).ToArray());
        if (!CryptographicOperations.FixedTimeEquals(expected, actual))
        {
            rec.FailedAttempts++;
            if (rec.FailedAttempts >= 5) _codes.TryRemove(key, out _);
            return (false, 401, "Incorrect OTP code.");
        }

        // Single-use: consume immediately
        _codes.TryRemove(key, out _);
        return (true, 200, "OTP verified.");
    }

    public string IssueDomainSession(string target, int hours = 4)
    {
        var token = Convert.ToHexString(RandomNumberGenerator.GetBytes(24));
        _domainSessions[token] = (target, DateTime.UtcNow.AddHours(hours));
        return token;
    }

    public bool ValidateDomainSession(string? token)
    {
        if (string.IsNullOrWhiteSpace(token)) return false;
        if (_domainSessions.TryGetValue(token, out var info))
        {
            if (info.ExpiresAt > DateTime.UtcNow) return true;
            _domainSessions.TryRemove(token, out _);
        }
        return false;
    }

    private static async Task<(bool Ok, string Error)> DispatchSmtpEmailAsync(OtpSettings cfg, string toEmail, string code, string brand)
    {
        try
        {
            using var msg = new MailMessage
            {
                From = new MailAddress(cfg.SmtpFromEmail.Trim(), string.IsNullOrWhiteSpace(brand) ? "Restaurant POS" : brand),
                Subject = $"{brand}: Your verification OTP ({code})",
                Body = $"Your one-time verification code for {brand} is: {code}\n\nThis code expires in {Math.Clamp(cfg.OtpTtlSeconds, 60, 900) / 60} minute(s). Do not share it with anyone.",
                IsBodyHtml = false
            };
            msg.To.Add(toEmail.Trim());
            using var smtp = new SmtpClient(cfg.SmtpHost.Trim(), cfg.SmtpPort is > 0 and <= 65535 ? cfg.SmtpPort : 587)
            {
                EnableSsl = cfg.SmtpUseSsl,
                Timeout = 8000,
                Credentials = string.IsNullOrWhiteSpace(cfg.SmtpUser)
                    ? CredentialCache.DefaultNetworkCredentials
                    : new NetworkCredential(cfg.SmtpUser.Trim(), cfg.SmtpPassword ?? "")
            };
            await smtp.SendMailAsync(msg);
            return (true, "");
        }
        catch (Exception ex) { return (false, $"Email OTP SMTP error: {ex.Message}"); }
    }

    private async Task<(bool Ok, string Error)> DispatchGatewayAsync(OtpSettings cfg, string target, string code, string brand)
    {
        try
        {
            var p = cfg.Provider.ToLowerInvariant();
            if (p == "webhook")
            {
                if (!Uri.TryCreate(cfg.WebhookUrl, UriKind.Absolute, out var wu) || wu.Scheme != Uri.UriSchemeHttps)
                    return (false, "OTP Webhook URL must use https://.");
                using var req = new HttpRequestMessage(HttpMethod.Post, wu)
                {
                    Content = new StringContent(JsonSerializer.Serialize(new { to = target, otp = code, brand }), Encoding.UTF8, "application/json")
                };
                if (!string.IsNullOrWhiteSpace(cfg.ApiKey))
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", cfg.ApiKey.Trim());
                using var res = await _http.SendAsync(req);
                return res.IsSuccessStatusCode ? (true, "") : (false, $"OTP webhook HTTP {(int)res.StatusCode}.");
            }
            if (p == "fast2sms")
            {
                if (string.IsNullOrWhiteSpace(cfg.ApiKey)) return (false, "Fast2SMS API key missing.");
                using var req = new HttpRequestMessage(HttpMethod.Post, "https://www.fast2sms.com/dev/bulkV2")
                {
                    Content = new StringContent(JsonSerializer.Serialize(new { route = "otp", variables_values = code, numbers = new string(target.Where(char.IsDigit).TakeLast(10).ToArray()) }), Encoding.UTF8, "application/json")
                };
                req.Headers.TryAddWithoutValidation("authorization", cfg.ApiKey.Trim());
                using var res = await _http.SendAsync(req);
                return res.IsSuccessStatusCode ? (true, "") : (false, $"Fast2SMS HTTP {(int)res.StatusCode}.");
            }
            if (p == "msg91")
            {
                if (string.IsNullOrWhiteSpace(cfg.ApiKey)) return (false, "MSG91 AuthKey missing.");
                var mobile = new string(target.Where(char.IsDigit).ToArray());
                using var req = new HttpRequestMessage(HttpMethod.Post, "https://control.msg91.com/api/v5/otp")
                {
                    Content = new StringContent(JsonSerializer.Serialize(new { template_id = cfg.SenderId, mobile, otp = code }), Encoding.UTF8, "application/json")
                };
                req.Headers.TryAddWithoutValidation("authkey", cfg.ApiKey.Trim());
                using var res = await _http.SendAsync(req);
                return res.IsSuccessStatusCode ? (true, "") : (false, $"MSG91 HTTP {(int)res.StatusCode}.");
            }
            if (p == "twilio")
            {
                // Format: ApiKey = "ACCOUNT_SID:AUTH_TOKEN", SenderId = "+1XXXXXXXXXX"
                var parts = (cfg.ApiKey ?? "").Split(':', 2);
                if (parts.Length != 2 || string.IsNullOrWhiteSpace(cfg.SenderId))
                    return (false, "Twilio requires ApiKey='SID:AUTH_TOKEN' and SenderId='+1...'.");
                var url = $"https://api.twilio.com/2010-04-01/Accounts/{parts[0].Trim()}/Messages.json";
                using var req = new HttpRequestMessage(HttpMethod.Post, url)
                {
                    Content = new FormUrlEncodedContent(new[]
                    {
                        new KeyValuePair<string, string>("To", target),
                        new KeyValuePair<string, string>("From", cfg.SenderId.Trim()),
                        new KeyValuePair<string, string>("Body", $"{brand}: Your OTP is {code}. Valid 5 minutes.")
                    })
                };
                req.Headers.Authorization = new AuthenticationHeaderValue("Basic", Convert.ToBase64String(Encoding.ASCII.GetBytes($"{parts[0].Trim()}:{parts[1].Trim()}")));
                using var res = await _http.SendAsync(req);
                return res.IsSuccessStatusCode ? (true, "") : (false, $"Twilio HTTP {(int)res.StatusCode}.");
            }
            return (false, $"Unsupported OTP provider: {cfg.Provider}");
        }
        catch (Exception ex) { return (false, $"OTP gateway error: {ex.Message}"); }
    }

    private void PruneExpired(long nowMs)
    {
        if (_codes.Count > 200)
            foreach (var kv in _codes)
                if (nowMs > kv.Value.ExpiresAtMs) _codes.TryRemove(kv.Key, out _);
        if (_sendLimits.Count > 300)
            foreach (var kv in _sendLimits)
                if (nowMs - kv.Value.WindowStartMs > 120_000) _sendLimits.TryRemove(kv.Key, out _);
        if (_domainSessions.Count > 300)
            foreach (var kv in _domainSessions)
                if (kv.Value.ExpiresAt <= DateTime.UtcNow) _domainSessions.TryRemove(kv.Key, out _);
    }

    private static string Base32Encode(byte[] data)
    {
        const string alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        var sb = new StringBuilder();
        int buffer = 0, bitsLeft = 0;
        foreach (var b in data)
        {
            buffer = (buffer << 8) | b;
            bitsLeft += 8;
            while (bitsLeft >= 5)
            {
                sb.Append(alphabet[(buffer >> (bitsLeft - 5)) & 0x1F]);
                bitsLeft -= 5;
            }
        }
        if (bitsLeft > 0) sb.Append(alphabet[(buffer << (5 - bitsLeft)) & 0x1F]);
        return sb.ToString();
    }

    private static byte[] Base32Decode(string input)
    {
        const string alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        var clean = input.Trim().TrimEnd('=').ToUpperInvariant().Replace(" ", "");
        var outBytes = new List<byte>(clean.Length * 5 / 8);
        int buffer = 0, bitsLeft = 0;
        foreach (var c in clean)
        {
            int val = alphabet.IndexOf(c);
            if (val < 0) continue;
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8)
            {
                outBytes.Add((byte)((buffer >> (bitsLeft - 8)) & 0xFF));
                bitsLeft -= 8;
            }
        }
        return outBytes.ToArray();
    }
}

/// <summary>
/// Universal Online Payment Gateway service (Razorpay, Cashfree, PhonePe, Stripe, UPI).
/// Uses timing-safe HMAC-SHA256 verification and never exposes secret keys.
/// </summary>
public static class PaymentGatewayService
{
    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(10) };

    public static string ComputeHmacHex(string payload, string secret)
    {
        using var hmac = new HMACSHA256(Encoding.UTF8.GetBytes(secret));
        return Convert.ToHexString(hmac.ComputeHash(Encoding.UTF8.GetBytes(payload))).ToLowerInvariant();
    }

    public static bool VerifyRazorpayCheckoutSignature(string orderId, string paymentId, string signature, string keySecret)
    {
        if (string.IsNullOrWhiteSpace(orderId) || string.IsNullOrWhiteSpace(paymentId) ||
            string.IsNullOrWhiteSpace(signature) || string.IsNullOrWhiteSpace(keySecret))
            return false;
        var expected = ComputeHmacHex($"{orderId}|{paymentId}", keySecret);
        var actual = signature.Trim().ToLowerInvariant();
        if (expected.Length != actual.Length) return false;
        return CryptographicOperations.FixedTimeEquals(Encoding.ASCII.GetBytes(expected), Encoding.ASCII.GetBytes(actual));
    }

    public static bool VerifyWebhookSignature(string rawBody, string signatureHeader, string webhookSecret)
    {
        if (string.IsNullOrWhiteSpace(rawBody) || string.IsNullOrWhiteSpace(signatureHeader) || string.IsNullOrWhiteSpace(webhookSecret))
            return false;
        var expected = ComputeHmacHex(rawBody, webhookSecret);
        var actual = signatureHeader.Trim().ToLowerInvariant();
        if (expected.Length != actual.Length) return false;
        return CryptographicOperations.FixedTimeEquals(Encoding.ASCII.GetBytes(expected), Encoding.ASCII.GetBytes(actual));
    }

    public static List<string> ValidateEcosystemForOnline(RestaurantSettings s)
    {
        var errs = new List<string>();
        var eco = s.Ecosystem;
        if (!Uri.TryCreate(eco.PublicDomain, UriKind.Absolute, out var dom) || dom.Scheme != Uri.UriSchemeHttps)
            errs.Add("Public Domain / Cloudflare URL must be a valid https:// URL.");
        if (eco.RequireSyncApiKeyOnline && (eco.SyncApiKey ?? "").Trim().Length < 16)
            errs.Add("Sync API Key must be at least 16 characters when Online mode is enabled.");

        var pg = s.PaymentGateway;
        if (pg.Enabled && pg.Provider is "razorpay" or "cashfree" or "phonepe" or "stripe")
        {
            if (string.IsNullOrWhiteSpace(pg.KeyId)) errs.Add($"{pg.Provider} Key ID / App ID is required.");
            if (string.IsNullOrWhiteSpace(pg.KeySecret)) errs.Add($"{pg.Provider} Key Secret is required.");
        }
        else if (pg.Enabled && pg.Provider == "upi" && (string.IsNullOrWhiteSpace(s.UpiId) || !s.UpiId.Contains('@')))
        {
            errs.Add("Valid UPI ID (containing @) is required for UPI payment mode.");
        }

        var otp = s.Otp;
        if (otp.Enabled)
        {
            if (otp.Provider is "msg91" or "twilio" or "fast2sms" && string.IsNullOrWhiteSpace(otp.ApiKey))
                errs.Add($"OTP gateway API key is required for {otp.Provider}.");
            if (otp.Provider == "webhook" && (!Uri.TryCreate(otp.WebhookUrl, UriKind.Absolute, out var wu) || wu.Scheme != Uri.UriSchemeHttps))
                errs.Add("OTP Webhook URL must be a valid https:// URL.");
            if (otp.Provider == "totp" && string.IsNullOrWhiteSpace(otp.TotpSecret))
                errs.Add("TOTP Secret is required (click Generate TOTP Secret).");
        }
        return errs;
    }

    public static async Task<(bool Ok, string ProviderOrderId, string Error)> CreateRazorpayOrderAsync(
        PaymentGatewaySettings pg, decimal amountInr, string receiptId)
    {
        if (string.IsNullOrWhiteSpace(pg.KeyId) || string.IsNullOrWhiteSpace(pg.KeySecret))
            return (false, "", "Razorpay Key ID and Key Secret are required.");
        var paise = (long)Math.Round(amountInr * 100m, 0, MidpointRounding.AwayFromZero);
        if (paise < 100) return (false, "", "Amount must be at least ₹1.00.");

        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Post, "https://api.razorpay.com/v1/orders")
            {
                Content = new StringContent(JsonSerializer.Serialize(new
                {
                    amount = paise,
                    currency = string.IsNullOrWhiteSpace(pg.Currency) ? "INR" : pg.Currency,
                    receipt = receiptId[..Math.Min(receiptId.Length, 40)],
                    payment_capture = 1
                }), Encoding.UTF8, "application/json")
            };
            var creds = Convert.ToBase64String(Encoding.ASCII.GetBytes($"{pg.KeyId.Trim()}:{pg.KeySecret.Trim()}"));
            req.Headers.Authorization = new AuthenticationHeaderValue("Basic", creds);
            using var res = await Http.SendAsync(req);
            var body = await res.Content.ReadAsStringAsync();
            if (!res.IsSuccessStatusCode) return (false, "", $"Razorpay API HTTP {(int)res.StatusCode}: {body[..Math.Min(body.Length, 160)]}");
            using var doc = JsonDocument.Parse(body);
            var oid = doc.RootElement.TryGetProperty("id", out var p) ? p.GetString() ?? "" : "";
            return string.IsNullOrWhiteSpace(oid) ? (false, "", "Razorpay returned empty order id.") : (true, oid, "");
        }
        catch (Exception ex) { return (false, "", $"Razorpay error: {ex.Message}"); }
    }
}
