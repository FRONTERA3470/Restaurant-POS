using System.Collections.Concurrent;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Text.Json;

namespace UniversalPos;

public static class MasterServerHost
{
    private static readonly HashSet<string> InvalidGuestWords = new(StringComparer.OrdinalIgnoreCase)
    {
        "test","testing","tester","demo","sample","asdf","asdfg","asdfgh","asdfghj","asdfghjkl",
        "qwerty","qwert","qwer","zxcv","zxcvb","zxcvbn","hjkl","admin","owner","root","staff",
        "waiter","manager","user","guest","customer","anon","anonymous","unknown","none","null",
        "nil","nan","void","fake","dummy","spam","bot","abc","abcd","abcde","abcdef","xyz","xyzz",
        "aaa","bbb","ccc","ddd","xxx","zzz","na","ok","okay","hi","hello","hey","bye","yes","no",
        "me","myself","go","yo","ha","he","ab","xy","qq","xx","zz","aa","bb","cc","lol","lmao",
        "rofl","haha","hehe","bro","dude","sir","madam","bhai","yaar","name","noname","somebody",
        "someone","nobody","food","order","table","cabin","parcel","chicken","paneer","biryani",
        "momos","pizza","burger","chai","tea","coffee","water","free","bill","timepass","bakwas",
        "pagal","chutiya","madarchod","bhenchod","gandu","harami","kamina","fuck","shit","bitch",
        "asshole","bastard","dick","sex","porn","lodu","bsdk","bc","mc"
    };

    private static readonly string[] KeyboardMashSeqs =
    {
        "qwerty","qwer","wert","erty","rtyu","tyui","yuio","uiop",
        "asdfg","asdf","sdfg","dfgh","fghj","ghjk","hjkl",
        "zxcvb","zxcv","xcvb","cvbn","vbnm",
        "poiuyt","lkjhgf","mnbvcx","abcd","dcba","efgh","wxyz","bcdfg","ghjkl"
    };

    private static readonly HashSet<string> DummyMobileNumbers = new(StringComparer.Ordinal)
    {
        "9876543210","8765432109","9123456789","7894561230","9876501234","9999900000","9000000001","9876543211"
    };

    public static WebApplication BuildAndStart(string rootDir, int port, out string primaryWifiUrl, out RemoteTunnelService tunnel)
    {
        var builder = WebApplication.CreateBuilder(new WebApplicationOptions
        {
            ContentRootPath = rootDir
        });
        builder.Logging.ClearProviders();

        builder.WebHost.UseUrls($"http://0.0.0.0:{port}");
        builder.WebHost.ConfigureKestrel(k => k.Limits.MaxRequestBodySize = 20_000_000);

builder.Services.ConfigureHttpJsonOptions(options =>
{
    options.SerializerOptions.PropertyNamingPolicy = JsonNamingPolicy.CamelCase;
    options.SerializerOptions.PropertyNameCaseInsensitive = true;
});

var store = new DataStore(rootDir);
builder.Services.AddSingleton(store);
var tunnelSvc = new RemoteTunnelService(rootDir, port);
tunnel = tunnelSvc;
builder.Services.AddSingleton(tunnelSvc);
var otpSvc = new OtpService();
builder.Services.AddSingleton(otpSvc);

// Live tracker of phones syncing over Wi-Fi
var connectedDevices = new ConcurrentDictionary<string, ConnectedDeviceInfo>(StringComparer.OrdinalIgnoreCase);
long totalSyncRequests = 0;

// CSPRNG Admin session store (HttpOnly cookie) + brute-force throttle
var adminSessions = new ConcurrentDictionary<string, (string Name, DateTime ExpiresAt)>();
var adminLoginAttempts = new ConcurrentDictionary<string, (long WindowStartMs, int Fails)>(StringComparer.OrdinalIgnoreCase);
const string AdminCookieName = "bm_master_admin";
const string DomainOtpCookieName = "bm_domain_otp";

// Fast lock-free snapshot of ecosystem/domain rules for middleware
var ecoSnap = store.ReadAsync(d => new
{
    Mode = d.Settings.Ecosystem.Mode ?? "offline",
    AllowPublicQr = d.Settings.Ecosystem.AllowPublicQrOrders,
    RequireSyncKey = d.Settings.Ecosystem.RequireSyncApiKeyOnline,
    SyncApiKey = d.Settings.Ecosystem.SyncApiKey ?? "",
    AllowedHosts = (d.Settings.Ecosystem.AllowedDomains ?? "")
        .Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)
        .Select(h => h.ToLowerInvariant().Replace("https://", "").Replace("http://", "").TrimEnd('/'))
        .Where(h => h.Length > 0).ToHashSet(StringComparer.OrdinalIgnoreCase)
}).GetAwaiter().GetResult();

void RefreshEcoSnap(RestaurantSettings s)
{
    var eco = s.Ecosystem;
    var hosts = (eco.AllowedDomains ?? "")
        .Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)
        .Select(h => h.ToLowerInvariant().Replace("https://", "").Replace("http://", "").TrimEnd('/'))
        .Where(h => h.Length > 0).ToHashSet(StringComparer.OrdinalIgnoreCase);
    if (Uri.TryCreate(eco.PublicDomain, UriKind.Absolute, out var pubUri) && !string.IsNullOrWhiteSpace(pubUri.Host))
        hosts.Add(pubUri.Host.ToLowerInvariant());
    ecoSnap = new
    {
        Mode = (eco.Mode ?? "offline").Trim().ToLowerInvariant(),
        AllowPublicQr = eco.AllowPublicQrOrders,
        RequireSyncKey = eco.RequireSyncApiKeyOnline,
        SyncApiKey = eco.SyncApiKey ?? "",
        AllowedHosts = hosts
    };
}

static bool ValidateSyncApiKey(HttpContext ctx, string expectedKey)
{
    if (string.IsNullOrWhiteSpace(expectedKey)) return false;
    var provided = ctx.Request.Headers["X-BM-Sync-Key"].FirstOrDefault()?.Trim() ?? "";
    if (string.IsNullOrEmpty(provided))
    {
        var auth = ctx.Request.Headers["Authorization"].FirstOrDefault()?.Trim() ?? "";
        if (auth.StartsWith("Bearer ", StringComparison.OrdinalIgnoreCase))
            provided = auth["Bearer ".Length..].Trim();
    }
    if (provided.Length != expectedKey.Length) return false;
    return System.Security.Cryptography.CryptographicOperations.FixedTimeEquals(
        Encoding.UTF8.GetBytes(expectedKey), Encoding.UTF8.GetBytes(provided));
}

static bool IsSecretPlaceholder(string? v) => string.IsNullOrWhiteSpace(v) || v.Trim() is "***" or "••••••••";
RefreshEcoSnap(store.ReadAsync(d => d.Settings).GetAwaiter().GetResult());

void PruneAdminSessions()
{
    if (adminSessions.Count < 40) return;
    var now = DateTime.UtcNow;
    foreach (var kv in adminSessions)
        if (kv.Value.ExpiresAt <= now) adminSessions.TryRemove(kv.Key, out _);
}

bool IsAdminSession(HttpContext ctx, out string adminName)
{
    adminName = "";
    if (!ctx.Request.Cookies.TryGetValue(AdminCookieName, out var tok) || string.IsNullOrWhiteSpace(tok))
        return false;
    if (adminSessions.TryGetValue(tok, out var info))
    {
        if (info.ExpiresAt > DateTime.UtcNow) { adminName = info.Name; return true; }
        adminSessions.TryRemove(tok, out _);
    }
    return false;
}

static object SafeSettings(RestaurantSettings s) => new
{
    s.Name, s.HindiName, s.Tagline, s.Address, s.PlusCode, s.Phone, s.Gstin, s.Fssai,
    s.GstEnabledByDefault, s.CgstPercent, s.SgstPercent, s.AutoRoundOff,
    s.UpiId, s.UpiPayeeName, s.CabinHourlyRate, s.Printer,
    s.ReceiptFooter, s.ReceiptSubFooter, s.CurrencySymbol, s.SyncPort, s.SyncIntervalSeconds,
    s.PreferredWifiSsid, s.GuestWifiSsid, s.GuestWifiPassword, s.QrOrderBaseUrl, s.AutoStartMobileTunnel, s.MasterDeviceName,
    usingDefaultAdminPassword = AdminAuth.VerifyPassword(s.AdminPasswordHash, AdminAuth.DefaultPassword),
    ecosystem = new
    {
        mode = s.Ecosystem.Mode,
        publicDomain = s.Ecosystem.PublicDomain,
        allowedDomains = s.Ecosystem.AllowedDomains,
        allowPublicQrOrders = s.Ecosystem.AllowPublicQrOrders,
        requireSyncApiKeyOnline = s.Ecosystem.RequireSyncApiKeyOnline,
        hasSyncApiKey = !string.IsNullOrWhiteSpace(s.Ecosystem.SyncApiKey)
    },
    paymentGateway = new
    {
        enabled = s.PaymentGateway.Enabled,
        provider = s.PaymentGateway.Provider,
        currency = s.PaymentGateway.Currency,
        keyId = s.PaymentGateway.KeyId,
        hasKeySecret = !string.IsNullOrWhiteSpace(s.PaymentGateway.KeySecret),
        hasWebhookSecret = !string.IsNullOrWhiteSpace(s.PaymentGateway.WebhookSecret),
        requirePrepayForQr = s.PaymentGateway.RequirePrepayForQr
    },
    otp = new
    {
        enabled = s.Otp.Enabled,
        provider = s.Otp.Provider,
        requireOtpOnAdminLogin = s.Otp.RequireOtpOnAdminLogin,
        requireOtpOnStaffLogin = s.Otp.RequireOtpOnStaffLogin,
        requireOtpOnQrOrder = s.Otp.RequireOtpOnQrOrder,
        requireOtpOnDomainAccess = s.Otp.RequireOtpOnDomainAccess,
        firstMasterLoginCompleted = s.Otp.FirstMasterLoginCompleted,
        adminOtpMobile = s.Otp.AdminOtpMobile,
        adminOtpEmail = s.Otp.AdminOtpEmail,
        adminOtpChannel = s.Otp.AdminOtpChannel,
        senderId = s.Otp.SenderId,
        webhookUrl = s.Otp.WebhookUrl,
        smtpHost = s.Otp.SmtpHost,
        smtpPort = s.Otp.SmtpPort,
        smtpUser = s.Otp.SmtpUser,
        smtpFromEmail = s.Otp.SmtpFromEmail,
        smtpUseSsl = s.Otp.SmtpUseSsl,
        otpTtlSeconds = s.Otp.OtpTtlSeconds,
        recoveryCodesRemaining = s.Otp.RecoveryCodeHashes?.Count ?? 0,
        hasApiKey = !string.IsNullOrWhiteSpace(s.Otp.ApiKey),
        hasTotpSecret = !string.IsNullOrWhiteSpace(s.Otp.TotpSecret),
        hasSmtpPassword = !string.IsNullOrWhiteSpace(s.Otp.SmtpPassword)
    },
    branch = new
    {
        branchId = s.Branch.BranchId,
        branchName = s.Branch.BranchName,
        isCentralHub = s.Branch.IsCentralHub,
        centralHubUrl = s.Branch.CentralHubUrl,
        hasHubApiKey = !string.IsNullOrWhiteSpace(s.Branch.HubApiKey)
    },
    language = s.Language,
    dailyEmailEnabled = s.DailyEmailEnabled,
    dailyEmailRecipient = s.DailyEmailRecipient,
    dailyEmailHourIst = s.DailyEmailHourIst,
    hasBackupPassphrase = !string.IsNullOrWhiteSpace(s.BackupEncryptionPassphrase)
};

var app = builder.Build();

// Public Tunnel & Customer Extender Wi-Fi Security Guard:
// - Cloudflare Tunnel (4G/5G): allow ONLY GET /ping and POST /sync
// - External LAN IPs (customers on extender Wi-Fi & staff phones): allow ONLY /ping, /sync, /order, and /api/public/*
// - Loopback (PC Master Desktop UI on 127.0.0.1): full access to POS, Admin, Ledger, Staff, Expenses & Settings
var qrRateLimit = new ConcurrentDictionary<string, long>(StringComparer.OrdinalIgnoreCase);
var qrVerifyRateLimit = new ConcurrentDictionary<string, (long WindowStartMs, int Count)>(StringComparer.OrdinalIgnoreCase);
var qrStatusRateLimit = new ConcurrentDictionary<string, (long WindowStartMs, int Count)>(StringComparer.OrdinalIgnoreCase);
var kdsRateLimit = new ConcurrentDictionary<string, (long WindowStartMs, int Count)>(StringComparer.OrdinalIgnoreCase);
var hubRateLimit = new ConcurrentDictionary<string, (long WindowStartMs, int Count)>(StringComparer.OrdinalIgnoreCase);
var staffLoginAttempts = new ConcurrentDictionary<string, (long WindowStartMs, int Fails)>(StringComparer.OrdinalIgnoreCase);

static (bool Ok, string Normalized, string Error) ValidateGuestName(string? raw)
{
    var cleaned = SanitizeSingleLine(raw, 40);
    if (cleaned.Length < 2) return (false, "", "Please enter your real name (at least 2 letters).");
    if (cleaned.Length > 40) return (false, "", "Name must be 40 characters or fewer.");

    // Collapse repeated spaces
    var normSb = new StringBuilder(cleaned.Length);
    bool lastSpace = false;
    int letterCount = 0;
    foreach (var ch in cleaned)
    {
        if (char.IsWhiteSpace(ch))
        {
            if (!lastSpace) { normSb.Append(' '); lastSpace = true; }
            continue;
        }
        lastSpace = false;
        var cat = System.Globalization.CharUnicodeInfo.GetUnicodeCategory(ch);
        if (char.IsLetter(ch)) { letterCount++; normSb.Append(ch); }
        else if (cat is System.Globalization.UnicodeCategory.NonSpacingMark or System.Globalization.UnicodeCategory.SpacingCombiningMark)
            normSb.Append(ch); // Hindi / Devanagari matras
        else if (ch is '.' or '-' or '\'')
            normSb.Append(ch);
        else
            return (false, "", "Name can only contain letters (no numbers or symbols).");
    }
    var norm = normSb.ToString().Trim();
    if (letterCount < 2) return (false, "", "Please enter your real name (at least 2 letters).");

    var lowerFull = norm.ToLowerInvariant();
    if (lowerFull is "your name" or "my name" or "no name" or "full name" or "first name" or "last name" or "test user" or "fake name")
        return (false, "", "Please enter your actual name, not a placeholder.");

    // Reject 3+ identical consecutive characters (e.g. "aaa", "raaaahul", "hiiii")
    int run = 1;
    for (int i = 1; i < lowerFull.Length; i++)
    {
        if (char.IsLetter(lowerFull[i]) && lowerFull[i] == lowerFull[i - 1])
        {
            run++;
            if (run >= 3) return (false, "", "That doesn't look like a valid name. Please check spelling.");
        }
        else run = 1;
    }

    var words = norm.Split(new[] { ' ', '.', '-', '\'' }, StringSplitOptions.RemoveEmptyEntries);
    if (words.Length == 0) return (false, "", "Please enter your real name.");

    int validWords = 0;
    foreach (var w in words)
    {
        var wl = w.ToLowerInvariant();
        if (InvalidGuestWords.Contains(wl))
            return (false, "", $"\"{w}\" is not a valid name. Please enter your real name.");

        bool allAscii = wl.All(c => c is >= 'a' and <= 'z');
        if (allAscii)
        {
            // Keyboard mash sequence check
            foreach (var seq in KeyboardMashSeqs)
                if (wl.Contains(seq, StringComparison.Ordinal))
                    return (false, "", "That doesn't look like a real name. Please enter your real name.");

            // Repeated-pattern gibberish (e.g. "ababab", "hahaha")
            if (wl.Length >= 3 && wl.Distinct().Count() == 1)
                return (false, "", "That doesn't look like a real name. Please enter your real name.");
            if (wl.Length >= 6 && wl.Distinct().Count() <= 2)
                return (false, "", "That doesn't look like a real name. Please enter your real name.");

            // Vowel check for 4+ char ASCII words (blocks "ghjkl", "sdfgh", "bcdfg")
            if (wl.Length >= 4 && !wl.Any(c => "aeiouy".Contains(c)))
                return (false, "", "That doesn't look like a valid name. Please check spelling.");

            // 5+ consecutive consonants check (real Indian names max at 4 like "Lakshmi" kshm)
            int consRun = 0;
            foreach (var c in wl)
            {
                if (!"aeiouy".Contains(c))
                {
                    consRun++;
                    if (consRun >= 5) return (false, "", "That doesn't look like a valid name. Please check spelling.");
                }
                else consRun = 0;
            }
        }
        validWords++;
    }
    if (validWords == 0) return (false, "", "Please enter your real name.");
    return (true, norm, "");
}

static (bool Ok, string Normalized, string Digits10, string Error) ValidateIndianMobile(string? raw)
{
    if (string.IsNullOrWhiteSpace(raw)) return (false, "", "", "Please enter your 10-digit mobile number.");
    var trimmed = raw.Trim();
    if (trimmed.Length > 20) return (false, "", "", "Please enter a valid 10-digit Indian mobile number.");
    foreach (var ch in trimmed)
    {
        if (char.IsDigit(ch) || ch is ' ' or '-' or '+' or '(' or ')') continue;
        return (false, "", "", "Mobile number can only contain digits.");
    }
    var digits = new string(trimmed.Where(char.IsDigit).ToArray());
    if (digits.Length == 12 && digits.StartsWith("91", StringComparison.Ordinal))
        digits = digits[2..];
    else if (digits.Length == 11 && digits.StartsWith("0", StringComparison.Ordinal))
        digits = digits[1..];
    if (digits.Length != 10)
        return (false, "", "", "Enter a valid 10-digit mobile number after +91.");
    if (digits[0] is not ('6' or '7' or '8' or '9'))
        return (false, "", "", "Indian mobile numbers must start with 6, 7, 8, or 9.");
    if (DummyMobileNumbers.Contains(digits))
        return (false, "", "", "Please enter your real mobile number (test numbers are blocked).");
    if (digits.Distinct().Count() <= 2)
        return (false, "", "", "Please enter a valid mobile number (repeated digits blocked).");

    // Block 6+ identical consecutive digits
    int sameRun = 1;
    for (int i = 1; i < digits.Length; i++)
    {
        if (digits[i] == digits[i - 1])
        {
            sameRun++;
            if (sameRun >= 6) return (false, "", "", "Please enter a valid mobile number (repeated digits blocked).");
        }
        else sameRun = 1;
    }

    // Block 7+ strictly ascending or descending sequential digits (including 9→0 wrap-around like 6789012345)
    int ascRun = 1, descRun = 1;
    for (int i = 1; i < digits.Length; i++)
    {
        int step = (digits[i] - digits[i - 1] + 10) % 10;
        ascRun = step == 1 ? ascRun + 1 : 1;
        descRun = step == 9 ? descRun + 1 : 1;
        if (ascRun >= 7 || descRun >= 7)
            return (false, "", "", "Please enter a valid mobile number (sequential digits blocked).");
    }

    return (true, $"+91 {digits}", digits, "");
}

static string SanitizeSingleLine(string? input, int maxLen)
{
    if (string.IsNullOrWhiteSpace(input)) return "";
    var sb = new StringBuilder(Math.Min(input.Length, maxLen));
    foreach (var ch in input.Trim())
    {
        if (ch < 0x20 || ch == 0x7F) { if (ch is '\r' or '\n' or '\t') sb.Append(' '); continue; }
        sb.Append(ch);
        if (sb.Length >= maxLen) break;
    }
    return sb.ToString().Trim();
}

static string ClientIpKey(HttpContext ctx)
{
    var ip = ctx.Connection.RemoteIpAddress;
    if (ip is null) return "lan";
    return ip.IsIPv4MappedToIPv6 ? ip.MapToIPv4().ToString() : ip.ToString();
}

static void PruneRateLimits(ConcurrentDictionary<string, long> rl, long nowMs)
{
    if (rl.Count < 200) return;
    var cutoff = nowMs - 120_000;
    foreach (var kv in rl)
        if (kv.Value < cutoff) rl.TryRemove(kv.Key, out _);
    if (rl.Count > 5000)
    {
        var tight = nowMs - 10_000;
        foreach (var kv in rl)
            if (kv.Value < tight) rl.TryRemove(kv.Key, out _);
    }
}

app.Use(async (ctx, next) =>
{
    // Inspect RAW wire target BEFORE Kestrel normalizes ../ or %2e%2e or //
    var rawTarget = ctx.Features.Get<Microsoft.AspNetCore.Http.Features.IHttpRequestFeature>()?.RawTarget ?? (ctx.Request.Path.Value ?? "");
    var qIdx = rawTarget.IndexOf('?');
    var rawTargetPath = (qIdx >= 0 ? rawTarget[..qIdx] : rawTarget).ToLowerInvariant();
    var decodedLower = (ctx.Request.Path.Value ?? "").ToLowerInvariant();
    static bool HasBadPath(string s) =>
        s.Contains("..") || s.Contains('\\') || s.Contains('\0') ||
        s.Contains("%2e") || s.Contains("%2f") || s.Contains("%5c") || s.Contains("%00") ||
        s.Contains("//");
    if (HasBadPath(rawTargetPath) || HasBadPath(decodedLower))
    {
        ctx.Response.StatusCode = StatusCodes.Status400BadRequest;
        await ctx.Response.WriteAsJsonAsync(new { error = "Invalid request path." });
        return;
    }
    var path = decodedLower.TrimEnd('/');
    var method = ctx.Request.Method.ToUpperInvariant();

    var reqHost = ctx.Request.Host.Host.ToLowerInvariant();
    var snapEco = ecoSnap;
    var viaPublicTunnel = ctx.Request.Headers.ContainsKey("CF-Connecting-IP") ||
                          ctx.Request.Headers.ContainsKey("X-Forwarded-For") ||
                          reqHost.EndsWith(".trycloudflare.com", StringComparison.OrdinalIgnoreCase) ||
                          (snapEco.AllowedHosts.Count > 0 && snapEco.AllowedHosts.Contains(reqHost));
    var isPublicQrRoute = path == "/order" || path == "/order.html" || path.StartsWith("/api/public/");
    var isWebhookRoute = path.StartsWith("/api/webhooks/");
    if (viaPublicTunnel)
    {
        var isOnlineMode = snapEco.Mode == "online";
        var allowedTunnel = (path == "/ping" && method == "GET") ||
                            (path == "/sync" && method == "POST") ||
                            (isOnlineMode && isWebhookRoute && method == "POST") ||
                            (isOnlineMode && snapEco.AllowPublicQr &&
                                ((path is "/order" or "/order.html" && method == "GET") ||
                                 (path.StartsWith("/api/public/") && method is "GET" or "POST")));
        if (!allowedTunnel)
        {
            ctx.Response.StatusCode = StatusCodes.Status403Forbidden;
            var msg = isOnlineMode
                ? "Staff/Admin POS routes are never exposed over public tunnels or domains."
                : "Offline mode: only GET /ping and POST /sync are allowed over the tunnel. Switch to Online mode in Settings to accept public QR orders or webhooks.";
            await ctx.Response.WriteAsJsonAsync(new { error = msg });
            return;
        }
        ctx.Response.Headers["X-Content-Type-Options"] = "nosniff";
        ctx.Response.Headers["X-Frame-Options"] = "DENY";
        ctx.Response.Headers["Referrer-Policy"] = "no-referrer";
        if (isPublicQrRoute)
        {
            ctx.Response.Headers["Permissions-Policy"] = "camera=(), microphone=(), geolocation=()";
            if (path is "/order" or "/order.html")
            {
                ctx.Response.Headers["Cache-Control"] = "no-cache";
                ctx.Response.Headers["Content-Security-Policy"] =
                    "default-src 'self'; script-src 'self' 'unsafe-inline' https://checkout.razorpay.com; style-src 'self' 'unsafe-inline'; img-src 'self' data: https:; connect-src 'self' https://api.razorpay.com https://checkout.razorpay.com; frame-src https://api.razorpay.com https://checkout.razorpay.com; frame-ancestors 'none'; base-uri 'none'; form-action 'none'";
            }
            if (path.StartsWith("/api/public/") || path.StartsWith("/api/kitchen/") || path == "/api/hub/branch-summary")
            {
                var maxBodyFeat = ctx.Features.Get<Microsoft.AspNetCore.Http.Features.IHttpMaxRequestBodySizeFeature>();
                if (maxBodyFeat is not null && !maxBodyFeat.IsReadOnly) maxBodyFeat.MaxRequestBodySize = 16_384;
            }
        }
        await next();
        return;
    }

    var remoteIp = ctx.Connection.RemoteIpAddress;
    var isLoopback = remoteIp is null || IPAddress.IsLoopback(remoteIp) ||
                     (remoteIp.IsIPv4MappedToIPv6 && IPAddress.IsLoopback(remoteIp.MapToIPv4()));

    ctx.Response.Headers["X-Content-Type-Options"] = "nosniff";
    ctx.Response.Headers["X-Frame-Options"] = "DENY";
    ctx.Response.Headers["Referrer-Policy"] = "no-referrer";
    if (path.StartsWith("/api/public/") || path.StartsWith("/api/kitchen/") || path == "/api/hub/branch-summary")
    {
        var maxBodyFeat = ctx.Features.Get<Microsoft.AspNetCore.Http.Features.IHttpMaxRequestBodySizeFeature>();
        if (maxBodyFeat is not null && !maxBodyFeat.IsReadOnly)
            maxBodyFeat.MaxRequestBodySize = 16_384;
    }
    if (isPublicQrRoute)
    {
        // Strict browser & framing isolation for public guest ordering routes
        ctx.Response.Headers["Permissions-Policy"] = "camera=(), microphone=(), geolocation=()";
        if (path == "/order" || path == "/order.html")
        {
            ctx.Response.Headers["Cache-Control"] = "no-cache";
            ctx.Response.Headers["Content-Security-Policy"] =
                "default-src 'self'; script-src 'self' 'unsafe-inline' https://checkout.razorpay.com; style-src 'self' 'unsafe-inline'; img-src 'self' data: https:; connect-src 'self' https://api.razorpay.com https://checkout.razorpay.com; frame-src https://api.razorpay.com https://checkout.razorpay.com; frame-ancestors 'none'; base-uri 'none'; form-action 'none'";
        }
        if (path.StartsWith("/api/public/order-status/"))
            ctx.Response.Headers["Cache-Control"] = "no-store";
        else if (path == "/api/public/menu" || path == "/api/public/menu-version")
            ctx.Response.Headers["Cache-Control"] = "no-cache";
    }

    if (!isLoopback)
    {
        var allowedLan = (path == "/ping" && method == "GET") ||
                         (path == "/sync" && method == "POST") ||
                         (isWebhookRoute && method == "POST") ||
                         (path == "/api/hub/branch-summary" && method == "POST") ||
                         (path == "/kitchen" && method == "GET") ||
                         (path == "/api/kitchen/orders" && method == "GET") ||
                         (path.StartsWith("/api/kitchen/orders/") && method == "POST") ||
                         (path.StartsWith("/receipt/") && method == "GET") ||
                         (path == "/api/auth/status" && method == "GET") ||
                         (path == "/api/auth/staff-otp/send" && method == "POST") ||
                         (path == "/api/auth/login-user" && method == "POST") ||
                         (path is "/order" or "/order.html" && method == "GET") ||
                         (path.StartsWith("/api/public/") && method is "GET" or "POST");
        if (!allowedLan)
        {
            if ((path == "" || path == "/index.html") && method == "GET")
            {
                ctx.Response.Redirect("/order");
                return;
            }
            ctx.Response.StatusCode = StatusCodes.Status403Forbidden;
            await ctx.Response.WriteAsJsonAsync(new { error = "Staff/Admin POS is restricted to the PC Master counter." });
            return;
        }
    }
    await next();
});

// Server-side RBAC guard for Admin-only endpoints
app.Use(async (ctx, next) =>
{
    var p = (ctx.Request.Path.Value ?? "").ToLowerInvariant();
    while (p.Contains("//")) p = p.Replace("//", "/");
    p = p.TrimEnd('/');
    var m = ctx.Request.Method.ToUpperInvariant();
    bool requiresAdmin =
        p == "/api/admin/change-password" ||
        p == "/api/pos/otp/generate-totp" ||
        p == "/api/pos/auth/recovery-codes/generate" ||
        p == "/api/pos/ecosystem/validate" ||
        p == "/api/pos/audit" ||
        p == "/api/pos/audit/verify" ||
        p == "/api/hub/summary" ||
        p == "/api/pos/backup/encrypted" ||
        p == "/api/pos/reports/email-daily" ||
        (p == "/api/pos/settings" && m == "PUT") ||
        (p == "/api/pos/backup" && m == "GET") ||
        (p == "/api/pos/restore" && m == "POST") ||
        (p.StartsWith("/api/pos/menu/") && m is "POST" or "PUT" or "DELETE") ||
        (p.StartsWith("/api/pos/categories") && m is "POST" or "PUT" or "DELETE") ||
        (p == "/api/pos/catalog/push" && m == "POST") ||
        (p == "/api/pos/web-menu/push" && m == "POST") ||
        (p == "/api/pos/upi/push" && m == "POST") ||
        (p.StartsWith("/api/pos/spaces") && m is "POST" or "PUT" or "DELETE") ||
        (p.StartsWith("/api/pos/bills/") && (p.EndsWith("/cancel") || p.EndsWith("/restore") || m == "PUT")) ||
        (p.StartsWith("/api/pos/expenses/") && m == "DELETE") ||
        (p.StartsWith("/api/pos/staff") && !p.StartsWith("/api/pos/staff-advances") && m is "POST" or "PUT" or "DELETE") ||
        (p.StartsWith("/api/pos/staff-advances/") && m == "DELETE");

    if (requiresAdmin && !IsAdminSession(ctx, out _))
    {
        ctx.Response.StatusCode = StatusCodes.Status403Forbidden;
        await ctx.Response.WriteAsJsonAsync(new { error = "Admin password login required for this action.", adminRequired = true });
        return;
    }
    await next();
});

static List<object> GetLocalIpUrls(int listenPort)
{
    var list = new List<object>();
    try
    {
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                continue;
            foreach (var addr in ni.GetIPProperties().UnicastAddresses)
            {
                if (addr.Address.AddressFamily != AddressFamily.InterNetwork || IPAddress.IsLoopback(addr.Address))
                    continue;
                var ip = addr.Address.ToString();
                if (ip.StartsWith("169.254.")) continue; // skip APIPA
                var isVirtual = ni.Name.StartsWith("Local Area Connection*", StringComparison.OrdinalIgnoreCase) ||
                                ni.Description.Contains("Virtual", StringComparison.OrdinalIgnoreCase) ||
                                ip.StartsWith("192.168.137.");
                var isPrimaryWifi = !isVirtual && (
                                    ni.NetworkInterfaceType == NetworkInterfaceType.Wireless80211 ||
                                    ni.Name.Contains("WiFi", StringComparison.OrdinalIgnoreCase) ||
                                    ni.Name.Contains("Wi-Fi", StringComparison.OrdinalIgnoreCase));
                list.Add(new
                {
                    name = isVirtual ? $"{ni.Name} (Hotspot)" : ni.Name,
                    ip,
                    url = $"http://{ip}:{listenPort}",
                    isPrimary = isPrimaryWifi,
                    priority = isPrimaryWifi ? 0 : (!isVirtual ? 1 : 2)
                });
            }
        }
    }
    catch { }
    return list
        .OrderBy(x => (int)x.GetType().GetProperty("priority")!.GetValue(x)!)
        .ThenBy(x => x.GetType().GetProperty("ip")!.GetValue(x)?.ToString())
        .ToList();
}

static string PrimaryWifiUrl(int listenPort)
{
    var ips = GetLocalIpUrls(listenPort);
    if (ips.Count == 0) return $"http://localhost:{listenPort}";
    return ips[0].GetType().GetProperty("url")!.GetValue(ips[0])!.ToString()!;
}

static (string Ssid, string Signal, string Radio, string Gateway) GetWifiMeta()
{
    string ssid = "", signal = "", radio = "", gw = "";
    try
    {
        var psi = new System.Diagnostics.ProcessStartInfo
        {
            FileName = "netsh",
            Arguments = "wlan show interfaces",
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true
        };
        using var p = System.Diagnostics.Process.Start(psi);
        if (p is not null)
        {
            var txt = p.StandardOutput.ReadToEnd();
            p.WaitForExit(1500);
            foreach (var raw in txt.Split('\n'))
            {
                var line = raw.Trim();
                if (line.StartsWith("SSID", StringComparison.OrdinalIgnoreCase) && !line.StartsWith("BSSID", StringComparison.OrdinalIgnoreCase))
                    ssid = line.Split(':', 2).ElementAtOrDefault(1)?.Trim() ?? "";
                else if (line.StartsWith("Signal", StringComparison.OrdinalIgnoreCase))
                    signal = line.Split(':', 2).ElementAtOrDefault(1)?.Trim() ?? "";
                else if (line.StartsWith("Radio type", StringComparison.OrdinalIgnoreCase))
                    radio = line.Split(':', 2).ElementAtOrDefault(1)?.Trim() ?? "";
            }
        }
    }
    catch { }
    try
    {
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
            if (ni.Name.StartsWith("Local Area Connection*", StringComparison.OrdinalIgnoreCase)) continue;
            var g = ni.GetIPProperties().GatewayAddresses.FirstOrDefault(x => x.Address.AddressFamily == AddressFamily.InterNetwork);
            if (g is not null && !IPAddress.IsLoopback(g.Address)) { gw = g.Address.ToString(); break; }
        }
    }
    catch { }
    return (ssid, signal, radio, gw);
}

static List<object> GetLanArpDevices()
{
    var list = new List<object>();
    try
    {
        var psi = new System.Diagnostics.ProcessStartInfo
        {
            FileName = "arp",
            Arguments = "-a",
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true
        };
        using var p = System.Diagnostics.Process.Start(psi);
        if (p is not null)
        {
            var txt = p.StandardOutput.ReadToEnd();
            p.WaitForExit(1500);
            foreach (var raw in txt.Split('\n'))
            {
                var parts = raw.Trim().Split(' ', StringSplitOptions.RemoveEmptyEntries);
                if (parts.Length >= 3 && parts[2].Equals("dynamic", StringComparison.OrdinalIgnoreCase))
                {
                    var ip = parts[0];
                    if (ip.StartsWith("192.168.") || ip.StartsWith("10.") || ip.StartsWith("172."))
                        list.Add(new { ip, mac = parts[1].ToUpperInvariant() });
                }
            }
        }
    }
    catch { }
    return list;
}

static object BuildServerInfo(int listenPort, DataStore db, RemoteTunnelService tunnel, ConcurrentDictionary<string, ConnectedDeviceInfo> devices, long syncCount)
{
    var urls = GetLocalIpUrls(listenPort);
    var wifi = GetWifiMeta();
    return new
    {
        app = "My Restaurant Master POS",
        version = "2.4.2",
        machineName = Environment.MachineName,
        port = listenPort,
        primaryUrl = urls.Count > 0 ? urls[0].GetType().GetProperty("url")!.GetValue(urls[0])!.ToString() : $"http://localhost:{listenPort}",
        urls,
        wifiSsid = wifi.Ssid,
        wifiSignal = wifi.Signal,
        wifiRadio = wifi.Radio,
        gatewayIp = wifi.Gateway,
        tunnel = tunnel.GetStatus(),
        changeSeq = db.ChangeSeq,
        totalSyncRequests = Interlocked.Read(ref syncCount),
        connectedDevices = devices.Values.OrderByDescending(d => d.LastSyncMs).ToList(),
        hardware = EscPosPrinter.DetectHardware()
    };
}

static List<(string Iso, string Label, string Weekday)> LastDaysIst(int days)
{
    var list = new List<(string, string, string)>();
    var today = EscPosPrinter.ToIst(DateTime.UtcNow).Date;
    for (int i = 0; i < days; i++)
    {
        var d = today.AddDays(-i);
        var lbl = i == 0 ? "Today" : (i == 1 ? "Yesterday" : d.ToString("dd MMM"));
        list.Add((d.ToString("yyyy-MM-dd"), lbl, d.ToString("ddd")));
    }
    return list;
}

static string IstDateIso(long ms) => EscPosPrinter.ToIstMs(ms).ToString("yyyy-MM-dd");
static string CsvEsc(string? s)
{
    var v = s ?? "";
    if (v.Length > 0 && (v[0] is '=' or '+' or '-' or '@' or '\t' or '\r'))
        v = "'" + v; // prevent Excel/Sheets CSV formula injection
    return "\"" + v.Replace("\"", "\"\"") + "\"";
}

// ==================== WI-FI MASTER SYNC ENDPOINTS (Android SyncManager.kt) ====================
app.MapGet("/ping", () => Results.Ok(new
{
    ok = true,
    app = "UniversalRestaurantPOS",
    version = "2.5.0",
    ecosystemMode = ecoSnap.Mode,
    host = Environment.MachineName,
    url = PrimaryWifiUrl(port),
    time = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
}));

app.MapPost("/sync", async (HttpContext ctx, DataStore db) =>
{
    try
    {
        var curEco = ecoSnap;
        if (curEco.Mode == "online" && curEco.RequireSyncKey && !ValidateSyncApiKey(ctx, curEco.SyncApiKey))
            return Results.Json(new { error = "Valid Sync API Key required in Online mode (X-BM-Sync-Key or Bearer token)." }, statusCode: 401);

        using var sr = new StreamReader(ctx.Request.Body, Encoding.UTF8);
        var payload = await sr.ReadToEndAsync();
        if (string.IsNullOrWhiteSpace(payload))
            return Results.BadRequest(new { error = "Empty sync payload." });

        var (mergedJson, rBills, rOrders, rExp, rDevices, rStaff) = await db.SyncWithAndroidJsonAsync(payload);
        Interlocked.Increment(ref totalSyncRequests);

        var remoteIp = ctx.Connection.RemoteIpAddress?.MapToIPv4().ToString() ?? "unknown";
        var hdrDev = ctx.Request.Headers["X-INV-Device"].FirstOrDefault()?.Trim() ?? "";
        var hdrStaff = ctx.Request.Headers["X-INV-Staff"].FirstOrDefault()?.Trim() ?? "";
        var devLabel = !string.IsNullOrWhiteSpace(hdrDev)
            ? hdrDev
            : (rDevices.FirstOrDefault(x => !x.Contains("PC Master", StringComparison.OrdinalIgnoreCase)) ?? $"Android ({remoteIp})");
        var staffList = !string.IsNullOrWhiteSpace(hdrStaff)
            ? new List<string> { hdrStaff }
            : rStaff.Take(2).ToList();
        var key = !string.IsNullOrWhiteSpace(hdrDev) ? $"{hdrDev}|{remoteIp}" : remoteIp;

        connectedDevices.AddOrUpdate(key,
            _ => new ConnectedDeviceInfo
            {
                DeviceKey = key,
                DeviceName = devLabel,
                RemoteIp = remoteIp,
                StaffNames = staffList,
                LastSyncMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                SyncCount = 1,
                BillsFromDevice = rBills,
                OpenOrdersFromDevice = rOrders,
                ExpensesFromDevice = rExp
            },
            (_, existing) =>
            {
                existing.DeviceName = devLabel;
                existing.RemoteIp = remoteIp;
                if (!string.IsNullOrWhiteSpace(hdrStaff))
                    existing.StaffNames = new List<string> { hdrStaff };
                else
                    existing.StaffNames = existing.StaffNames.Union(staffList, StringComparer.OrdinalIgnoreCase).Take(4).ToList();
                existing.LastSyncMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                existing.SyncCount++;
                existing.BillsFromDevice = rBills;
                existing.OpenOrdersFromDevice = rOrders;
                existing.ExpensesFromDevice = rExp;
                return existing;
            });

        return Results.Content(mergedJson, "application/json; charset=utf-8");
    }
    catch (Exception ex)
    {
        return Results.BadRequest(new { error = ex.Message });
    }
});

// ==================== MASTER DESKTOP POS FRONTEND (EMBEDDED IN SINGLE EXE) ====================
var embeddedAsm = Assembly.GetExecutingAssembly();
var embeddedMap = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
foreach (var rn in embeddedAsm.GetManifestResourceNames())
{
    if (rn.StartsWith("wwwroot", StringComparison.OrdinalIgnoreCase))
    {
        var norm = rn.Replace('\\', '/');
        if (norm.StartsWith("wwwroot/", StringComparison.OrdinalIgnoreCase))
            embeddedMap[norm["wwwroot/".Length..]] = rn;
    }
}

app.Use(async (ctx, next) =>
{
    if (HttpMethods.IsGet(ctx.Request.Method) || HttpMethods.IsHead(ctx.Request.Method))
    {
        var reqPath = (ctx.Request.Path.Value ?? "/").TrimStart('/');
        if (string.IsNullOrEmpty(reqPath)) reqPath = "index.html";
        if (embeddedMap.TryGetValue(reqPath, out var resName))
        {
            var ext = Path.GetExtension(reqPath).ToLowerInvariant();
            ctx.Response.ContentType = ext switch
            {
                ".html" => "text/html; charset=utf-8",
                ".css" => "text/css; charset=utf-8",
                ".js" => "application/javascript; charset=utf-8",
                ".json" => "application/json; charset=utf-8",
                ".svg" => "image/svg+xml",
                ".png" => "image/png",
                ".jpg" or ".jpeg" => "image/jpeg",
                ".ico" => "image/x-icon",
                _ => "application/octet-stream"
            };
            using var stream = embeddedAsm.GetManifestResourceStream(resName);
            if (stream is not null)
            {
                await stream.CopyToAsync(ctx.Response.Body);
                return;
            }
        }
    }
    await next();
});
app.MapGet("/pos", () => Results.Redirect("/"));
app.MapGet("/billing", () => Results.Redirect("/"));

// ==================== AUTH ENDPOINTS (ADMIN PASSWORD / STAFF & MASTER OTP) ====================
app.MapGet("/api/auth/status", async (HttpContext ctx, DataStore db) =>
{
    var isAdmin = IsAdminSession(ctx, out var adminName);
    var info = await db.ReadAsync(d =>
    {
        var o = d.Settings.Otp;
        var chans = OtpService.AvailableAdminChannels(o);
        return new
        {
            usingDef = AdminAuth.VerifyPassword(d.Settings.AdminPasswordHash, AdminAuth.DefaultPassword),
            firstMasterLoginDone = o.FirstMasterLoginCompleted,
            adminOtpRequired = OtpService.IsAdminOtpRequired(o),
            adminOtpChannels = chans,
            adminOtpMobileMasked = OtpService.MaskTarget(o.AdminOtpMobile),
            adminOtpEmailMasked = OtpService.MaskTarget(o.AdminOtpEmail),
            staffOtpRequired = o.Enabled && o.RequireOtpOnStaffLogin,
            staffOtpProvider = o.Provider,
            otpProvider = o.Provider
        };
    });
    return Results.Ok(new
    {
        isAdmin,
        adminName,
        usingDefaultAdminPassword = info.usingDef,
        firstMasterLoginDone = info.firstMasterLoginDone,
        otpRequired = info.adminOtpRequired,
        adminOtpRequired = info.adminOtpRequired,
        adminOtpChannels = info.adminOtpChannels,
        adminOtpMobileMasked = info.adminOtpMobileMasked,
        adminOtpEmailMasked = info.adminOtpEmailMasked,
        staffOtpRequired = info.staffOtpRequired,
        staffOtpProvider = info.staffOtpProvider,
        otpProvider = info.otpProvider
    });
});

app.MapPost("/api/auth/otp/send", async (OtpSendRequest req, HttpContext ctx, DataStore db) =>
{
    var settings = await db.ReadAsync(d => d.Settings);
    var o = settings.Otp;
    var chans = OtpService.AvailableAdminChannels(o);
    if (chans.Count == 0)
        return Results.BadRequest(new { ok = false, error = "No Master mobile number, email, or TOTP secret is configured yet." });

    var ch = (req.Channel ?? o.AdminOtpChannel ?? "auto").Trim().ToLowerInvariant();
    if (ch == "auto" || !chans.Contains(ch)) ch = chans[0];
    var target = ch switch
    {
        "email" => o.AdminOtpEmail,
        "mobile" => o.AdminOtpMobile,
        _ => "admin"
    };
    var res = await otpSvc.SendOtpAsync("admin", target, ClientIpKey(ctx), settings, allowDevCodeEcho: false, channel: ch);
    return Results.Json(new { ok = res.Ok, channel = ch, targetMasked = OtpService.MaskTarget(target), message = res.Message }, statusCode: res.StatusCode);
});

app.MapPost("/api/auth/staff-otp/send", async (OtpSendRequest req, HttpContext ctx, DataStore db) =>
{
    var settings = await db.ReadAsync(d => d.Settings);
    if (!settings.Otp.Enabled || !settings.Otp.RequireOtpOnStaffLogin)
        return Results.BadRequest(new { ok = false, error = "Staff OTP verification is not enabled." });

    var staffNameQ = (req.Name ?? "").Trim();
    var typedTarget = (req.Target ?? "").Trim();
    var matchedStaff = await db.ReadAsync(d =>
        d.Staff.FirstOrDefault(s => s.Active && !string.IsNullOrWhiteSpace(staffNameQ) && s.Name.Equals(staffNameQ, StringComparison.OrdinalIgnoreCase)));

    var requestedCh = (req.Channel ?? "auto").Trim().ToLowerInvariant();
    string resolvedTarget = "";
    string resolvedChannel = "";
    if (matchedStaff is not null)
    {
        if (requestedCh == "email" && !string.IsNullOrWhiteSpace(matchedStaff.Email)) { resolvedTarget = matchedStaff.Email; resolvedChannel = "email"; }
        else if (requestedCh == "mobile" && !string.IsNullOrWhiteSpace(matchedStaff.Phone)) { resolvedTarget = matchedStaff.Phone; resolvedChannel = "mobile"; }
        else if (!string.IsNullOrWhiteSpace(matchedStaff.Phone)) { resolvedTarget = matchedStaff.Phone; resolvedChannel = "mobile"; }
        else if (!string.IsNullOrWhiteSpace(matchedStaff.Email)) { resolvedTarget = matchedStaff.Email; resolvedChannel = "email"; }
    }
    if (string.IsNullOrWhiteSpace(resolvedTarget))
    {
        if (OtpService.IsValidEmail(typedTarget)) { resolvedTarget = typedTarget; resolvedChannel = "email"; }
        else
        {
            var pc = ValidateIndianMobile(typedTarget);
            if (!pc.Ok) return Results.BadRequest(new { ok = false, error = "Enter a valid staff 10-digit mobile number or email address." });
            resolvedTarget = pc.Normalized; resolvedChannel = "mobile";
        }
    }

    var res = await otpSvc.SendOtpAsync("staff", resolvedTarget, ClientIpKey(ctx), settings, allowDevCodeEcho: false, channel: resolvedChannel);
    return Results.Json(new { ok = res.Ok, channel = resolvedChannel, targetMasked = OtpService.MaskTarget(resolvedTarget), message = res.Message }, statusCode: res.StatusCode);
});

app.MapPost("/api/auth/login-admin", async (AdminLoginRequest req, HttpContext ctx, DataStore db) =>
{
    var ip = ClientIpKey(ctx);
    var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    if (adminLoginAttempts.Count > 200)
    {
        foreach (var kv in adminLoginAttempts)
            if (nowMs - kv.Value.WindowStartMs > 120_000) adminLoginAttempts.TryRemove(kv.Key, out _);
    }
    if (adminLoginAttempts.TryGetValue(ip, out var att) && nowMs - att.WindowStartMs <= 60_000 && att.Fails >= 8)
        return Results.Json(new { ok = false, error = "Too many wrong password attempts. Wait 1 minute and try again." }, statusCode: 429);

    var authSettings = await db.ReadAsync(d => d.Settings);
    var hash = authSettings.AdminPasswordHash;
    if (!AdminAuth.VerifyPassword(hash, req.Password ?? ""))
    {
        adminLoginAttempts.AddOrUpdate(ip, _ => (nowMs, 1),
            (_, prev) => nowMs - prev.WindowStartMs > 60_000 ? (nowMs, 1) : (prev.WindowStartMs, prev.Fails + 1));
        return Results.Json(new { ok = false, error = "Incorrect Admin password." }, statusCode: 401);
    }

    var oCfg = authSettings.Otp;
    var otpRequiredNow = OtpService.IsAdminOtpRequired(oCfg);
    var usedRecoveryCode = false;
    if (otpRequiredNow)
    {
        if (!string.IsNullOrWhiteSpace(req.RecoveryCode))
        {
            usedRecoveryCode = await db.WriteAsync(d => AdvancedFeatures.ConsumeRecoveryCode(d.Settings.Otp.RecoveryCodeHashes, req.RecoveryCode));
            if (!usedRecoveryCode)
                return Results.Json(new { ok = false, otpRequired = true, error = "Invalid or already used recovery code." }, statusCode: 401);
        }
        else
        {
            var chans = OtpService.AvailableAdminChannels(oCfg);
            var ch = (req.OtpChannel ?? oCfg.AdminOtpChannel ?? "auto").Trim().ToLowerInvariant();
            if (ch == "auto" || !chans.Contains(ch)) ch = chans[0];
            var target = ch switch
            {
                "email" => oCfg.AdminOtpEmail,
                "mobile" => oCfg.AdminOtpMobile,
                _ => "admin"
            };
            var otpCheck = otpSvc.VerifyOtp("admin", target, req.OtpCode ?? "", oCfg, channel: ch);
            if (!otpCheck.Ok)
            {
                adminLoginAttempts.AddOrUpdate(ip, _ => (nowMs, 1),
                    (_, prev) => nowMs - prev.WindowStartMs > 60_000 ? (nowMs, 1) : (prev.WindowStartMs, prev.Fails + 1));
                return Results.Json(new { ok = false, otpRequired = true, channel = ch, targetMasked = OtpService.MaskTarget(target), error = otpCheck.Message }, statusCode: otpCheck.StatusCode);
            }
        }
    }
    adminLoginAttempts.TryRemove(ip, out _);
    PruneAdminSessions();

    var isFirstMasterLogin = !oCfg.FirstMasterLoginCompleted;
    var name = SanitizeSingleLine(string.IsNullOrWhiteSpace(req.Name) ? "Admin" : req.Name, 40);
    await db.WriteAsync(d =>
    {
        d.Settings.Otp.FirstMasterLoginCompleted = true;
        var devName = d.Settings.MasterDeviceName;
        var key = $"{devName}|{name}";
        d.LoggedDevices.RemoveAll(x => string.Equals(x.DeviceKey, key, StringComparison.OrdinalIgnoreCase));
        d.LoggedDevices.Insert(0, new LoggedDeviceRecord { DeviceKey = key, DeviceName = devName, StaffName = name, Platform = "PC Master", AppVersion = "2.5.0", LastSeenMs = nowMs });
        AdvancedFeatures.AppendAudit(d, usedRecoveryCode ? "RECOVERY_CODE_USED" : "ADMIN_LOGIN", name, devName, "auth", usedRecoveryCode ? "Admin unlocked using single-use recovery code" : "Admin signed in");
        return true;
    });
    var token = Convert.ToBase64String(System.Security.Cryptography.RandomNumberGenerator.GetBytes(32));
    adminSessions[token] = (name, DateTime.UtcNow.AddHours(12));
    ctx.Response.Cookies.Append(AdminCookieName, token, new CookieOptions
    {
        HttpOnly = true,
        SameSite = SameSiteMode.Strict,
        Expires = DateTimeOffset.UtcNow.AddHours(12),
        Path = "/"
    });
    var usingDef = AdminAuth.VerifyPassword(hash, AdminAuth.DefaultPassword);
    var promptSetupOtpContact = OtpService.AvailableAdminChannels(oCfg).Count == 0;
    return Results.Ok(new { ok = true, role = "admin", name, usingDefaultAdminPassword = usingDef, firstMasterLogin = isFirstMasterLogin, promptSetupOtpContact });
});

app.MapPost("/api/auth/login-user", async (UserLoginRequest req, HttpContext ctx, DataStore db) =>
{
    var name = (req.Name ?? "").Trim();
    if (name.Length < 2) return Results.BadRequest(new { error = "Enter your name (at least 2 characters)." });

    var settings = await db.ReadAsync(d => d.Settings);
    if (settings.Otp.Enabled && settings.Otp.RequireOtpOnStaffLogin)
    {
        var ip = ClientIpKey(ctx);
        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (staffLoginAttempts.TryGetValue(ip, out var sat) && nowMs - sat.WindowStartMs <= 60_000 && sat.Fails >= 8)
            return Results.Json(new { ok = false, staffOtpRequired = true, error = "Too many wrong staff OTP attempts. Wait 1 minute." }, statusCode: 429);

        var matchedStaff = await db.ReadAsync(d => d.Staff.FirstOrDefault(s => s.Active && s.Name.Equals(name, StringComparison.OrdinalIgnoreCase)));
        var ch = (req.OtpChannel ?? "auto").Trim().ToLowerInvariant();
        string target = (req.Target ?? "").Trim();
        if (matchedStaff is not null)
        {
            if (ch == "email" && !string.IsNullOrWhiteSpace(matchedStaff.Email)) target = matchedStaff.Email;
            else if (ch == "mobile" && !string.IsNullOrWhiteSpace(matchedStaff.Phone)) target = matchedStaff.Phone;
            else if (string.IsNullOrWhiteSpace(target)) target = !string.IsNullOrWhiteSpace(matchedStaff.Phone) ? matchedStaff.Phone : matchedStaff.Email;
        }
        if (target.Length > 0 && !target.Contains('@'))
        {
            var pc = ValidateIndianMobile(target);
            if (pc.Ok) target = pc.Normalized;
        }
        var chk = otpSvc.VerifyOtp("staff", target, req.OtpCode ?? "", settings.Otp, channel: ch == "auto" ? null : ch);
        if (!chk.Ok)
        {
            staffLoginAttempts.AddOrUpdate(ip, _ => (nowMs, 1),
                (_, prev) => nowMs - prev.WindowStartMs > 60_000 ? (nowMs, 1) : (prev.WindowStartMs, prev.Fails + 1));
            return Results.Json(new { ok = false, staffOtpRequired = true, error = chk.Message }, statusCode: chk.StatusCode);
        }
        staffLoginAttempts.TryRemove(ip, out _);
    }

    var hdrDev = ctx.Request.Headers["X-INV-Device"].FirstOrDefault()?.Trim() ?? "";
    await db.WriteAsync(d =>
    {
        var devName = !string.IsNullOrWhiteSpace(hdrDev) ? hdrDev : d.Settings.MasterDeviceName;
        var key = $"{devName}|{name}";
        d.LoggedDevices.RemoveAll(x => string.Equals(x.DeviceKey, key, StringComparison.OrdinalIgnoreCase));
        d.LoggedDevices.Insert(0, new LoggedDeviceRecord { DeviceKey = key, DeviceName = devName, StaffName = name, Platform = string.IsNullOrWhiteSpace(hdrDev) ? "PC Master" : "Android", AppVersion = "2.5.0", LastSeenMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() });
        return true;
    });
    if (ctx.Request.Cookies.TryGetValue(AdminCookieName, out var tok))
    {
        adminSessions.TryRemove(tok, out _);
        ctx.Response.Cookies.Delete(AdminCookieName, new CookieOptions { Path = "/" });
    }
    return Results.Ok(new { ok = true, role = "user", name });
});

app.MapPost("/api/auth/logout", (HttpContext ctx) =>
{
    if (ctx.Request.Cookies.TryGetValue(AdminCookieName, out var tok))
    {
        adminSessions.TryRemove(tok, out _);
        ctx.Response.Cookies.Delete(AdminCookieName, new CookieOptions { Path = "/" });
    }
    return Results.Ok(new { ok = true });
});

app.MapPost("/api/admin/change-password", async (ChangePasswordRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.NewPassword) || req.NewPassword.Trim().Length < 4)
        return Results.BadRequest(new { error = "New password must be at least 4 characters." });
    var ok = await db.WriteAsync(d =>
    {
        if (!AdminAuth.VerifyPassword(d.Settings.AdminPasswordHash, req.CurrentPassword ?? "")) return false;
        d.Settings.AdminPasswordHash = AdminAuth.HashPassword(req.NewPassword.Trim());
        return true;
    });
    return ok ? Results.Ok(new { ok = true }) : Results.BadRequest(new { error = "Current password is incorrect." });
});

// ==================== DESKTOP POS API ====================
app.MapGet("/api/pos/bootstrap", async (HttpContext ctx, DataStore db) =>
{
    var isAdmin = IsAdminSession(ctx, out var adminName);
    var state = await db.ReadAsync(d => new
    {
        settings = SafeSettings(d.Settings),
        spaces = d.Spaces.OrderBy(s => s.SortOrder).ToList(),
        categories = d.Categories.OrderBy(c => c.SortOrder).ToList(),
        menuItems = d.MenuItems.OrderBy(m => m.SortOrder).ToList(),
        activeOrders = d.ActiveOrders.OrderByDescending(o => o.UpdatedAtMs).ToList(),
        bills = d.Bills.OrderByDescending(b => b.SettledAtMs).ToList(),
        bookings = d.Bookings.OrderByDescending(b => b.CreatedAtMs).ToList(),
        expenses = d.Expenses.OrderByDescending(e => e.CreatedAtMs).ToList(),
        staff = d.Staff.OrderBy(s => s.CreatedAtMs).ToList(),
        attendance = d.Attendance,
        staffAdvances = d.StaffAdvances.OrderByDescending(a => a.CreatedAtMs).ToList(),
        loggedDevices = d.LoggedDevices.OrderByDescending(x => x.LastSeenMs).ToList(),
        d.TableModes,
        d.CounterBalances,
        pendingQrOrders = d.PendingQrOrders.OrderByDescending(q => q.CreatedAtMs).Take(40).ToList(),
        d.CatalogUpdatedAt,
        d.WebMenuUpdatedAt,
        d.UpiUpdatedAt,
        d.NextBillNumber,
        d.NextOrderToken,
        d.NextKotNumber,
        todayIst = EscPosPrinter.ToIst(DateTime.UtcNow).ToString("yyyy-MM-dd"),
        nowMinutesIst = EscPosPrinter.ToIst(DateTime.UtcNow).Hour * 60 + EscPosPrinter.ToIst(DateTime.UtcNow).Minute
    });
    return Results.Ok(new
    {
        state,
        auth = new { isAdmin, adminName },
        server = BuildServerInfo(port, db, tunnelSvc, connectedDevices, totalSyncRequests)
    });
});

app.MapGet("/api/pos/sync-info", (DataStore db) =>
    Results.Ok(BuildServerInfo(port, db, tunnelSvc, connectedDevices, totalSyncRequests)));

app.MapGet("/api/pos/wifi-devices", () => Results.Ok(new
{
    wifi = GetWifiMeta().Ssid,
    devices = GetLanArpDevices()
}));

app.MapPost("/api/sync/tunnel/start", () =>
{
    var (ok, msg) = tunnelSvc.Start();
    return Results.Ok(new { ok, message = msg, tunnel = tunnelSvc.GetStatus() });
});

app.MapPost("/api/sync/tunnel/stop", () =>
{
    tunnelSvc.Stop();
    return Results.Ok(new { ok = true, tunnel = tunnelSvc.GetStatus() });
});

app.MapPost("/api/pos/table-mode", async (TableModeRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.SpaceId)) return Results.BadRequest(new { error = "SpaceId required." });
    var allowed = new[] { "group-4", "2x2", "1+3", "4-sep" };
    var mode = allowed.Contains(req.Mode) ? req.Mode : "4-sep";
    await db.WriteAsync(d =>
    {
        d.TableModes[req.SpaceId] = mode;
        d.TableModeUpdatedAt[req.SpaceId] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return true;
    });
    return Results.Ok(new { ok = true, spaceId = req.SpaceId, mode });
});

app.MapPost("/api/pos/orders/save", async (OrderSaveRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.SpaceId) || req.Items is null || req.Items.Count == 0)
        return Results.BadRequest(new { error = "Add at least one item first." });

    var res = await db.WriteAsync(d =>
    {
        var sp = d.Spaces.FirstOrDefault(s => s.Id == req.SpaceId);
        if (sp is null) return (Error: "Space not found.", Order: (OrderRecord?)null);

        var linked = (req.LinkedSpaceIds ?? new List<string>()).Distinct().OrderBy(x => x).ToList();
        if (linked.Count >= 2)
        {
            var conflict = linked.Where(sid => d.ActiveOrders.Any(o => o.Id != req.OrderId && (o.SpaceId == sid || o.LinkedSpaceIds.Contains(sid)))).ToList();
            if (conflict.Count > 0)
                return (Error: $"Tables already occupied: {string.Join(", ", conflict)}", Order: (OrderRecord?)null);
        }

        var slot = linked.Count >= 2 ? 0 : (sp.IsGroupableTable ? Math.Clamp(req.SeatSlot ?? 1, 1, 4) : 0);
        var sl = linked.Count >= 2 ? "Big Group" : (!string.IsNullOrWhiteSpace(req.SeatLabel) ? req.SeatLabel.Trim() : (slot > 0 ? $"Seat {slot}" : ""));
        var label = linked.Count >= 2
            ? string.Join(" + ", linked.Select(id => d.Spaces.FirstOrDefault(x => x.Id == id)?.Name ?? id))
            : (sp.IsGroupableTable && slot > 0 ? $"{sp.Name} ({sl})" : sp.Name);

        var existing = !string.IsNullOrWhiteSpace(req.OrderId)
            ? d.ActiveOrders.FirstOrDefault(o => o.Id == req.OrderId)
            : (linked.Count >= 2
                ? null
                : (sp.IsGroupableTable
                    ? d.ActiveOrders.FirstOrDefault(o => o.SpaceId == sp.Id && o.SeatSlot == slot && o.LinkedSpaceIds.Count == 0)
                    : (sp.Type != "parcel" ? d.ActiveOrders.FirstOrDefault(o => o.SpaceId == sp.Id && o.LinkedSpaceIds.Count == 0) : null)));

        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var staff = string.IsNullOrWhiteSpace(req.StaffName) ? "Counter" : req.StaffName.Trim();
        var dev = d.Settings.MasterDeviceName;

        var requestedStatus = (req.Status ?? "").Trim().ToLowerInvariant();
        if (requestedStatus is not ("open" or "running" or "billed")) requestedStatus = "";
        var requestedPayStatus = (req.PaymentStatus ?? "").Trim().ToLowerInvariant();
        if (requestedPayStatus is not ("" or "paid" or "cod")) requestedPayStatus = "";

        if (existing is not null)
        {
            existing.SpaceName = label;
            existing.SeatSlot = slot;
            existing.SeatLabel = sl;
            existing.LinkedSpaceIds = linked;
            if (!string.IsNullOrEmpty(requestedStatus)) existing.Status = requestedStatus;
            if (req.PaymentStatus is not null) existing.PaymentStatus = requestedPayStatus;
            existing.CustomerName = (req.CustomerName ?? "").Trim();
            existing.CustomerPhone = (req.CustomerPhone ?? "").Trim();
            existing.Guests = Math.Clamp(req.Guests ?? existing.Guests, 1, 50);
            existing.DiscountValue = req.DiscountValue ?? existing.DiscountValue;
            existing.DiscountType = string.IsNullOrWhiteSpace(req.DiscountType) ? existing.DiscountType : req.DiscountType;
            existing.ApplyGst = req.ApplyGst ?? existing.ApplyGst;
            existing.Notes = (req.Notes ?? "").Trim();
            if (string.IsNullOrWhiteSpace(existing.StaffName)) existing.StaffName = staff;
            if (string.IsNullOrWhiteSpace(existing.DeviceName)) existing.DeviceName = dev;
            existing.UpdatedAtMs = nowMs;
            existing.Items = req.Items;
            return (Error: (string?)null, Order: existing);
        }

        var ord = new OrderRecord
        {
            Id = Guid.NewGuid().ToString("N")[..10],
            TokenNumber = d.NextOrderToken++,
            SpaceId = sp.Id,
            SpaceName = label,
            OrderType = sp.Type == "parcel" ? "parcel" : "dine-in",
            SeatSlot = slot,
            SeatLabel = sl,
            LinkedSpaceIds = linked,
            Status = string.IsNullOrEmpty(requestedStatus) ? "open" : requestedStatus,
            PaymentStatus = sp.Type == "parcel" ? (string.IsNullOrEmpty(requestedPayStatus) ? "cod" : requestedPayStatus) : requestedPayStatus,
            CustomerName = (req.CustomerName ?? "").Trim(),
            CustomerPhone = (req.CustomerPhone ?? "").Trim(),
            Guests = Math.Clamp(req.Guests ?? (sp.Type == "parcel" ? 1 : 2), 1, 50),
            DiscountValue = req.DiscountValue ?? 0m,
            DiscountType = string.IsNullOrWhiteSpace(req.DiscountType) ? "flat" : req.DiscountType,
            ApplyGst = req.ApplyGst ?? d.Settings.GstEnabledByDefault,
            Notes = (req.Notes ?? "").Trim(),
            StaffName = staff,
            DeviceName = dev,
            CreatedAtMs = nowMs,
            UpdatedAtMs = nowMs,
            Items = req.Items
        };
        d.ActiveOrders.Add(ord);
        return (Error: (string?)null, Order: ord);
    });

    if (res.Error is not null) return Results.BadRequest(new { error = res.Error });
    return Results.Ok(new { ok = true, order = res.Order });
});

app.MapPost("/api/pos/orders/{id}/payment-status", async (string id, OrderPaymentStatusRequest req, DataStore db) =>
{
    var clean = (req.PaymentStatus ?? "").Trim().ToLowerInvariant();
    if (clean is not ("" or "paid" or "cod"))
        return Results.BadRequest(new { error = "paymentStatus must be '', 'paid', or 'cod'." });
    var updated = await db.WriteAsync<OrderRecord?>(d =>
    {
        var ord = d.ActiveOrders.FirstOrDefault(o => o.Id == id);
        if (ord is null) return null;
        ord.PaymentStatus = clean;
        ord.UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return ord;
    });
    return updated is null ? Results.NotFound(new { error = "Order not found." }) : Results.Ok(new { ok = true, order = updated });
});

app.MapPost("/api/pos/orders/{id}/customer", async (string id, CustomerInfoRequest req, DataStore db) =>
{
    var cleanName = (req.CustomerName ?? "").Trim();
    var cleanPhone = (req.CustomerPhone ?? "").Trim();
    var updated = await db.WriteAsync<OrderRecord?>(d =>
    {
        var ord = d.ActiveOrders.FirstOrDefault(o => o.Id == id);
        if (ord is null) return null;
        ord.CustomerName = cleanName;
        ord.CustomerPhone = cleanPhone;
        if (ord.OrderType == "parcel" || ord.SpaceId == "PARCEL")
        {
            ord.SpaceName = string.IsNullOrEmpty(cleanName) ? $"Parcel #{ord.TokenNumber}" : $"Parcel · {cleanName}";
        }
        ord.UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return ord;
    });
    return updated is null ? Results.NotFound(new { error = "Order not found." }) : Results.Ok(new { ok = true, order = updated });
});

app.MapPost("/api/pos/orders/clear", async (JsonElement body, DataStore db) =>
{
    var id = body.TryGetProperty("orderId", out var oid) ? oid.GetString() : null;
    if (string.IsNullOrWhiteSpace(id)) return Results.BadRequest(new { error = "orderId required." });
    await db.WriteAsync(d =>
    {
        d.DeletedOrderIds[id] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return d.ActiveOrders.RemoveAll(o => o.Id == id) > 0;
    });
    return Results.Ok(new { ok = true });
});

app.MapPost("/api/pos/orders/transfer", async (TransferOrderRequest req, DataStore db) =>
{
    var res = await db.WriteAsync(d =>
    {
        var ord = d.ActiveOrders.FirstOrDefault(o => o.Id == req.OrderId);
        var target = d.Spaces.FirstOrDefault(s => s.Id == req.TargetSpaceId);
        if (ord is null || target is null) return (Error: "Order or target space not found.", Order: (OrderRecord?)null);

        int newSlot = 0;
        string newLabel = "";
        if (target.IsGroupableTable)
        {
            if (d.ActiveOrders.Any(o => o.Id != ord.Id && o.LinkedSpaceIds.Contains(target.Id)))
                return (Error: $"{target.Name} is part of a merged big group.", Order: (OrderRecord?)null);
            var used = d.ActiveOrders.Where(o => o.Id != ord.Id && o.SpaceId == target.Id && o.LinkedSpaceIds.Count == 0).Select(o => o.SeatSlot).ToHashSet();
            newSlot = Enumerable.Range(1, 4).FirstOrDefault(s => !used.Contains(s));
            if (newSlot == 0) return (Error: $"{target.Name} is full (4/4).", Order: (OrderRecord?)null);
            newLabel = $"Seat {newSlot}";
        }
        else if (target.Type != "parcel" && d.ActiveOrders.Any(o => o.Id != ord.Id && (o.SpaceId == target.Id || o.LinkedSpaceIds.Contains(target.Id))))
        {
            return (Error: $"{target.Name} is occupied.", Order: (OrderRecord?)null);
        }

        ord.SpaceId = target.Id;
        ord.SeatSlot = newSlot;
        ord.SeatLabel = newLabel;
        ord.LinkedSpaceIds = new List<string>();
        ord.SpaceName = target.IsGroupableTable ? $"{target.Name} ({newLabel})" : target.Name;
        ord.OrderType = target.Type == "parcel" ? "parcel" : "dine-in";
        ord.UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return (Error: (string?)null, Order: ord);
    });
    if (res.Error is not null) return Results.Conflict(new { error = res.Error });
    return Results.Ok(new { ok = true, order = res.Order });
});

app.MapPost("/api/pos/orders/settle", async (SettleOrderRequest req, DataStore db) =>
{
    var res = await db.WriteAsync(d =>
    {
        var ord = d.ActiveOrders.FirstOrDefault(o => o.Id == req.OrderId);
        if (ord is null) return (Error: "Order not found.", Bill: (BillRecord?)null, Settings: d.Settings);
        if (ord.Items.Count == 0) return (Error: "Order is empty.", Bill: (BillRecord?)null, Settings: d.Settings);

        if (req.DiscountValue.HasValue) ord.DiscountValue = req.DiscountValue.Value;
        if (!string.IsNullOrWhiteSpace(req.DiscountType)) ord.DiscountType = req.DiscountType;
        if (req.ApplyGst.HasValue) ord.ApplyGst = req.ApplyGst.Value;
        if (req.CustomerName is not null) ord.CustomerName = req.CustomerName.Trim();
        if (req.CustomerPhone is not null) ord.CustomerPhone = req.CustomerPhone.Trim();

        var t = BillingCalculator.Compute(ord.Items, ord.DiscountValue, ord.DiscountType, ord.ApplyGst, d.Settings);
        var sp = d.Spaces.FirstOrDefault(s => s.Id == ord.SpaceId);
        var bNo = d.NextBillNumber++;
        var mode = string.IsNullOrWhiteSpace(req.PaymentMode) ? "Cash" : req.PaymentMode;
        var tendered = req.CashTendered ?? t.GrandTotal;
        var change = mode == "Cash" && tendered > t.GrandTotal ? tendered - t.GrandTotal : 0m;

        var bill = new BillRecord
        {
            Id = ord.Id,
            BillNumber = bNo,
            InvoiceNo = $"INV-{bNo}",
            TokenNumber = ord.TokenNumber,
            SpaceId = ord.SpaceId,
            SpaceName = ord.SpaceName,
            SpaceType = ord.LinkedSpaceIds.Count >= 2 ? "group" : (sp?.Type ?? "table"),
            OrderType = ord.OrderType,
            CustomerName = ord.CustomerName,
            CustomerPhone = ord.CustomerPhone,
            Guests = ord.Guests,
            Items = ord.Items,
            Subtotal = t.Subtotal,
            DiscountAmount = t.DiscountAmount,
            DiscountType = ord.DiscountType,
            DiscountValue = ord.DiscountValue,
            GstApplied = ord.ApplyGst,
            CgstPercent = ord.ApplyGst ? d.Settings.CgstPercent : 0m,
            SgstPercent = ord.ApplyGst ? d.Settings.SgstPercent : 0m,
            CgstAmount = t.CgstAmount,
            SgstAmount = t.SgstAmount,
            RoundOff = t.RoundOff,
            GrandTotal = t.GrandTotal,
            PaymentMode = mode,
            CashPaid = mode == "Split" ? (req.CashPaid ?? 0m) : (mode == "Cash" ? t.GrandTotal : 0m),
            UpiPaid = mode == "Split" ? (req.UpiPaid ?? 0m) : (mode == "UPI" ? t.GrandTotal : 0m),
            CardPaid = mode == "Split" ? (req.CardPaid ?? 0m) : (mode == "Card" ? t.GrandTotal : 0m),
            CashTendered = tendered,
            ChangeReturned = change,
            StaffName = !string.IsNullOrWhiteSpace(ord.StaffName) ? ord.StaffName.Trim() : (string.IsNullOrWhiteSpace(req.StaffName) ? "Counter" : req.StaffName.Trim()),
            DeviceName = !string.IsNullOrWhiteSpace(ord.DeviceName) ? ord.DeviceName.Trim() : d.Settings.MasterDeviceName,
            Status = "paid",
            SettledAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        };

            d.Bills.Insert(0, bill);
        d.ActiveOrders.Remove(ord);
        AdvancedFeatures.DeductRecipeStock(d, ord.Items);
        if (t.DiscountAmount > 0)
            AdvancedFeatures.AppendAudit(d, "DISCOUNT_APPLIED", bill.StaffName, bill.DeviceName, bill.InvoiceNo, $"Discount ₹{t.DiscountAmount:0.00} on {bill.SpaceName}", "", $"{bill.GrandTotal:0.00}");
        var seated = d.Bookings.FirstOrDefault(b => b.SpaceId == ord.SpaceId && b.Status == "seated");
        if (seated is not null) seated.Status = "completed";
        return (Error: (string?)null, Bill: bill, Settings: d.Settings);
    });

    if (res.Error is not null) return Results.BadRequest(new { error = res.Error });
    PrintResult? printRes = null;
    if (req.PrintReceipt)
    {
        var (raw, preview) = EscPosPrinter.BuildBillSlip(res.Bill!, res.Settings, isProforma: false);
        printRes = EscPosPrinter.SendBytes(raw, preview, res.Settings.Printer, $"Bill-{res.Bill!.InvoiceNo}");
    }
    return Results.Ok(new { ok = true, bill = res.Bill, printResult = printRes });
});

app.MapPost("/api/pos/tokens/issue", async (TokenIssueRequest req, DataStore db) =>
{
    if (req.Items is null || req.Items.Count == 0)
        return Results.BadRequest(new { error = "Add at least one dish for the prepaid token." });

    var res = await db.WriteAsync(d =>
    {
        var t = BillingCalculator.Compute(req.Items, 0m, "flat", req.ApplyGst, d.Settings);
        var bNo = d.NextBillNumber++;
        var tkn = d.NextOrderToken++;
        var mode = string.IsNullOrWhiteSpace(req.PaymentMode) ? "Cash" : req.PaymentMode;
        var bill = new BillRecord
        {
            Id = $"tok-{Guid.NewGuid():N}"[..14],
            BillNumber = bNo,
            InvoiceNo = $"INV-{bNo}",
            TokenNumber = tkn,
            SpaceId = "TOKEN",
            SpaceName = $"Prepaid Token #{tkn}",
            SpaceType = "token",
            OrderType = "token",
            CustomerName = (req.CustomerName ?? "").Trim(),
            CustomerPhone = (req.CustomerPhone ?? "").Trim(),
            Guests = 1,
            Items = req.Items,
            Subtotal = t.Subtotal,
            GstApplied = req.ApplyGst,
            CgstPercent = req.ApplyGst ? d.Settings.CgstPercent : 0m,
            SgstPercent = req.ApplyGst ? d.Settings.SgstPercent : 0m,
            CgstAmount = t.CgstAmount,
            SgstAmount = t.SgstAmount,
            RoundOff = t.RoundOff,
            GrandTotal = t.GrandTotal,
            PaymentMode = mode,
            CashPaid = mode == "Cash" ? t.GrandTotal : 0m,
            UpiPaid = mode == "UPI" ? t.GrandTotal : 0m,
            CardPaid = mode == "Card" ? t.GrandTotal : 0m,
            CashTendered = t.GrandTotal,
            StaffName = string.IsNullOrWhiteSpace(req.StaffName) ? "Counter" : req.StaffName.Trim(),
            DeviceName = d.Settings.MasterDeviceName,
            Status = "paid",
            SettledAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        };
        d.Bills.Insert(0, bill);
        return (Bill: bill, Settings: d.Settings);
    });

    var (raw, preview) = EscPosPrinter.BuildPrepaidTokenSlip(res.Bill.TokenNumber, res.Bill.Items, res.Bill.CustomerPhone, res.Bill.CustomerName, res.Bill.SettledAtMs, res.Settings);
    PrintResult? printRes = req.PrintToken
        ? EscPosPrinter.SendBytes(raw, preview, res.Settings.Printer, $"Token-{res.Bill.TokenNumber}")
        : new PrintResult(true, "preview", "Not Printed", "Saved without printing.", preview, raw.Length);
    return Results.Ok(new { ok = true, bill = res.Bill, printResult = printRes });
});

static PrinterSettings EffectivePrinter(PrinterSettings baseSettings, string? modeOverride)
{
    if (string.IsNullOrWhiteSpace(modeOverride)) return baseSettings;
    return new PrinterSettings
    {
        Mode = modeOverride.Trim(),
        PrinterName = baseSettings.PrinterName,
        ComPort = baseSettings.ComPort,
        BaudRate = baseSettings.BaudRate,
        NetworkHost = baseSettings.NetworkHost,
        NetworkPort = baseSettings.NetworkPort,
        LineWidth = baseSettings.LineWidth,
        FeedLinesAfter = baseSettings.FeedLinesAfter,
        AutoCut = baseSettings.AutoCut,
        OpenCashDrawer = baseSettings.OpenCashDrawer,
        AutoPrintBillOnSettle = baseSettings.AutoPrintBillOnSettle,
        Copies = baseSettings.Copies
    };
}

app.MapPost("/api/pos/print", async (PrintJobRequest req, DataStore db) =>
{
    var kind = (req.Kind ?? "").ToLowerInvariant();
    var dry = req.DryRun == true;

    if (kind == "test")
    {
        var settings = await db.ReadAsync(d => d.Settings);
        var eff = EffectivePrinter(settings.Printer, req.ModeOverride);
        var (raw, prev) = EscPosPrinter.BuildTestSlip(settings);
        var pr = dry ? new PrintResult(true, "preview", "Preview", "Test slip preview.", prev, raw.Length)
                     : EscPosPrinter.SendBytes(raw, prev, eff, "INV-Test");
        return Results.Ok(pr);
    }
    if (kind == "kot")
    {
        var data = await db.WriteAsync(d =>
        {
            var ord = d.ActiveOrders.FirstOrDefault(o => o.Id == req.Id);
            if (ord is null) return (Order: (OrderRecord?)null, Items: new List<OrderLineItem>(), Settings: d.Settings);
            var unsent = ord.Items.Where(i => i.Quantity > i.SentToKitchenQty && i.MenuItemId != "cabin-fee")
                .Select(i => new OrderLineItem { LineId = i.LineId, MenuItemId = i.MenuItemId, Name = i.Name, VariantLabel = i.VariantLabel, Diet = i.Diet, UnitPrice = i.UnitPrice, Quantity = i.Quantity - i.SentToKitchenQty, Note = i.Note }).ToList();
            var toPrint = (req.OnlyNew != false && unsent.Count > 0) ? unsent : ord.Items.Where(i => i.MenuItemId != "cabin-fee").ToList();
            if (!dry && toPrint.Count > 0)
            {
                d.NextKotNumber++;
                foreach (var it in ord.Items) it.SentToKitchenQty = it.Quantity;
                if (ord.Status == "open") ord.Status = "running";
                ord.UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            }
            return (Order: ord, Items: toPrint, Settings: d.Settings);
        });
        if (data.Order is null) return Results.NotFound(new { error = "Order not found." });
        if (data.Items.Count == 0) return Results.BadRequest(new { error = "No kitchen items to print." });
        var (raw, prev) = EscPosPrinter.BuildKotSlip(data.Order, data.Items, data.Settings);
        var pr = dry ? new PrintResult(true, "preview", "Preview", "KOT preview.", prev, raw.Length)
                     : EscPosPrinter.SendBytes(raw, prev, EffectivePrinter(data.Settings.Printer, req.ModeOverride), $"KOT-{data.Order.TokenNumber}");
        return Results.Ok(pr);
    }
    if (kind == "estimate")
    {
        var data = await db.WriteAsync(d =>
        {
            var ord = d.ActiveOrders.FirstOrDefault(o => o.Id == req.Id);
            if (ord is not null && !dry) ord.Status = "billed";
            return (Order: ord, Settings: d.Settings);
        });
        if (data.Order is null) return Results.NotFound(new { error = "Order not found." });
        var (raw, prev) = EscPosPrinter.BuildProformaFromOrder(data.Order, data.Settings, includeQr: req.IncludeQr == true);
        var pr = dry ? new PrintResult(true, "preview", "Preview", req.IncludeQr == true ? "Estimate + QR preview." : "Estimate preview.", prev, raw.Length)
                     : EscPosPrinter.SendBytes(raw, prev, EffectivePrinter(data.Settings.Printer, req.ModeOverride), $"EST-{data.Order.TokenNumber}");
        return Results.Ok(pr);
    }
    if (kind is "bill" or "token")
    {
        var data = await db.ReadAsync(d => (Bill: d.Bills.FirstOrDefault(b => b.Id == req.Id), Settings: d.Settings));
        if (data.Bill is null) return Results.NotFound(new { error = "Bill not found." });
        var (raw, prev) = kind == "token"
            ? EscPosPrinter.BuildPrepaidTokenSlip(data.Bill.TokenNumber, data.Bill.Items, data.Bill.CustomerPhone, data.Bill.CustomerName, data.Bill.SettledAtMs, data.Settings)
            : EscPosPrinter.BuildBillSlip(data.Bill, data.Settings, isProforma: false, includeQr: req.IncludeQr == true);
        var pr = dry ? new PrintResult(true, "preview", "Preview", "Slip preview.", prev, raw.Length)
                     : EscPosPrinter.SendBytes(raw, prev, EffectivePrinter(data.Settings.Printer, req.ModeOverride), kind == "token" ? $"Token-{data.Bill.TokenNumber}" : $"Bill-{data.Bill.InvoiceNo}");
        return Results.Ok(pr);
    }
    return Results.BadRequest(new { error = "Unknown print job kind." });
});

app.MapPost("/api/pos/bills/{id}/token-status", async (string id, TokenStatusRequest req, DataStore db) =>
{
    var clean = (req.Status ?? "").Trim().ToLowerInvariant();
    if (clean is not ("" or "running" or "delivered"))
        return Results.BadRequest(new { error = "Status must be '', 'running', or 'delivered'." });
    var updated = await db.WriteAsync<BillRecord?>(d =>
    {
        var b = d.Bills.FirstOrDefault(x => x.Id == id);
        if (b is null || b.OrderType != "token") return null;
        b.TokenStatus = clean;
        b.TokenStatusUpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return b;
    });
    return updated is null ? Results.NotFound(new { error = "Token not found." }) : Results.Ok(new { ok = true, bill = updated });
});

app.MapPost("/api/pos/bills/{id}/customer", async (string id, CustomerInfoRequest req, DataStore db) =>
{
    var cleanName = (req.CustomerName ?? "").Trim();
    var cleanPhone = (req.CustomerPhone ?? "").Trim();
    var updated = await db.WriteAsync<BillRecord?>(d =>
    {
        var b = d.Bills.FirstOrDefault(x => x.Id == id);
        if (b is null || b.OrderType != "token") return null;
        b.CustomerName = cleanName;
        b.CustomerPhone = cleanPhone;
        b.TokenStatusUpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return b;
    });
    return updated is null ? Results.NotFound(new { error = "Token not found." }) : Results.Ok(new { ok = true, bill = updated });
});

app.MapPost("/api/pos/bills/{id}/cancel", async (string id, CancelBillRequest req, DataStore db) =>
{
    var ok = await db.WriteAsync(d =>
    {
        var b = d.Bills.FirstOrDefault(x => x.Id == id);
        if (b is null) return false;
        b.Status = "cancelled";
        b.CancelReason = string.IsNullOrWhiteSpace(req.Reason) ? "Cancelled by Admin" : req.Reason.Trim();
        AdvancedFeatures.AppendAudit(d, "BILL_CANCELLED", "Admin", d.Settings.MasterDeviceName, b.InvoiceNo, $"Cancelled {b.SpaceName}: {b.CancelReason}", $"paid:{b.GrandTotal:0.00}", "cancelled");
        return true;
    });
    return ok ? Results.Ok(new { ok = true }) : Results.NotFound(new { error = "Bill not found." });
});

app.MapPost("/api/pos/bills/{id}/restore", async (string id, DataStore db) =>
{
    var ok = await db.WriteAsync(d =>
    {
        var b = d.Bills.FirstOrDefault(x => x.Id == id);
        if (b is null) return false;
        b.Status = "paid";
        b.CancelReason = "";
        return true;
    });
    return ok ? Results.Ok(new { ok = true }) : Results.NotFound(new { error = "Bill not found." });
});

app.MapPut("/api/pos/bills/{id}", async (string id, BillEditRequest req, DataStore db) =>
{
    var res = await db.WriteAsync(d =>
    {
        var b = d.Bills.FirstOrDefault(x => x.Id == id);
        if (b is null) return (BillRecord?)null;
        if (req.SpaceName is not null) b.SpaceName = req.SpaceName.Trim();
        if (req.CustomerName is not null) b.CustomerName = req.CustomerName.Trim();
        if (req.CustomerPhone is not null) b.CustomerPhone = req.CustomerPhone.Trim();
        if (req.StaffName is not null) b.StaffName = req.StaffName.Trim();
        if (req.Items is not null && req.Items.Count > 0) b.Items = req.Items;
        if (req.DiscountValue.HasValue) b.DiscountValue = Math.Max(0m, req.DiscountValue.Value);
        if (!string.IsNullOrWhiteSpace(req.DiscountType)) b.DiscountType = req.DiscountType;
        if (req.GstApplied.HasValue) b.GstApplied = req.GstApplied.Value;

        var t = BillingCalculator.Compute(b.Items, b.DiscountValue, b.DiscountType, b.GstApplied, d.Settings);
        b.Subtotal = t.Subtotal;
        b.DiscountAmount = t.DiscountAmount;
        b.CgstPercent = b.GstApplied ? d.Settings.CgstPercent : 0m;
        b.SgstPercent = b.GstApplied ? d.Settings.SgstPercent : 0m;
        b.CgstAmount = t.CgstAmount;
        b.SgstAmount = t.SgstAmount;
        b.RoundOff = t.RoundOff;
        b.GrandTotal = t.GrandTotal;

        if (!string.IsNullOrWhiteSpace(req.PaymentMode)) b.PaymentMode = req.PaymentMode;
        if (b.PaymentMode == "Split")
        {
            b.CashPaid = req.CashPaid ?? b.CashPaid;
            b.UpiPaid = req.UpiPaid ?? b.UpiPaid;
            b.CardPaid = req.CardPaid ?? b.CardPaid;
        }
        else
        {
            b.CashPaid = b.PaymentMode == "Cash" ? b.GrandTotal : 0m;
            b.UpiPaid = b.PaymentMode == "UPI" ? b.GrandTotal : 0m;
            b.CardPaid = b.PaymentMode == "Card" ? b.GrandTotal : 0m;
        }
        return b;
    });
    return res is null ? Results.NotFound(new { error = "Bill not found." }) : Results.Ok(new { ok = true, bill = res });
});

// ==================== CABIN BOOKINGS (₹300/hr, 30-min Slots) ====================
static int SlotMin(string slot)
{
    var p = (slot ?? "").Split(':');
    return p.Length == 2 && int.TryParse(p[0], out var h) && int.TryParse(p[1], out var m) ? h * 60 + m : -1;
}

app.MapPost("/api/pos/bookings", async (BookingCreateRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.CustomerName) || string.IsNullOrWhiteSpace(req.Date) || string.IsNullOrWhiteSpace(req.TimeSlot))
        return Results.BadRequest(new { error = "Name, date, and slot are required." });

    var start = SlotMin(req.TimeSlot);
    var dur = req.DurationMinutes > 0 ? req.DurationMinutes : 60;
    var end = start + dur;

    var res = await db.WriteAsync(d =>
    {
        var cab = d.Spaces.FirstOrDefault(s => s.Id == req.SpaceId && s.Type == "cabin");
        if (cab is null) return (Error: "Only Private Cabins (C1, C2) can be booked.", Booking: (BookingRecord?)null);
        var overlap = d.Bookings.Any(b => b.SpaceId == cab.Id && b.Date == req.Date && b.Status is "confirmed" or "seated" &&
            SlotMin(b.TimeSlot) is var bs && bs >= 0 && start < bs + b.DurationMinutes && end > bs);
        if (overlap) return (Error: $"{cab.Name} overlaps an existing booking.", Booking: (BookingRecord?)null);

        var rate = d.Settings.CabinHourlyRate;
        var bk = new BookingRecord
        {
            Id = "BM" + Random.Shared.Next(10000, 99999),
            SpaceId = cab.Id,
            SpaceName = cab.Name,
            CustomerName = req.CustomerName.Trim(),
            CustomerPhone = (req.CustomerPhone ?? "").Trim(),
            Date = req.Date.Trim(),
            TimeSlot = req.TimeSlot.Trim(),
            DurationMinutes = dur,
            HourlyRate = rate,
            BookingFee = Math.Round(rate * (dur / 60m), 0, MidpointRounding.AwayFromZero),
            Guests = Math.Clamp(req.Guests, 1, 6),
            Occasion = (req.Occasion ?? "").Trim(),
            StaffName = string.IsNullOrWhiteSpace(req.StaffName) ? "Counter" : req.StaffName.Trim(),
            Status = "confirmed",
            CreatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        };
        d.Bookings.Insert(0, bk);
        return (Error: (string?)null, Booking: bk);
    });
    if (res.Error is not null) return Results.Conflict(new { error = res.Error });
    return Results.Ok(new { ok = true, booking = res.Booking });
});

app.MapPost("/api/pos/bookings/{id}/seat", async (string id, DataStore db) =>
{
    var res = await db.WriteAsync(d =>
    {
        var bk = d.Bookings.FirstOrDefault(b => b.Id == id);
        if (bk is null) return (Error: "Booking not found.", Order: (OrderRecord?)null);
        bk.Status = "seated";
        var existing = d.ActiveOrders.FirstOrDefault(o => o.SpaceId == bk.SpaceId && o.LinkedSpaceIds.Count == 0);
        if (existing is not null) return (Error: (string?)null, Order: existing);
        var hrs = bk.DurationMinutes / 60.0;
        var hrLbl = Math.Abs(hrs % 1.0) < 0.01 ? $"{(int)hrs} hr" : $"{hrs:0.#} hrs";
        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var ord = new OrderRecord
        {
            Id = Guid.NewGuid().ToString("N")[..10],
            TokenNumber = d.NextOrderToken++,
            SpaceId = bk.SpaceId,
            SpaceName = bk.SpaceName,
            OrderType = "dine-in",
            CustomerName = bk.CustomerName,
            CustomerPhone = bk.CustomerPhone,
            Guests = bk.Guests,
            ApplyGst = d.Settings.GstEnabledByDefault,
            StaffName = bk.StaffName,
            DeviceName = d.Settings.MasterDeviceName,
            CreatedAtMs = nowMs,
            UpdatedAtMs = nowMs,
            Items = new List<OrderLineItem>
            {
                new() { LineId = $"cab-{bk.Id}", MenuItemId = "cabin-fee", Name = $"{bk.SpaceName} Booking", VariantLabel = hrLbl, Diet = "veg", UnitPrice = bk.BookingFee, Quantity = 1, SentToKitchenQty = 1 }
            }
        };
        d.ActiveOrders.Add(ord);
        return (Error: (string?)null, Order: ord);
    });
    if (res.Error is not null) return Results.NotFound(new { error = res.Error });
    return Results.Ok(new { ok = true, order = res.Order });
});

app.MapPost("/api/pos/bookings/{id}/cancel", async (string id, DataStore db) =>
{
    await db.WriteAsync(d =>
    {
        var bk = d.Bookings.FirstOrDefault(b => b.Id == id);
        if (bk is not null) bk.Status = "cancelled";
        return true;
    });
    return Results.Ok(new { ok = true });
});

// ==================== DAILY EXPENSES REGISTER ====================
app.MapPost("/api/pos/expenses", async (ExpenseCreateRequest req, DataStore db) =>
{
    if (req.Amount <= 0) return Results.BadRequest(new { error = "Enter valid expense amount." });
    var ex = await db.WriteAsync(d =>
    {
        var rec = new ExpenseRecord
        {
            Id = $"ex-{Guid.NewGuid():N}"[..13],
            DateIso = string.IsNullOrWhiteSpace(req.DateIso) ? EscPosPrinter.ToIst(DateTime.UtcNow).ToString("yyyy-MM-dd") : req.DateIso.Trim(),
            Category = string.IsNullOrWhiteSpace(req.Category) ? "Other" : req.Category.Trim(),
            Title = string.IsNullOrWhiteSpace(req.Title) ? (req.Category ?? "Expense") : req.Title.Trim(),
            Amount = req.Amount,
            PaymentMode = string.IsNullOrWhiteSpace(req.PaymentMode) ? "Cash" : req.PaymentMode.Trim(),
            Note = (req.Note ?? "").Trim(),
            StaffName = string.IsNullOrWhiteSpace(req.StaffName) ? "Counter" : req.StaffName.Trim(),
            DeviceName = d.Settings.MasterDeviceName,
            CreatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        };
        d.Expenses.Insert(0, rec);
        return rec;
    });
    return Results.Ok(new { ok = true, expense = ex });
});

app.MapDelete("/api/pos/expenses/{id}", async (string id, DataStore db) =>
{
    await db.WriteAsync(d =>
    {
        var ex = d.Expenses.FirstOrDefault(e => e.Id == id);
        if (ex is not null)
            AdvancedFeatures.AppendAudit(d, "EXPENSE_DELETED", "Admin", d.Settings.MasterDeviceName, ex.Id, $"Deleted expense '{ex.Title}'", $"{ex.Amount:0.00}", "deleted");
        d.Expenses.RemoveAll(e => e.Id == id);
        return true;
    });
    return Results.Ok(new { ok = true });
});

// ==================== STAFF ATTENDANCE & CASH ADVANCES / EXPENSES ====================
app.MapPost("/api/pos/staff", async (StaffUpsertRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.Name)) return Results.BadRequest(new { error = "Staff name is required." });
    var st = await db.WriteAsync(d =>
    {
        var rec = new StaffMember
        {
            Id = $"st-{Guid.NewGuid():N}"[..10],
            Name = req.Name.Trim(),
            Role = string.IsNullOrWhiteSpace(req.Role) ? "Staff" : req.Role.Trim(),
            MonthlySalary = Math.Max(0m, req.MonthlySalary),
            Phone = (req.Phone ?? "").Trim(),
            Email = (req.Email ?? "").Trim(),
            Active = req.Active,
            CreatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        };
        d.Staff.Add(rec);
        return rec;
    });
    return Results.Ok(new { ok = true, staff = st });
});

app.MapPut("/api/pos/staff/{id}", async (string id, StaffUpsertRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.Name)) return Results.BadRequest(new { error = "Staff name is required." });
    var updated = await db.WriteAsync(d =>
    {
        var st = d.Staff.FirstOrDefault(s => s.Id == id);
        if (st is null) return (StaffMember?)null;
        st.Name = req.Name.Trim();
        st.Role = string.IsNullOrWhiteSpace(req.Role) ? "Staff" : req.Role.Trim();
        st.MonthlySalary = Math.Max(0m, req.MonthlySalary);
        st.Phone = (req.Phone ?? "").Trim();
        if (req.Email is not null) st.Email = req.Email.Trim();
        st.Active = req.Active;
        return st;
    });
    return updated is null ? Results.NotFound(new { error = "Staff member not found." }) : Results.Ok(new { ok = true, staff = updated });
});

app.MapDelete("/api/pos/staff/{id}", async (string id, DataStore db) =>
{
    await db.WriteAsync(d => d.Staff.RemoveAll(s => s.Id == id) > 0);
    return Results.Ok(new { ok = true });
});

app.MapPost("/api/pos/attendance/mark", async (AttendanceMarkRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.StaffId) || string.IsNullOrWhiteSpace(req.DateIso))
        return Results.BadRequest(new { error = "staffId and dateIso required." });
    var st = (req.Status ?? "").Trim().ToUpperInvariant();
    if (st is not ("" or "P" or "H" or "A" or "L"))
        return Results.BadRequest(new { error = "Status must be P, H, A, L, or blank." });
    var key = $"{req.StaffId.Trim()}|{req.DateIso.Trim()}";
    await db.WriteAsync(d =>
    {
        if (string.IsNullOrEmpty(st)) d.Attendance.Remove(key);
        else d.Attendance[key] = st;
        d.AttendanceUpdatedAt[key] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return true;
    });
    return Results.Ok(new { ok = true, key, status = st });
});

app.MapPost("/api/pos/attendance/mark-all", async (AttendanceMarkAllRequest req, DataStore db) =>
{
    var date = string.IsNullOrWhiteSpace(req.DateIso) ? EscPosPrinter.ToIst(DateTime.UtcNow).ToString("yyyy-MM-dd") : req.DateIso.Trim();
    var st = (req.Status ?? "P").Trim().ToUpperInvariant();
    if (st is not ("P" or "H" or "A" or "L")) st = "P";
    var count = await db.WriteAsync(d =>
    {
        int n = 0;
        foreach (var m in d.Staff.Where(s => s.Active))
        {
            var k = $"{m.Id}|{date}";
            d.Attendance[k] = st;
            d.AttendanceUpdatedAt[k] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            n++;
        }
        return n;
    });
    return Results.Ok(new { ok = true, count, date, status = st });
});

app.MapPost("/api/pos/staff-advances", async (StaffAdvanceCreateRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.StaffId) || req.Amount <= 0)
        return Results.BadRequest(new { error = "Select a staff member and enter a valid amount." });

    var res = await db.WriteAsync(d =>
    {
        var member = d.Staff.FirstOrDefault(s => s.Id == req.StaffId);
        if (member is null) return (Error: "Staff member not found.", Advance: (StaffAdvanceRecord?)null);
        var type = req.Type is "Advance" or "Expense" or "Bonus" ? req.Type : "Advance";
        var dateIso = string.IsNullOrWhiteSpace(req.DateIso) ? EscPosPrinter.ToIst(DateTime.UtcNow).ToString("yyyy-MM-dd") : req.DateIso.Trim();
        var mode = string.IsNullOrWhiteSpace(req.PaymentMode) ? "Cash" : req.PaymentMode.Trim();
        var note = (req.Note ?? "").Trim();
        var recordedBy = string.IsNullOrWhiteSpace(req.StaffName) ? "Counter" : req.StaffName.Trim();
        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();

        // Automatically mirror Cash Advance / Staff Expense into the Daily Expense Register!
        string linkedExpId = "";
        if (type != "Bonus")
        {
            linkedExpId = $"ex-{Guid.NewGuid():N}"[..13];
            d.Expenses.Insert(0, new ExpenseRecord
            {
                Id = linkedExpId,
                DateIso = dateIso,
                Category = "Staff / Advance",
                Title = $"{member.Name} ({type})",
                Amount = req.Amount,
                PaymentMode = mode,
                Note = note,
                StaffName = recordedBy,
                DeviceName = d.Settings.MasterDeviceName,
                CreatedAtMs = nowMs
            });
        }

        var adv = new StaffAdvanceRecord
        {
            Id = $"sa-{Guid.NewGuid():N}"[..13],
            StaffId = member.Id,
            StaffName = member.Name,
            DateIso = dateIso,
            Type = type,
            Amount = req.Amount,
            PaymentMode = mode,
            Note = note,
            LinkedExpenseId = linkedExpId,
            RecordedBy = recordedBy,
            DeviceName = d.Settings.MasterDeviceName,
            CreatedAtMs = nowMs
        };
        d.StaffAdvances.Insert(0, adv);
        return (Error: (string?)null, Advance: adv);
    });
    if (res.Error is not null) return Results.BadRequest(new { error = res.Error });
    return Results.Ok(new { ok = true, advance = res.Advance });
});

app.MapDelete("/api/pos/staff-advances/{id}", async (string id, DataStore db) =>
{
    await db.WriteAsync(d =>
    {
        var rec = d.StaffAdvances.FirstOrDefault(a => a.Id == id);
        if (rec is not null)
        {
            if (!string.IsNullOrWhiteSpace(rec.LinkedExpenseId))
                d.Expenses.RemoveAll(e => e.Id == rec.LinkedExpenseId);
            d.StaffAdvances.Remove(rec);
        }
        return true;
    });
    return Results.Ok(new { ok = true });
});

app.MapGet("/api/pos/attendance/csv", async (string? month, string? basis, DataStore db) =>
{
    var ym = string.IsNullOrWhiteSpace(month) ? EscPosPrinter.ToIst(DateTime.UtcNow).ToString("yyyy-MM") : month.Trim();
    var parts = ym.Split('-');
    int y = parts.Length == 2 && int.TryParse(parts[0], out var yy) ? yy : EscPosPrinter.ToIst(DateTime.UtcNow).Year;
    int m = parts.Length == 2 && int.TryParse(parts[1], out var mm) && mm is >= 1 and <= 12 ? mm : EscPosPrinter.ToIst(DateTime.UtcNow).Month;
    int daysInMonth = DateTime.DaysInMonth(y, m);
    decimal divDays = string.Equals(basis, "30", StringComparison.OrdinalIgnoreCase) ? 30m : daysInMonth;
    ym = $"{y:D4}-{m:D2}";

    var csv = await db.ReadAsync(d =>
    {
        var sb = new StringBuilder();
        sb.AppendLine("Name,Role,Phone,MonthlySalary,SalaryBasisDays,Present,HalfDay,Absent,PaidLeave,PaidDays,Earned,Bonus,CashAndExpensesTaken,NetPayable");
        foreach (var s in d.Staff.OrderBy(x => x.CreatedAtMs))
        {
            int p = 0, h = 0, a = 0, l = 0;
            for (int day = 1; day <= daysInMonth; day++)
            {
                if (d.Attendance.TryGetValue($"{s.Id}|{ym}-{day:D2}", out var code))
                {
                    if (code == "P") p++; else if (code == "H") h++; else if (code == "A") a++; else if (code == "L") l++;
                }
            }
            var paidDays = p + l + h * 0.5m;
            var earned = Math.Round((s.MonthlySalary / divDays) * paidDays, 0, MidpointRounding.AwayFromZero);
            var mAdv = d.StaffAdvances.Where(x => x.StaffId == s.Id && x.DateIso.StartsWith(ym)).ToList();
            var drawn = mAdv.Where(x => x.Type != "Bonus").Sum(x => x.Amount);
            var bonus = mAdv.Where(x => x.Type == "Bonus").Sum(x => x.Amount);
            var net = earned + bonus - drawn;
            sb.AppendLine($"{CsvEsc(s.Name)},{CsvEsc(s.Role)},{CsvEsc(s.Phone)},{s.MonthlySalary:0.00},{divDays:0},{p},{h},{a},{l},{paidDays:0.0},{earned:0.00},{bonus:0.00},{drawn:0.00},{net:0.00}");
        }
        return sb.ToString();
    });
    return Results.File(Encoding.UTF8.GetBytes(csv), "text/csv", $"restaurant-pos-attendance-{ym}.csv");
});

// ==================== CALENDAR-YEAR LEDGER & CSV EXPORTS ====================
app.MapGet("/api/pos/ledger/csv", async (string? date, string? month, int? year, int? days, DataStore db) =>
{
    var targetYear = year is >= 2000 and <= 2100 ? year.Value : EscPosPrinter.ToIst(DateTime.UtcNow).Year;
    var bills = await db.ReadAsync(d => d.Bills
        .Where(b =>
        {
            var iso = IstDateIso(b.SettledAtMs);
            if (!string.IsNullOrWhiteSpace(date)) return iso == date;
            if (!string.IsNullOrWhiteSpace(month)) return iso.StartsWith(month + "-", StringComparison.Ordinal);
            if (year.HasValue) return iso.StartsWith($"{targetYear}-", StringComparison.Ordinal);
            var winDays = Math.Clamp(days ?? 365, 1, 366);
            return LastDaysIst(winDays).Any(x => x.Iso == iso);
        })
        .OrderBy(b => b.BillNumber).ToList());
    var sb = new StringBuilder();
    sb.AppendLine("BillNo,Invoice,Date(IST),Time,Area,Customer,Mobile,StaffName,DeviceName,Items,Subtotal,Discount,GST,RoundOff,Mode,Cash,UPI,Card,BillAmount,RunningTotal,Status,CancelReason");
    decimal running = 0m;
    foreach (var b in bills)
    {
        var paid = b.Status == "paid";
        if (paid) running += b.GrandTotal;
        var ist = EscPosPrinter.ToIstMs(b.SettledAtMs);
        var cash = paid ? (b.PaymentMode == "Split" ? b.CashPaid : (b.PaymentMode == "Cash" ? b.GrandTotal : 0m)) : 0m;
        var upi = paid ? (b.PaymentMode == "Split" ? b.UpiPaid : (b.PaymentMode == "UPI" ? b.GrandTotal : 0m)) : 0m;
        var card = paid ? (b.PaymentMode == "Split" ? b.CardPaid : (b.PaymentMode == "Card" ? b.GrandTotal : 0m)) : 0m;
        sb.AppendLine($"{b.BillNumber},{b.InvoiceNo},{ist:yyyy-MM-dd},{ist:HH:mm},{CsvEsc(b.SpaceName)},{CsvEsc(b.CustomerName)},{CsvEsc(b.CustomerPhone)},{CsvEsc(b.StaffName)},{CsvEsc(b.DeviceName)},{b.Items.Sum(i => i.Quantity)},{b.Subtotal:0.00},{b.DiscountAmount:0.00},{(b.CgstAmount + b.SgstAmount):0.00},{b.RoundOff:0.00},{b.PaymentMode},{cash:0.00},{upi:0.00},{card:0.00},{b.GrandTotal:0.00},{running:0.00},{b.Status},{CsvEsc(b.CancelReason)}");
    }
    var tag = !string.IsNullOrWhiteSpace(date) ? date
        : !string.IsNullOrWhiteSpace(month) ? month
        : year.HasValue ? year.Value.ToString()
        : $"last-{Math.Clamp(days ?? 365, 1, 366)}d";
    return Results.File(Encoding.UTF8.GetBytes(sb.ToString()), "text/csv", $"restaurant-pos-ledger-{tag}.csv");
});

// ==================== PUBLIC GUEST QR TABLE ORDERING (ISOLATED & CACHED) ====================
byte[]? cachedOrderHtmlBytes = null;
var pubCamelOpts = new JsonSerializerOptions { PropertyNamingPolicy = JsonNamingPolicy.CamelCase };
var pubNoTableReasonJson = JsonSerializer.Serialize("Scan the QR code on your Cabin, Indoor Table, or Parcel counter to order.");
var pubOutdoorReasonJson = JsonSerializer.Serialize("For Outdoor seating, please place your order at the counter.");
(long Seq, long WebVer, string RestJson, string EcoMetaJson, string CatsJson, string ItemsJson, Dictionary<string, (string Json, string Type)> SpaceMap, ConcurrentDictionary<string, byte[]> ResponseBytes)? cachedPubMenu = null;
var pubMenuCacheLock = new object();

app.MapGet("/order", () =>
{
    if (cachedOrderHtmlBytes is null)
    {
        if (!embeddedMap.TryGetValue("order.html", out var resName))
            return Results.NotFound("Ordering page not found.");
        using var s = embeddedAsm.GetManifestResourceStream(resName);
        if (s is null) return Results.NotFound();
        using var ms = new MemoryStream();
        s.CopyTo(ms);
        cachedOrderHtmlBytes = ms.ToArray();
    }
    return Results.Bytes(cachedOrderHtmlBytes, "text/html; charset=utf-8");
});

app.MapGet("/api/public/menu", async (string? table, DataStore db) =>
{
    var curSeq = db.ChangeSeq;
    var snap = cachedPubMenu;
    if (snap is null || snap.Value.Seq != curSeq)
    {
        var built = await db.ReadAsync(d =>
        {
            var restJson = JsonSerializer.Serialize(new
            {
                name = d.Settings.Name,
                tagline = d.Settings.Tagline,
                phone = d.Settings.Phone,
                address = d.Settings.Address,
                language = d.Settings.Language
            }, pubCamelOpts);
            var ecoMetaJson = JsonSerializer.Serialize(new
            {
                ecosystemMode = d.Settings.Ecosystem.Mode,
                payment = new
                {
                    enabled = d.Settings.PaymentGateway.Enabled,
                    provider = d.Settings.PaymentGateway.Provider,
                    currency = d.Settings.PaymentGateway.Currency,
                    keyId = d.Settings.PaymentGateway.KeyId,
                    requirePrepay = d.Settings.PaymentGateway.Enabled && d.Settings.PaymentGateway.RequirePrepayForQr,
                    upiId = d.Settings.PaymentGateway.Provider == "upi" ? d.Settings.UpiId : "",
                    upiPayeeName = d.Settings.PaymentGateway.Provider == "upi" ? d.Settings.UpiPayeeName : ""
                },
                otp = new
                {
                    enabled = d.Settings.Otp.Enabled,
                    required = d.Settings.Otp.Enabled && (d.Settings.Otp.RequireOtpOnQrOrder || d.Settings.Otp.RequireOtpOnDomainAccess),
                    requireOnDomain = d.Settings.Otp.Enabled && d.Settings.Otp.RequireOtpOnDomainAccess,
                    provider = d.Settings.Otp.Provider
                }
            }, pubCamelOpts);
            var catsJson = JsonSerializer.Serialize(
                d.Categories.OrderBy(c => c.SortOrder).Select(c => new { c.Id, c.Name, c.Group, c.SortOrder }).ToList(), pubCamelOpts);
            var itemsJson = JsonSerializer.Serialize(
                d.MenuItems.OrderBy(m => m.SortOrder).Select(m => new
                {
                    m.Id, m.CategoryId, m.SubCategory, m.Name, m.TranslatedName, m.Description, m.Diet, m.Available,
                    variants = m.Variants.Select(v => new { v.Id, v.Label, v.Price }).ToList()
                }).ToList(), pubCamelOpts);
            var smap = new Dictionary<string, (string Json, string Type)>(StringComparer.OrdinalIgnoreCase);
            foreach (var sp in d.Spaces)
            {
                var entry = (JsonSerializer.Serialize(new { sp.Id, sp.Code, sp.Name, sp.Type }, pubCamelOpts), sp.Type);
                smap[sp.Id] = entry;
                if (!string.IsNullOrWhiteSpace(sp.Code)) smap[sp.Code] = entry;
            }
            return (db.ChangeSeq, d.WebMenuUpdatedAt, restJson, ecoMetaJson, catsJson, itemsJson, smap, new ConcurrentDictionary<string, byte[]>(StringComparer.OrdinalIgnoreCase));
        });
        lock (pubMenuCacheLock) cachedPubMenu = built;
        snap = built;
    }

    var code = SanitizeSingleLine(table, 24).ToUpperInvariant();
    var cacheKey = snap.Value.SpaceMap.ContainsKey(code) ? code : "__NONE__";
    var bytes = snap.Value.ResponseBytes.GetOrAdd(cacheKey, k =>
    {
        string spaceJson = "null";
        string spType = "";
        if (k != "__NONE__" && snap.Value.SpaceMap.TryGetValue(k, out var found))
        {
            spaceJson = found.Json;
            spType = found.Type;
        }
        var orderAllowed = spType is "cabin" or "table" or "parcel";
        var reasonJson = k == "__NONE__" ? pubNoTableReasonJson : (spType == "outdoor" ? pubOutdoorReasonJson : "\"\"");
        var metaInner = snap.Value.EcoMetaJson.Trim();
        metaInner = metaInner.Length > 2 ? metaInner[1..^1] + "," : "";
        var payload = $"{{\"restaurant\":{snap.Value.RestJson},{metaInner}\"space\":{spaceJson},\"orderAllowed\":{(orderAllowed ? "true" : "false")},\"reason\":{reasonJson},\"menuVersion\":{snap.Value.WebVer},\"categories\":{snap.Value.CatsJson},\"menuItems\":{snap.Value.ItemsJson}}}";
        return Encoding.UTF8.GetBytes(payload);
    });
    return Results.Bytes(bytes, "application/json; charset=utf-8");
});

app.MapGet("/api/public/menu-version", async (DataStore db) =>
{
    var ver = cachedPubMenu is not null && cachedPubMenu.Value.Seq == db.ChangeSeq
        ? cachedPubMenu.Value.WebVer
        : await db.ReadAsync(d => d.WebMenuUpdatedAt);
    return Results.Ok(new { menuVersion = ver });
});

app.MapPost("/api/public/verify", (PublicQrVerifyRequest req, HttpContext ctx) =>
{
    var clientIp = ClientIpKey(ctx);
    var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    if (qrVerifyRateLimit.Count > 300)
    {
        foreach (var kv in qrVerifyRateLimit)
            if (nowMs - kv.Value.WindowStartMs > 60_000) qrVerifyRateLimit.TryRemove(kv.Key, out _);
    }
    var vc = qrVerifyRateLimit.AddOrUpdate(
        clientIp,
        _ => (nowMs, 1),
        (_, prev) => nowMs - prev.WindowStartMs > 60_000 ? (nowMs, 1) : (prev.WindowStartMs, prev.Count + 1));
    if (vc.Count > 25)
        return Results.Json(new { ok = false, error = "Too many verification attempts. Please wait a minute." }, statusCode: 429);

    var nCheck = ValidateGuestName(req.CustomerName);
    if (!nCheck.Ok) return Results.BadRequest(new { ok = false, field = "name", error = nCheck.Error });
    var pCheck = ValidateIndianMobile(req.CustomerPhone);
    if (!pCheck.Ok) return Results.BadRequest(new { ok = false, field = "phone", error = pCheck.Error });
    return Results.Ok(new { ok = true, customerName = nCheck.Normalized, customerPhone = pCheck.Normalized, phoneDigits = pCheck.Digits10 });
});

app.MapPost("/api/public/order", async (PublicQrOrderRequest req, HttpContext ctx, DataStore db) =>
{
    if (req.Items is null || req.Items.Count == 0)
        return Results.BadRequest(new { error = "Add at least one dish to your order." });
    if (req.Items.Count > 40)
        return Results.BadRequest(new { error = "Maximum 40 dishes per QR order." });

    var nameCheck = ValidateGuestName(req.CustomerName);
    if (!nameCheck.Ok)
        return Results.BadRequest(new { field = "name", error = nameCheck.Error });
    var phoneCheck = ValidateIndianMobile(req.CustomerPhone);
    if (!phoneCheck.Ok)
        return Results.BadRequest(new { field = "phone", error = phoneCheck.Error });

    var ecoAndOtpSettings = await db.ReadAsync(d => d.Settings);
    var otpRequiredForQr = ecoAndOtpSettings.Otp.Enabled &&
                           (ecoAndOtpSettings.Otp.RequireOtpOnQrOrder || ecoAndOtpSettings.Otp.RequireOtpOnDomainAccess);
    var otpVerified = false;
    if (otpRequiredForQr)
    {
        ctx.Request.Cookies.TryGetValue(DomainOtpCookieName, out var otpTok);
        if (!otpSvc.ValidateDomainSession(otpTok))
            return Results.Json(new { otpRequired = true, error = "OTP verification required before placing your order." }, statusCode: 401);
        otpVerified = true;
    }

    var pgCfg = ecoAndOtpSettings.PaymentGateway;
    var payProvider = pgCfg.Enabled ? pgCfg.Provider : "none";
    var payStatus = "pay_at_counter";
    var payOrderId = SanitizeSingleLine(req.PaymentOrderId, 80);
    var payId = SanitizeSingleLine(req.PaymentId, 80);
    if (pgCfg.Enabled && pgCfg.RequirePrepayForQr)
    {
        if (pgCfg.Provider.Equals("razorpay", StringComparison.OrdinalIgnoreCase))
        {
            if (string.IsNullOrWhiteSpace(payOrderId) || string.IsNullOrWhiteSpace(payId) || string.IsNullOrWhiteSpace(req.PaymentSignature))
                return Results.BadRequest(new { paymentRequired = true, error = "Online payment via Razorpay is required before submitting this order." });
            if (!PaymentGatewayService.VerifyRazorpayCheckoutSignature(payOrderId, payId, req.PaymentSignature, pgCfg.KeySecret))
                return Results.Json(new { paymentRequired = true, error = "Payment signature verification failed." }, statusCode: 400);
            payStatus = "paid";
        }
        else if (pgCfg.Provider.Equals("upi", StringComparison.OrdinalIgnoreCase))
        {
            payStatus = string.IsNullOrWhiteSpace(payId) ? "pending" : "paid";
        }
        else
        {
            payStatus = string.IsNullOrWhiteSpace(payId) ? "pending" : "paid";
        }
    }
    else if (pgCfg.Enabled && !string.IsNullOrWhiteSpace(payOrderId) && !string.IsNullOrWhiteSpace(payId) &&
             pgCfg.Provider.Equals("razorpay", StringComparison.OrdinalIgnoreCase) &&
             PaymentGatewayService.VerifyRazorpayCheckoutSignature(payOrderId, payId, req.PaymentSignature ?? "", pgCfg.KeySecret))
    {
        payStatus = "paid";
    }

    var custName = nameCheck.Normalized;
    var custPhone = phoneCheck.Normalized;
    var safeNote = SanitizeSingleLine(req.Note, 120);
    var safeSpace = SanitizeSingleLine(req.SpaceId, 24);

    // Atomic per-IP rate-limit slot reservation BEFORE DB lock (prevents concurrent burst & invalid-item DoS!)
    var clientIp = ClientIpKey(ctx);
    var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    PruneRateLimits(qrRateLimit, nowMs);
    var allowedByRate = false;
    qrRateLimit.AddOrUpdate(
        clientIp,
        _ => { allowedByRate = true; return nowMs; },
        (_, prevMs) =>
        {
            if (nowMs - prevMs >= 8_000) { allowedByRate = true; return nowMs; }
            allowedByRate = false;
            return prevMs;
        });
    if (!allowedByRate)
        return Results.Json(new { error = "Please wait a few seconds before sending another order." }, statusCode: 429);

    var result = await db.WriteIfChangedAsync<(int StatusCode, string Error, PendingQrOrder? Order)>(d =>
    {
        var sp = d.Spaces.FirstOrDefault(s => s.Id.Equals(safeSpace, StringComparison.OrdinalIgnoreCase) || s.Code.Equals(safeSpace, StringComparison.OrdinalIgnoreCase));
        if (sp is null || (sp.Type != "cabin" && sp.Type != "table" && sp.Type != "parcel"))
            return ((400, "QR ordering is available for Cabins, Indoor Tables, and Parcel only. For Outdoor seating, please order at the counter.", null), false);

        // Flood protection: NEVER drop real waiting pending orders!
        var totalPending = d.PendingQrOrders.Count(q => q.Status == "pending");
        if (totalPending >= 40)
            return ((429, "Too many orders waiting for confirmation. Please inform our staff.", null), false);
        var spacePending = d.PendingQrOrders.Count(q => q.Status == "pending" && q.SpaceId == sp.Id);
        var maxPerSpace = sp.Type == "parcel" ? 12 : 5;
        if (spacePending >= maxPerSpace)
            return ((429, $"Too many pending orders for {sp.Name}. Please wait for staff confirmation.", null), false);

        var lines = new List<OrderLineItem>();
        int totalQty = 0;
        foreach (var it in req.Items.Take(40))
        {
            if (it.Quantity <= 0 || it.Quantity > 25) continue;
            if (totalQty + it.Quantity > 100) continue;
            var menu = d.MenuItems.FirstOrDefault(m => m.Id == it.MenuItemId);
            if (menu is null || !menu.Available) continue;
            var v = menu.Variants.FirstOrDefault(x => x.Id == it.VariantId) ?? menu.Variants.FirstOrDefault();
            if (v is null) continue;
            totalQty += it.Quantity;
            lines.Add(new OrderLineItem
            {
                LineId = Guid.NewGuid().ToString("N")[..10],
                MenuItemId = menu.Id,
                Name = menu.Name,
                VariantLabel = v.Label,
                Diet = menu.Diet,
                UnitPrice = v.Price,
                Quantity = it.Quantity,
                Note = SanitizeSingleLine(it.Note, 60),
                SentToKitchenQty = 0
            });
        }
        if (lines.Count == 0)
            return ((400, "Selected dishes are currently unavailable.", null), false);

        var est = lines.Sum(l => l.UnitPrice * l.Quantity);
        var qr = new PendingQrOrder
        {
            Id = $"qr-{Guid.NewGuid():N}"[..19], // 64-bit random ID (unpredictable)
            SpaceId = sp.Id,
            SpaceName = sp.Type == "parcel" ? "Parcel / Takeaway" : sp.Name,
            CustomerName = custName,
            CustomerPhone = custPhone,
            Note = safeNote,
            Items = lines,
            EstimatedTotal = est,
            Status = "pending",
            PaymentProvider = payProvider,
            PaymentStatus = payStatus,
            PaymentOrderId = payOrderId,
            PaymentId = payId,
            OtpVerified = otpVerified,
            ClientIp = clientIp,
            CreatedAtMs = nowMs,
            UpdatedAtMs = nowMs
        };
        d.PendingQrOrders.Insert(0, qr);
        // Prune ONLY handled history past 60; NEVER evict active pending orders!
        if (d.PendingQrOrders.Count > 60)
        {
            var keepPending = d.PendingQrOrders.Where(q => q.Status == "pending").ToList();
            var keepHistory = d.PendingQrOrders.Where(q => q.Status != "pending")
                .OrderByDescending(q => q.UpdatedAtMs)
                .Take(Math.Max(0, 60 - keepPending.Count))
                .ToList();
            d.PendingQrOrders = keepPending.Concat(keepHistory).OrderByDescending(q => q.CreatedAtMs).ToList();
        }
        return ((200, "", qr), true);
    });

    if (result.StatusCode != 200)
        return Results.Json(new { error = result.Error }, statusCode: result.StatusCode);
    return Results.Ok(new { ok = true, orderId = result.Order!.Id, status = result.Order.Status, spaceName = result.Order.SpaceName, estimatedTotal = result.Order.EstimatedTotal });
});

app.MapGet("/api/public/order-status/{id}", async (string id, HttpContext ctx, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(id) || id.Length < 10 || id.Length > 24 || !id.StartsWith("qr-", StringComparison.Ordinal))
        return Results.NotFound(new { error = "Order not found." });

    // Light per-IP status polling throttle (max 30 checks per 30s)
    var clientIp = ClientIpKey(ctx);
    var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    if (qrStatusRateLimit.Count > 300)
    {
        foreach (var kv in qrStatusRateLimit)
            if (nowMs - kv.Value.WindowStartMs > 60_000) qrStatusRateLimit.TryRemove(kv.Key, out _);
    }
    var cur = qrStatusRateLimit.AddOrUpdate(
        clientIp,
        _ => (nowMs, 1),
        (_, prev) => nowMs - prev.WindowStartMs > 30_000 ? (nowMs, 1) : (prev.WindowStartMs, prev.Count + 1));
    if (cur.Count > 30)
        return Results.Json(new { error = "Too many status requests." }, statusCode: 429);

    var st = await db.ReadAsync(d =>
    {
        var qr = d.PendingQrOrders.FirstOrDefault(q => q.Id == id);
        if (qr is null) return null;
        var isParcel = qr.SpaceId.Equals("PARCEL", StringComparison.OrdinalIgnoreCase);
        var activeOrd = isParcel
            ? d.ActiveOrders.FirstOrDefault(o => o.OrderType == "parcel" && !string.IsNullOrWhiteSpace(qr.CustomerPhone) && o.CustomerPhone == qr.CustomerPhone)
            : d.ActiveOrders.FirstOrDefault(o => o.SpaceId == qr.SpaceId || o.LinkedSpaceIds.Contains(qr.SpaceId));
        var runningTotal = isParcel || activeOrd is null ? 0m : BillingCalculator.Compute(activeOrd.Items, activeOrd.DiscountValue, activeOrd.DiscountType, activeOrd.ApplyGst, d.Settings).GrandTotal;
        return new
        {
            qr.Id,
            qr.Status,
            qr.SpaceName,
            qr.EstimatedTotal,
            runningTotal // staff name (HandledBy) intentionally omitted from public guest endpoint
        };
    });
    return st is null ? Results.NotFound(new { error = "Order not found." }) : Results.Ok(st);
});

app.MapPost("/api/pos/qr-orders/{id}/accept", async (string id, QrOrderActionRequest req, DataStore db) =>
{
    var res = await db.WriteAsync<(bool Ok, string Error, OrderRecord? Order, List<OrderLineItem> AddedItems, RestaurantSettings Settings)>(d =>
    {
        var qr = d.PendingQrOrders.FirstOrDefault(q => q.Id == id);
        if (qr is null) return (false, "QR order not found.", null, new(), d.Settings);
        if (qr.Status != "pending") return (false, $"Order already {qr.Status}.", null, new(), d.Settings);

        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var staff = string.IsNullOrWhiteSpace(req.StaffName) ? "Staff" : req.StaffName.Trim();
        var sp = d.Spaces.FirstOrDefault(s => s.Id == qr.SpaceId);

        var isParcel = sp?.Type == "parcel" || qr.SpaceId.Equals("PARCEL", StringComparison.OrdinalIgnoreCase);
        // Parcel QR orders always create a SEPARATE takeaway order (never merge two different customers!).
        // Cabin & Table QR orders attach to the existing open/running bill on that space.
        var ord = isParcel
            ? null
            : d.ActiveOrders.FirstOrDefault(o => o.SpaceId == qr.SpaceId || o.LinkedSpaceIds.Contains(qr.SpaceId));
        if (ord is null)
        {
            var token = d.NextOrderToken++;
            ord = new OrderRecord
            {
                Id = $"ord-{Guid.NewGuid():N}"[..12],
                TokenNumber = token,
                SpaceId = isParcel ? "PARCEL" : qr.SpaceId,
                SpaceName = isParcel
                    ? (string.IsNullOrWhiteSpace(qr.CustomerName) ? $"Parcel #{token}" : $"Parcel · {qr.CustomerName}")
                    : (sp?.Name ?? qr.SpaceName),
                OrderType = isParcel ? "parcel" : "dine-in",
                SeatSlot = !isParcel && sp?.Type == "table" ? 1 : 0,
                SeatLabel = !isParcel && sp?.Type == "table" ? "Group (4)" : "",
                Status = "running",
                CustomerName = qr.CustomerName,
                CustomerPhone = qr.CustomerPhone,
                Guests = isParcel ? 1 : (sp?.Type == "cabin" ? 2 : 4),
                ApplyGst = d.Settings.GstEnabledByDefault,
                Notes = qr.Note,
                StaffName = staff,
                DeviceName = d.Settings.MasterDeviceName,
                CreatedAtMs = nowMs,
                UpdatedAtMs = nowMs,
                Items = new List<OrderLineItem>()
            };
            d.ActiveOrders.Insert(0, ord);
        }
        else
        {
            ord.Status = "running";
            if (string.IsNullOrWhiteSpace(ord.CustomerName) && !string.IsNullOrWhiteSpace(qr.CustomerName))
                ord.CustomerName = qr.CustomerName;
            if (string.IsNullOrWhiteSpace(ord.CustomerPhone) && !string.IsNullOrWhiteSpace(qr.CustomerPhone))
                ord.CustomerPhone = qr.CustomerPhone;
            ord.UpdatedAtMs = nowMs;
        }

        var added = new List<OrderLineItem>();
        foreach (var it in qr.Items)
        {
            var clone = new OrderLineItem
            {
                LineId = Guid.NewGuid().ToString("N")[..10],
                MenuItemId = it.MenuItemId,
                Name = it.Name,
                VariantLabel = it.VariantLabel,
                Diet = it.Diet,
                UnitPrice = it.UnitPrice,
                Quantity = it.Quantity,
                Note = string.IsNullOrWhiteSpace(it.Note) ? qr.Note : it.Note,
                SentToKitchenQty = req.PrintKot == true ? it.Quantity : 0
            };
            ord.Items.Add(clone);
            added.Add(clone);
        }

        qr.Status = "accepted";
        qr.HandledBy = staff;
        qr.UpdatedAtMs = nowMs;
        return (true, "", ord, added, d.Settings);
    });

    if (!res.Ok) return Results.BadRequest(new { error = res.Error });

    PrintResult? printRes = null;
    if (req.PrintKot == true && res.Order is not null && res.AddedItems.Count > 0)
    {
        var (raw, prev) = EscPosPrinter.BuildKotSlip(res.Order, res.AddedItems, res.Settings);
        printRes = EscPosPrinter.SendBytes(raw, prev, res.Settings.Printer, $"KOT-{res.Order.TokenNumber}");
    }
    return Results.Ok(new { ok = true, order = res.Order, printResult = printRes });
});

app.MapPost("/api/pos/qr-orders/{id}/reject", async (string id, QrOrderActionRequest req, DataStore db) =>
{
    var ok = await db.WriteAsync(d =>
    {
        var qr = d.PendingQrOrders.FirstOrDefault(q => q.Id == id);
        if (qr is null || qr.Status != "pending") return false;
        qr.Status = "rejected";
        qr.HandledBy = string.IsNullOrWhiteSpace(req.StaffName) ? "Staff" : req.StaffName.Trim();
        qr.UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return true;
    });
    return ok ? Results.Ok(new { ok = true }) : Results.NotFound(new { error = "Pending QR order not found." });
});

app.MapPost("/api/pos/counter-balance", async (CounterBalanceUpsertRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.DateIso))
        return Results.BadRequest(new { error = "Date is required." });
    if (req.ClosingBalance < 0)
        return Results.BadRequest(new { error = "Balance cannot be negative." });
    var rec = await db.WriteAsync(d =>
    {
        var r = new CounterBalanceRecord
        {
            DateIso = req.DateIso.Trim(),
            ClosingBalance = Math.Round(req.ClosingBalance, 2),
            Note = (req.Note ?? "").Trim(),
            StaffName = string.IsNullOrWhiteSpace(req.StaffName) ? "Staff" : req.StaffName.Trim(),
            DeviceName = d.Settings.MasterDeviceName,
            UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        };
        d.CounterBalances[r.DateIso] = r;
        return r;
    });
    return Results.Ok(new { ok = true, record = rec });
});

app.MapGet("/api/pos/expenses/csv", async (string? date, string? month, DataStore db) =>
{
    var ym = !string.IsNullOrWhiteSpace(month) ? month.Trim() : EscPosPrinter.ToIst(DateTime.UtcNow).ToString("yyyy-MM");
    var exps = await db.ReadAsync(d => d.Expenses
        .Where(e => !string.IsNullOrWhiteSpace(date)
            ? e.DateIso == date
            : e.DateIso.StartsWith(ym + "-", StringComparison.Ordinal))
        .OrderBy(e => e.CreatedAtMs).ToList());
    var sb = new StringBuilder();
    sb.AppendLine("Date(IST),Time,Category,Title,Amount,Mode,StaffName,DeviceName,Note");
    foreach (var e in exps)
    {
        var ist = EscPosPrinter.ToIstMs(e.CreatedAtMs);
        sb.AppendLine($"{e.DateIso},{ist:HH:mm},{CsvEsc(e.Category)},{CsvEsc(e.Title)},{e.Amount:0.00},{e.PaymentMode},{CsvEsc(e.StaffName)},{CsvEsc(e.DeviceName)},{CsvEsc(e.Note)}");
    }
    var tag = string.IsNullOrWhiteSpace(date) ? ym : date;
    return Results.File(Encoding.UTF8.GetBytes(sb.ToString()), "text/csv", $"restaurant-pos-expenses-{tag}.csv");
});

// ==================== MENU, SETTINGS & BACKUP ====================
// Explicit push: bumps UpiUpdatedAt so every phone updates UPI ID & payee name on next sync ONLY when clicked
app.MapPost("/api/pos/upi/push", async (DataStore db) =>
{
    var res = await db.WriteAsync(d =>
    {
        if (string.IsNullOrWhiteSpace(d.Settings.UpiId) || !d.Settings.UpiId.Contains('@'))
            return (Ok: false, Ts: 0L, Upi: d.Settings.UpiId);
        d.UpiUpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return (Ok: true, Ts: d.UpiUpdatedAt, Upi: d.Settings.UpiId);
    });
    if (!res.Ok) return Results.BadRequest(new { error = "Save a valid UPI ID (with @) first." });
    return Results.Ok(new
    {
        ok = true,
        upiUpdatedAt = res.Ts,
        upiId = res.Upi,
        message = $"UPI ID '{res.Upi}' queued! Phones will update on their next sync."
    });
});

// Explicit push: bumps CatalogUpdatedAt (+ WebMenuUpdatedAt) so phones AND QR webpage update together
app.MapPost("/api/pos/catalog/push", async (DataStore db) =>
{
    var res = await db.WriteAsync(d =>
    {
        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        d.CatalogUpdatedAt = nowMs;
        d.WebMenuUpdatedAt = nowMs;
        return new { d.CatalogUpdatedAt, d.WebMenuUpdatedAt, menuCount = d.MenuItems.Count, spaceCount = d.Spaces.Count };
    });
    return Results.Ok(new
    {
        ok = true,
        catalogUpdatedAt = res.CatalogUpdatedAt,
        webMenuUpdatedAt = res.WebMenuUpdatedAt,
        menuCount = res.menuCount,
        spaceCount = res.spaceCount,
        message = $"Update sent! {res.menuCount} dishes & {res.spaceCount} tables updated on QR webpage & queued for all phones."
    });
});

// Explicit push for QR ordering webpage only (auto-refreshes open guest browsers within ~10s)
app.MapPost("/api/pos/web-menu/push", async (DataStore db) =>
{
    var res = await db.WriteAsync(d =>
    {
        d.WebMenuUpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return new { d.WebMenuUpdatedAt, menuCount = d.MenuItems.Count, catCount = d.Categories.Count };
    });
    return Results.Ok(new
    {
        ok = true,
        webMenuUpdatedAt = res.WebMenuUpdatedAt,
        menuCount = res.menuCount,
        catCount = res.catCount,
        message = $"QR webpage menu updated! {res.menuCount} dishes & {res.catCount} categories are now live."
    });
});

app.MapPost("/api/pos/menu/{id}/toggle", async (string id, MenuToggleRequest req, DataStore db) =>
{
    await db.WriteAsync(d =>
    {
        var m = d.MenuItems.FirstOrDefault(x => x.Id == id);
        if (m is not null) m.Available = req.Available;
        return true;
    });
    return Results.Ok(new { ok = true });
});

app.MapPost("/api/pos/menu/add", async (MenuAddRequest req, DataStore db) =>
{
    var hasVars = req.Variants is not null && req.Variants.Any(v => !string.IsNullOrWhiteSpace(v.Label) && v.Price > 0);
    if (string.IsNullOrWhiteSpace(req.Name) || (!hasVars && req.Price <= 0))
        return Results.BadRequest(new { error = "Dish name and positive price required." });
    var item = await db.WriteAsync(d =>
    {
        var id = $"bm-m-{Guid.NewGuid():N}"[..11];
        var variants = hasVars
            ? req.Variants!.Where(v => !string.IsNullOrWhiteSpace(v.Label) && v.Price > 0)
                .Select((v, i) => new MenuVariant { Id = $"{id}-v{i + 1}", Label = v.Label.Trim(), Price = v.Price }).ToList()
            : new List<MenuVariant> { new() { Id = $"{id}-v1", Label = string.IsNullOrWhiteSpace(req.Label) ? "Regular" : req.Label, Price = req.Price } };
        var m = new MenuItem
        {
            Id = id,
            CategoryId = string.IsNullOrWhiteSpace(req.CategoryId) ? "cat-beverages" : req.CategoryId,
            SubCategory = (req.SubCategory ?? "").Trim(),
            Name = req.Name.Trim(),
            Diet = string.IsNullOrWhiteSpace(req.Diet) ? "veg" : req.Diet,
            Available = true,
            SortOrder = 0,
            Variants = variants
        };
        d.MenuItems.Insert(0, m);
        return m;
    });
    return Results.Ok(new { ok = true, item });
});

app.MapPut("/api/pos/menu/{id}", async (string id, MenuUpdateRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.Name) || req.Variants is null || req.Variants.Count == 0)
        return Results.BadRequest(new { error = "Name and at least one variant price required." });
    var updated = await db.WriteAsync(d =>
    {
        var m = d.MenuItems.FirstOrDefault(x => x.Id == id);
        if (m is null) return (MenuItem?)null;
        m.Name = req.Name.Trim();
        if (!string.IsNullOrWhiteSpace(req.CategoryId)) m.CategoryId = req.CategoryId;
        if (req.SubCategory is not null) m.SubCategory = req.SubCategory.Trim();
        m.Diet = string.IsNullOrWhiteSpace(req.Diet) ? m.Diet : req.Diet;
        m.Description = (req.Description ?? "").Trim();
        m.Available = req.Available;
        m.Variants = req.Variants
            .Where(v => !string.IsNullOrWhiteSpace(v.Label) && v.Price > 0)
            .Select((v, i) => new MenuVariant { Id = string.IsNullOrWhiteSpace(v.Id) ? $"{m.Id}-v{i + 1}-{Random.Shared.Next(100,999)}" : v.Id, Label = v.Label.Trim(), Price = v.Price })
            .ToList();
        return m;
    });
    return updated is null ? Results.NotFound(new { error = "Menu item not found." }) : Results.Ok(new { ok = true, item = updated });
});

app.MapDelete("/api/pos/menu/{id}", async (string id, DataStore db) =>
{
    await db.WriteAsync(d => d.MenuItems.RemoveAll(m => m.Id == id) > 0);
    return Results.Ok(new { ok = true });
});

app.MapPost("/api/pos/categories", async (CategoryCreateRequest req, DataStore db) =>
{
    var cleanName = (req.Name ?? "").Trim();
    if (cleanName.Length < 2)
        return Results.BadRequest(new { error = "Category name must be at least 2 characters." });
    var cleanGroup = string.IsNullOrWhiteSpace(req.Group) ? "Other / Extra" : req.Group.Trim();
    var res = await db.WriteAsync<(bool Ok, string Error, MenuCategory? Cat)>(d =>
    {
        if (d.Categories.Any(c => c.Name.Equals(cleanName, StringComparison.OrdinalIgnoreCase)))
            return (false, $"Category \"{cleanName}\" already exists.", null);
        var slug = new string(cleanName.ToLowerInvariant().Select(ch => char.IsLetterOrDigit(ch) ? ch : '-').ToArray()).Trim('-');
        while (slug.Contains("--")) slug = slug.Replace("--", "-");
        if (slug.Length > 20) slug = slug[..20].Trim('-');
        var id = $"cat-custom-{(string.IsNullOrWhiteSpace(slug) ? Guid.NewGuid().ToString("N")[..6] : slug)}";
        if (d.Categories.Any(c => c.Id.Equals(id, StringComparison.OrdinalIgnoreCase)))
            id = $"{id}-{Guid.NewGuid().ToString("N")[..4]}";
        var cat = new MenuCategory
        {
            Id = id,
            Name = cleanName,
            Group = cleanGroup,
            SortOrder = d.Categories.Count > 0 ? d.Categories.Max(c => c.SortOrder) + 1 : 1
        };
        d.Categories.Add(cat);
        return (true, "", cat);
    });
    if (!res.Ok) return Results.BadRequest(new { error = res.Error });
    return Results.Ok(new { ok = true, category = res.Cat });
});

app.MapDelete("/api/pos/categories/{id}", async (string id, DataStore db) =>
{
    var res = await db.WriteAsync<(bool Ok, string Error)>(d =>
    {
        var cat = d.Categories.FirstOrDefault(c => c.Id == id);
        if (cat is null) return (false, "Category not found.");
        if (!cat.Id.StartsWith("cat-custom-", StringComparison.OrdinalIgnoreCase))
            return (false, "Built-in categories cannot be deleted.");
        var usedCount = d.MenuItems.Count(m => m.CategoryId == id);
        if (usedCount > 0)
            return (false, $"Move or delete the {usedCount} item(s) in \"{cat.Name}\" first.");
        d.Categories.Remove(cat);
        return (true, "");
    });
    return res.Ok ? Results.Ok(new { ok = true }) : Results.BadRequest(new { error = res.Error });
});

app.MapPost("/api/pos/spaces", async (SpaceUpsertRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.Name)) return Results.BadRequest(new { error = "Table name required." });
    var created = await db.WriteAsync(d =>
    {
        var type = req.Type is "cabin" or "table" or "outdoor" ? req.Type : "table";
        var prefix = type == "cabin" ? "C" : type == "outdoor" ? "O" : "T";
        var nextIdx = d.Spaces.Count(s => s.Type == type) + 1;
        var id = $"{prefix}{nextIdx}-{Guid.NewGuid():N}"[..8].ToUpperInvariant();
        var sp = new DiningSpace
        {
            Id = id,
            Code = string.IsNullOrWhiteSpace(req.Code) ? $"{prefix}{nextIdx}" : req.Code.Trim().ToUpperInvariant(),
            Name = req.Name.Trim(),
            Type = type,
            Capacity = Math.Clamp(req.Capacity, 1, 30),
            CabinCharge = type == "cabin" ? (req.CabinCharge > 0 ? req.CabinCharge : d.Settings.CabinHourlyRate) : 0m,
            Description = (req.Description ?? "").Trim(),
            SortOrder = d.Spaces.Count > 0 ? d.Spaces.Max(s => s.SortOrder) + 1 : 1
        };
        d.Spaces.Add(sp);
        return sp;
    });
    return Results.Ok(new { ok = true, space = created });
});

app.MapPut("/api/pos/spaces/{id}", async (string id, SpaceUpsertRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.Name)) return Results.BadRequest(new { error = "Name required." });
    var updated = await db.WriteAsync(d =>
    {
        var sp = d.Spaces.FirstOrDefault(s => s.Id == id);
        if (sp is null) return (DiningSpace?)null;
        if (!string.IsNullOrWhiteSpace(req.Code)) sp.Code = req.Code.Trim().ToUpperInvariant();
        sp.Name = req.Name.Trim();
        if (req.Type is "cabin" or "table" or "outdoor" or "parcel") sp.Type = req.Type;
        sp.Capacity = Math.Clamp(req.Capacity, 0, 40);
        sp.CabinCharge = sp.Type == "cabin" ? Math.Max(0m, req.CabinCharge) : 0m;
        sp.Description = (req.Description ?? "").Trim();
        return sp;
    });
    return updated is null ? Results.NotFound(new { error = "Space not found." }) : Results.Ok(new { ok = true, space = updated });
});

app.MapDelete("/api/pos/spaces/{id}", async (string id, DataStore db) =>
{
    var err = await db.WriteAsync<string?>(d =>
    {
        if (id == "PARCEL") return "Cannot delete Takeaway / Parcel counter.";
        if (d.ActiveOrders.Any(o => o.SpaceId == id || o.LinkedSpaceIds.Contains(id)))
            return "Settle or clear open bills on this table first.";
        d.Spaces.RemoveAll(s => s.Id == id);
        return null;
    });
    return err is not null ? Results.Conflict(new { error = err }) : Results.Ok(new { ok = true });
});

app.MapPost("/api/public/otp/send", async (OtpSendRequest req, HttpContext ctx, DataStore db) =>
{
    var settings = await db.ReadAsync(d => d.Settings);
    if (!settings.Otp.Enabled)
        return Results.BadRequest(new { ok = false, error = "OTP verification is disabled." });
    var pCheck = ValidateIndianMobile(req.Target);
    if (!pCheck.Ok) return Results.BadRequest(new { ok = false, error = pCheck.Error });
    var res = await otpSvc.SendOtpAsync("public", pCheck.Digits10, ClientIpKey(ctx), settings, allowDevCodeEcho: false);
    return Results.Json(new { ok = res.Ok, message = res.Message }, statusCode: res.StatusCode);
});

app.MapPost("/api/public/otp/verify", async (OtpVerifyRequest req, HttpContext ctx, DataStore db) =>
{
    var settings = await db.ReadAsync(d => d.Settings);
    var pCheck = ValidateIndianMobile(req.Target);
    if (!pCheck.Ok) return Results.BadRequest(new { ok = false, error = pCheck.Error });
    var v = otpSvc.VerifyOtp("public", pCheck.Digits10, req.Code, settings.Otp);
    if (!v.Ok) return Results.Json(new { ok = false, error = v.Message }, statusCode: v.StatusCode);
    var tok = otpSvc.IssueDomainSession(pCheck.Digits10, hours: 4);
    ctx.Response.Cookies.Append(DomainOtpCookieName, tok, new CookieOptions
    {
        HttpOnly = true,
        SameSite = SameSiteMode.Strict,
        Expires = DateTimeOffset.UtcNow.AddHours(4),
        Path = "/"
    });
    return Results.Ok(new { ok = true, message = "Phone verified." });
});

app.MapPost("/api/public/payment/create-order", async (PublicPaymentOrderRequest req, DataStore db) =>
{
    if (req.Items is null || req.Items.Count == 0 || req.Items.Count > 40)
        return Results.BadRequest(new { error = "Add valid items before starting payment." });

    var prep = await db.ReadAsync(d =>
    {
        var pg = d.Settings.PaymentGateway;
        if (!pg.Enabled) return (Ok: false, Status: 400, Error: "Online payment is not enabled.", Total: 0m, Settings: d.Settings);
        decimal total = 0m;
        int qty = 0;
        foreach (var it in req.Items.Take(40))
        {
            if (it.Quantity <= 0 || it.Quantity > 25 || qty + it.Quantity > 100) continue;
            var menu = d.MenuItems.FirstOrDefault(m => m.Id == it.MenuItemId);
            if (menu is null || !menu.Available) continue;
            var v = menu.Variants.FirstOrDefault(x => x.Id == it.VariantId) ?? menu.Variants.FirstOrDefault();
            if (v is null) continue;
            qty += it.Quantity;
            total += v.Price * it.Quantity;
        }
        if (total <= 0) return (Ok: false, Status: 400, Error: "Selected dishes are unavailable.", Total: 0m, Settings: d.Settings);
        return (Ok: true, Status: 200, Error: "", Total: Math.Round(total, 2), Settings: d.Settings);
    });
    if (!prep.Ok) return Results.Json(new { error = prep.Error }, statusCode: prep.Status);

    var receiptId = $"qr-{DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()}";
    var pgCfg = prep.Settings.PaymentGateway;
    if (pgCfg.Provider.Equals("razorpay", StringComparison.OrdinalIgnoreCase))
    {
        var r = await PaymentGatewayService.CreateRazorpayOrderAsync(pgCfg, prep.Total, receiptId);
        if (!r.Ok) return Results.Json(new { error = r.Error }, statusCode: 502);
        return Results.Ok(new
        {
            ok = true,
            provider = "razorpay",
            keyId = pgCfg.KeyId,
            providerOrderId = r.ProviderOrderId,
            amountPaise = (long)Math.Round(prep.Total * 100m, 0),
            amountInr = prep.Total,
            currency = string.IsNullOrWhiteSpace(pgCfg.Currency) ? "INR" : pgCfg.Currency,
            restaurantName = prep.Settings.Name
        });
    }
    if (pgCfg.Provider.Equals("upi", StringComparison.OrdinalIgnoreCase))
    {
        var upiUrl = $"upi://pay?pa={Uri.EscapeDataString(prep.Settings.UpiId)}&pn={Uri.EscapeDataString(prep.Settings.UpiPayeeName)}&am={prep.Total:0.00}&cu=INR&tn={Uri.EscapeDataString(receiptId)}";
        return Results.Ok(new { ok = true, provider = "upi", providerOrderId = receiptId, amountInr = prep.Total, upiUrl, upiId = prep.Settings.UpiId });
    }
    return Results.Ok(new { ok = true, provider = pgCfg.Provider, providerOrderId = receiptId, amountInr = prep.Total, currency = pgCfg.Currency, keyId = pgCfg.KeyId });
});

app.MapPost("/api/public/payment/verify", async (PaymentVerifyRequest req, DataStore db) =>
{
    var pg = await db.ReadAsync(d => d.Settings.PaymentGateway);
    if (!pg.Enabled) return Results.BadRequest(new { ok = false, error = "Payment gateway not enabled." });
    if (pg.Provider.Equals("razorpay", StringComparison.OrdinalIgnoreCase))
    {
        var valid = PaymentGatewayService.VerifyRazorpayCheckoutSignature(req.ProviderOrderId, req.PaymentId, req.Signature, pg.KeySecret);
        if (!valid) return Results.Json(new { ok = false, error = "Invalid Razorpay signature." }, statusCode: 400);
    }
    await db.WriteIfChangedAsync(d =>
    {
        var qr = d.PendingQrOrders.FirstOrDefault(q => q.Id == req.OrderId || (!string.IsNullOrEmpty(req.ProviderOrderId) && q.PaymentOrderId == req.ProviderOrderId));
        if (qr is null) return (false, false);
        qr.PaymentStatus = "paid";
        qr.PaymentId = SanitizeSingleLine(req.PaymentId, 80);
        qr.PaymentOrderId = SanitizeSingleLine(req.ProviderOrderId, 80);
        qr.UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return (true, true);
    });
    return Results.Ok(new { ok = true, status = "paid" });
});

app.MapPost("/api/webhooks/razorpay", async (HttpContext ctx, DataStore db) =>
{
    using var sr = new StreamReader(ctx.Request.Body, Encoding.UTF8);
    var rawBody = await sr.ReadToEndAsync();
    var sig = ctx.Request.Headers["X-Razorpay-Signature"].FirstOrDefault() ?? "";
    var secret = await db.ReadAsync(d => d.Settings.PaymentGateway.WebhookSecret);
    if (!PaymentGatewayService.VerifyWebhookSignature(rawBody, sig, secret))
        return Results.Json(new { ok = false, error = "Invalid webhook signature." }, statusCode: 401);

    try
    {
        using var doc = JsonDocument.Parse(rawBody);
        var evt = doc.RootElement.TryGetProperty("event", out var ev) ? ev.GetString() ?? "" : "";
        if (evt is "payment.captured" or "order.paid")
        {
            var payEntity = doc.RootElement.GetProperty("payload").GetProperty("payment").GetProperty("entity");
            var orderId = payEntity.TryGetProperty("order_id", out var oi) ? oi.GetString() ?? "" : "";
            var payId = payEntity.TryGetProperty("id", out var pi) ? pi.GetString() ?? "" : "";
            if (!string.IsNullOrWhiteSpace(orderId))
            {
                await db.WriteIfChangedAsync(d =>
                {
                    var qr = d.PendingQrOrders.FirstOrDefault(q => q.PaymentOrderId == orderId);
                    if (qr is null) return (false, false);
                    qr.PaymentStatus = "paid";
                    qr.PaymentId = payId;
                    qr.UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                    return (true, true);
                });
            }
        }
        return Results.Ok(new { ok = true });
    }
    catch (Exception ex) { return Results.BadRequest(new { ok = false, error = ex.Message }); }
});

app.MapPost("/api/pos/otp/generate-totp", async (DataStore db) =>
{
    var secret = OtpService.GenerateTotpSecret();
    var brand = await db.WriteAsync(d =>
    {
        d.Settings.Otp.TotpSecret = secret;
        d.Settings.Otp.Provider = "totp";
        return d.Settings.Name;
    });
    var issuer = Uri.EscapeDataString(string.IsNullOrWhiteSpace(brand) ? "UniversalPOS" : brand);
    var otpauth = $"otpauth://totp/{issuer}:Admin?secret={secret}&issuer={issuer}&algorithm=SHA1&digits=6&period=30";
    return Results.Ok(new { ok = true, secret, otpauthUri = otpauth });
});

app.MapPost("/api/pos/ecosystem/validate", async (DataStore db) =>
{
    var s = await db.ReadAsync(d => d.Settings);
    var errs = PaymentGatewayService.ValidateEcosystemForOnline(s);
    return Results.Ok(new { valid = errs.Count == 0, mode = s.Ecosystem.Mode, errors = errs });
});

app.MapPut("/api/pos/settings", async (SettingsUpdateRequest req, DataStore db) =>
{
    var res = await db.WriteIfChangedAsync<(bool Ok, List<string> Errors, RestaurantSettings Settings)>(d =>
    {
        var s = d.Settings;
        var candidateEco = req.Ecosystem is null ? s.Ecosystem : new EcosystemSettings
        {
            Mode = (req.Ecosystem.Mode ?? "offline").Trim().ToLowerInvariant() == "online" ? "online" : "offline",
            PublicDomain = (req.Ecosystem.PublicDomain ?? "").Trim().TrimEnd('/'),
            AllowedDomains = (req.Ecosystem.AllowedDomains ?? "").Trim(),
            AllowPublicQrOrders = req.Ecosystem.AllowPublicQrOrders,
            RequireSyncApiKeyOnline = req.Ecosystem.RequireSyncApiKeyOnline,
            SyncApiKey = IsSecretPlaceholder(req.Ecosystem.SyncApiKey) ? s.Ecosystem.SyncApiKey : req.Ecosystem.SyncApiKey.Trim()
        };
        var candidatePg = req.PaymentGateway is null ? s.PaymentGateway : new PaymentGatewaySettings
        {
            Enabled = req.PaymentGateway.Enabled,
            Provider = string.IsNullOrWhiteSpace(req.PaymentGateway.Provider) ? "none" : req.PaymentGateway.Provider.Trim().ToLowerInvariant(),
            Currency = string.IsNullOrWhiteSpace(req.PaymentGateway.Currency) ? "INR" : req.PaymentGateway.Currency.Trim().ToUpperInvariant(),
            KeyId = (req.PaymentGateway.KeyId ?? "").Trim(),
            KeySecret = IsSecretPlaceholder(req.PaymentGateway.KeySecret) ? s.PaymentGateway.KeySecret : req.PaymentGateway.KeySecret.Trim(),
            WebhookSecret = IsSecretPlaceholder(req.PaymentGateway.WebhookSecret) ? s.PaymentGateway.WebhookSecret : req.PaymentGateway.WebhookSecret.Trim(),
            RequirePrepayForQr = req.PaymentGateway.RequirePrepayForQr
        };
        var candidateOtp = req.Otp is null ? s.Otp : new OtpSettings
        {
            Enabled = req.Otp.Enabled,
            Provider = string.IsNullOrWhiteSpace(req.Otp.Provider) ? "none" : req.Otp.Provider.Trim().ToLowerInvariant(),
            RequireOtpOnAdminLogin = req.Otp.RequireOtpOnAdminLogin,
            RequireOtpOnStaffLogin = req.Otp.RequireOtpOnStaffLogin,
            RequireOtpOnQrOrder = req.Otp.RequireOtpOnQrOrder,
            RequireOtpOnDomainAccess = req.Otp.RequireOtpOnDomainAccess,
            FirstMasterLoginCompleted = s.Otp.FirstMasterLoginCompleted || req.Otp.FirstMasterLoginCompleted,
            AdminOtpMobile = (req.Otp.AdminOtpMobile ?? "").Trim(),
            AdminOtpEmail = (req.Otp.AdminOtpEmail ?? "").Trim(),
            AdminOtpChannel = string.IsNullOrWhiteSpace(req.Otp.AdminOtpChannel) ? "auto" : req.Otp.AdminOtpChannel.Trim().ToLowerInvariant(),
            ApiKey = IsSecretPlaceholder(req.Otp.ApiKey) ? s.Otp.ApiKey : req.Otp.ApiKey.Trim(),
            SenderId = (req.Otp.SenderId ?? "").Trim(),
            WebhookUrl = (req.Otp.WebhookUrl ?? "").Trim(),
            TotpSecret = IsSecretPlaceholder(req.Otp.TotpSecret) ? s.Otp.TotpSecret : req.Otp.TotpSecret.Trim().ToUpperInvariant(),
            SmtpHost = (req.Otp.SmtpHost ?? "").Trim(),
            SmtpPort = req.Otp.SmtpPort is > 0 and <= 65535 ? req.Otp.SmtpPort : 587,
            SmtpUser = (req.Otp.SmtpUser ?? "").Trim(),
            SmtpPassword = IsSecretPlaceholder(req.Otp.SmtpPassword) ? s.Otp.SmtpPassword : req.Otp.SmtpPassword.Trim(),
            SmtpFromEmail = (req.Otp.SmtpFromEmail ?? "").Trim(),
            SmtpUseSsl = req.Otp.SmtpUseSsl,
            OtpTtlSeconds = Math.Clamp(req.Otp.OtpTtlSeconds, 60, 900),
            RecoveryCodeHashes = s.Otp.RecoveryCodeHashes ?? new List<string>()
        };

        var checkSnap = new RestaurantSettings
        {
            UpiId = req.UpiId is not null ? req.UpiId.Trim() : s.UpiId,
            Ecosystem = candidateEco,
            PaymentGateway = candidatePg,
            Otp = candidateOtp
        };
        if (candidateEco.Mode == "online")
        {
            var errs = PaymentGatewayService.ValidateEcosystemForOnline(checkSnap);
            if (errs.Count > 0) return ((false, errs, s), false);
        }

        if (req.Name is not null) s.Name = req.Name.Trim();
        if (req.Tagline is not null) s.Tagline = req.Tagline.Trim();
        if (req.Address is not null) s.Address = req.Address.Trim();
        if (req.PlusCode is not null) s.PlusCode = req.PlusCode.Trim();
        if (req.Phone is not null) s.Phone = req.Phone.Trim();
        if (req.Gstin is not null) s.Gstin = req.Gstin.Trim();
        if (req.Fssai is not null) s.Fssai = req.Fssai.Trim();
        if (req.GstEnabledByDefault.HasValue) s.GstEnabledByDefault = req.GstEnabledByDefault.Value;
        if (req.CgstPercent.HasValue) s.CgstPercent = req.CgstPercent.Value;
        if (req.SgstPercent.HasValue) s.SgstPercent = req.SgstPercent.Value;
        if (req.AutoRoundOff.HasValue) s.AutoRoundOff = req.AutoRoundOff.Value;
        if (req.UpiId is not null) s.UpiId = req.UpiId.Trim();
        if (req.UpiPayeeName is not null) s.UpiPayeeName = req.UpiPayeeName.Trim();
        if (req.CabinHourlyRate.HasValue && req.CabinHourlyRate.Value > 0)
        {
            s.CabinHourlyRate = req.CabinHourlyRate.Value;
            foreach (var c in d.Spaces.Where(sp => sp.Type == "cabin"))
                c.CabinCharge = req.CabinHourlyRate.Value;
        }
        if (req.ReceiptFooter is not null) s.ReceiptFooter = req.ReceiptFooter.Trim();
        if (req.ReceiptSubFooter is not null) s.ReceiptSubFooter = req.ReceiptSubFooter.Trim();
        if (req.SyncIntervalSeconds.HasValue) s.SyncIntervalSeconds = Math.Clamp(req.SyncIntervalSeconds.Value, 5, 300);
        if (req.PreferredWifiSsid is not null) s.PreferredWifiSsid = req.PreferredWifiSsid.Trim();
        if (req.GuestWifiSsid is not null) s.GuestWifiSsid = req.GuestWifiSsid.Trim();
        if (req.GuestWifiPassword is not null) s.GuestWifiPassword = req.GuestWifiPassword;
        if (req.QrOrderBaseUrl is not null && !string.IsNullOrWhiteSpace(req.QrOrderBaseUrl)) s.QrOrderBaseUrl = req.QrOrderBaseUrl.Trim().TrimEnd('/');
        if (req.AutoStartMobileTunnel.HasValue) s.AutoStartMobileTunnel = req.AutoStartMobileTunnel.Value;
        if (req.Printer is not null) s.Printer = req.Printer;
        if (req.Language is "en" or "hi" or "bilingual") s.Language = req.Language;
        if (req.DailyEmailEnabled.HasValue) s.DailyEmailEnabled = req.DailyEmailEnabled.Value;
        if (req.DailyEmailRecipient is not null) s.DailyEmailRecipient = req.DailyEmailRecipient.Trim();
        if (req.DailyEmailHourIst.HasValue) s.DailyEmailHourIst = Math.Clamp(req.DailyEmailHourIst.Value, 0, 23);
        if (!IsSecretPlaceholder(req.BackupEncryptionPassphrase)) s.BackupEncryptionPassphrase = req.BackupEncryptionPassphrase!.Trim();
        if (req.Branch is not null)
        {
            s.Branch = new BranchSettings
            {
                BranchId = string.IsNullOrWhiteSpace(req.Branch.BranchId) ? "main" : req.Branch.BranchId.Trim(),
                BranchName = string.IsNullOrWhiteSpace(req.Branch.BranchName) ? "Main Branch" : req.Branch.BranchName.Trim(),
                IsCentralHub = req.Branch.IsCentralHub,
                CentralHubUrl = (req.Branch.CentralHubUrl ?? "").Trim().TrimEnd('/'),
                HubApiKey = IsSecretPlaceholder(req.Branch.HubApiKey) ? s.Branch.HubApiKey : req.Branch.HubApiKey.Trim()
            };
        }
        s.Ecosystem = candidateEco;
        s.PaymentGateway = candidatePg;
        s.Otp = candidateOtp;
        AdvancedFeatures.AppendAudit(d, "SETTINGS_UPDATED", "Admin", s.MasterDeviceName, "settings", $"Settings saved (mode={s.Ecosystem.Mode}, lang={s.Language})");
        return ((true, new List<string>(), s), true);
    });
    if (!res.Ok)
        return Results.BadRequest(new { ok = false, error = string.Join(" ", res.Errors), errors = res.Errors });
    RefreshEcoSnap(res.Settings);
    return Results.Ok(new { ok = true, settings = SafeSettings(res.Settings) });
});

app.MapGet("/api/pos/backup", async (DataStore db) =>
{
    var json = await db.ExportBackupJsonAsync();
    return Results.File(Encoding.UTF8.GetBytes(json), "application/json", $"restaurant-pos-backup-{EscPosPrinter.ToIst(DateTime.UtcNow):yyyy-MM-dd}.json");
});

app.MapPost("/api/pos/restore", async (HttpContext ctx, DataStore db) =>
{
    using var sr = new StreamReader(ctx.Request.Body, Encoding.UTF8);
    var json = await sr.ReadToEndAsync();
    if (string.IsNullOrWhiteSpace(json)) return Results.BadRequest(new { error = "Empty JSON." });
    try
    {
        await db.MergeRestoreBackupAsync(json);
        return Results.Ok(new { ok = true });
    }
    catch (Exception ex)
    {
        return Results.BadRequest(new { error = $"Invalid backup JSON: {ex.Message}" });
    }
});

// ==================== 1. KITCHEN DISPLAY SYSTEM (KDS) ====================
app.MapGet("/kitchen", () =>
{
    if (!embeddedMap.TryGetValue("kitchen.html", out var resName))
        return Results.NotFound("Kitchen display page not found.");
    using var s = embeddedAsm.GetManifestResourceStream(resName);
    if (s is null) return Results.NotFound();
    using var ms = new MemoryStream();
    s.CopyTo(ms);
    return Results.Bytes(ms.ToArray(), "text/html; charset=utf-8");
});

app.MapGet("/api/kitchen/orders", async (DataStore db) =>
{
    var data = await db.ReadAsync(d =>
    {
        var transMap = d.MenuItems.ToDictionary(m => m.Id, m => m.TranslatedName ?? "", StringComparer.OrdinalIgnoreCase);
        var orders = d.ActiveOrders
            .Where(o => o.KitchenStatus != "served")
            .OrderBy(o => o.CreatedAtMs)
            .Select(o => new
            {
                o.Id,
                o.TokenNumber,
                o.SpaceName,
                o.OrderType,
                o.Status,
                kitchenStatus = string.IsNullOrWhiteSpace(o.KitchenStatus) ? "preparing" : o.KitchenStatus,
                o.CreatedAtMs,
                o.UpdatedAtMs,
                o.Notes,
                items = o.Items.Where(i => i.MenuItemId != "cabin-fee").Select(i => new
                {
                    i.Name,
                    translatedName = transMap.TryGetValue(i.MenuItemId, out var tn) ? tn : "",
                    i.VariantLabel,
                    i.Quantity,
                    i.Note
                }).ToList()
            }).ToList();
        return new { restaurant = d.Settings.Name, language = d.Settings.Language, serverTimeMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(), orders };
    });
    return Results.Ok(data);
});

app.MapPost("/api/kitchen/orders/{id}/status", async (string id, KitchenStatusRequest req, HttpContext ctx, DataStore db) =>
{
    var ip = ClientIpKey(ctx);
    var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    var kc = kdsRateLimit.AddOrUpdate(ip, _ => (nowMs, 1), (_, prev) => nowMs - prev.WindowStartMs > 60_000 ? (nowMs, 1) : (prev.WindowStartMs, prev.Count + 1));
    if (kc.Count > 120) return Results.Json(new { error = "Too many KDS status updates." }, statusCode: 429);

    var clean = (req.Status ?? "").Trim().ToLowerInvariant();
    if (clean is not ("preparing" or "ready" or "served"))
        return Results.BadRequest(new { error = "Status must be preparing, ready, or served." });
    var ok = await db.WriteAsync(d =>
    {
        var ord = d.ActiveOrders.FirstOrDefault(o => o.Id == id);
        if (ord is null) return false;
        ord.KitchenStatus = clean;
        ord.UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return true;
    });
    return ok ? Results.Ok(new { ok = true, id, kitchenStatus = clean }) : Results.NotFound(new { error = "Order not found." });
});

// ==================== 2. ENCRYPTED BACKUP & DAILY P&L EMAIL ====================
app.MapPost("/api/pos/backup/encrypted", async (EncryptedBackupRequest req, DataStore db) =>
{
    try
    {
        var pass = !string.IsNullOrWhiteSpace(req.Passphrase) ? req.Passphrase.Trim()
            : await db.ReadAsync(d => d.Settings.BackupEncryptionPassphrase);
        var plain = await db.ExportBackupJsonAsync();
        var enc = AdvancedFeatures.EncryptBackup(plain, pass);
        return Results.File(enc, "application/octet-stream", $"restaurant-pos-encrypted-{EscPosPrinter.ToIst(DateTime.UtcNow):yyyy-MM-dd}.upos.enc");
    }
    catch (Exception ex) { return Results.BadRequest(new { error = ex.Message }); }
});

app.MapPost("/api/pos/reports/email-daily", async (DailyEmailRequest req, DataStore db) =>
{
    var dateIso = string.IsNullOrWhiteSpace(req.DateIso) ? EscPosPrinter.ToIst(DateTime.UtcNow).ToString("yyyy-MM-dd") : req.DateIso.Trim();
    var snap = await db.ReadAsync(d => (Db: d, Summary: AdvancedFeatures.BuildDailySummary(d, dateIso)));
    var rawJson = req.IncludeEncryptedBackup ? await db.ExportBackupJsonAsync() : "";
    var (ok, msg) = await AdvancedFeatures.SendDailyEmailAsync(snap.Db, snap.Summary, rawJson, req.IncludeEncryptedBackup);
    return ok ? Results.Ok(new { ok = true, message = msg, summary = snap.Summary })
              : Results.BadRequest(new { ok = false, error = msg, preview = AdvancedFeatures.FormatDailySummaryText(snap.Db, snap.Summary) });
});

// ==================== 3. WHATSAPP & SIGNED DIGITAL RECEIPT ====================
app.MapGet("/api/pos/bills/{id}/share", async (string id, DataStore db) =>
{
    var data = await db.ReadAsync(d => (Bill: d.Bills.FirstOrDefault(b => b.Id == id), Settings: d.Settings));
    if (data.Bill is null) return Results.NotFound(new { error = "Bill not found." });
    var sig = AdvancedFeatures.SignReceiptId(data.Bill.Id, data.Settings.Ecosystem.SyncApiKey + data.Settings.AdminPasswordHash);
    var baseUrl = string.IsNullOrWhiteSpace(data.Settings.Ecosystem.PublicDomain) ? PrimaryWifiUrl(port) : data.Settings.Ecosystem.PublicDomain.TrimEnd('/');
    var receiptUrl = $"{baseUrl}/receipt/{Uri.EscapeDataString(data.Bill.Id)}?sig={sig}";
    var waUrl = AdvancedFeatures.BuildWhatsAppShareUrl(data.Bill, data.Settings, receiptUrl);
    return Results.Ok(new { ok = true, receiptUrl, whatsappUrl = waUrl });
});

app.MapGet("/receipt/{id}", async (string id, string? sig, HttpContext ctx, DataStore db) =>
{
    ctx.Response.Headers["Cache-Control"] = "no-store";
    ctx.Response.Headers["Content-Security-Policy"] = "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'";
    var data = await db.ReadAsync(d => (Bill: d.Bills.FirstOrDefault(b => b.Id == id), Settings: d.Settings));
    if (data.Bill is null) return Results.NotFound("Receipt not found.");
    var seed = data.Settings.Ecosystem.SyncApiKey + data.Settings.AdminPasswordHash;
    if (!AdvancedFeatures.VerifyReceiptSig(id, sig, seed))
        return Results.Json(new { error = "Invalid or missing receipt signature." }, statusCode: 403);
    var b = data.Bill;
    var s = data.Settings;
    var ist = EscPosPrinter.ToIstMs(b.SettledAtMs);
    static string H(string? v) => WebUtility.HtmlEncode(v ?? "");
    var rows = string.Join("", b.Items.Select(i => $"<tr><td>{H(i.Name)}</td><td style='text-align:center'>{i.Quantity}</td><td style='text-align:right'>₹{(i.UnitPrice * i.Quantity):0.00}</td></tr>"));
    var html = $@"<!doctype html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'><title>{H(b.InvoiceNo)} — {H(s.Name)}</title>
<style>body{{font-family:system-ui,sans-serif;background:#f5f2eb;color:#111;padding:16px}}.card{{max-width:420px;margin:0 auto;background:#fff;border:1px solid #d5c5a1;border-radius:14px;padding:20px}}h1{{margin:0;text-align:center;font-size:20px}}p.sub{{text-align:center;color:#666;margin:4px 0 12px;font-size:12px}}table{{width:100%;border-collapse:collapse;margin:12px 0;font-size:13px}}th,td{{border-bottom:1px solid #eee;padding:7px 4px}}.tot{{font-size:18px;font-weight:800;display:flex;justify-content:space-between;border-top:2px solid #222;padding-top:10px}}.btn{{display:block;width:100%;padding:11px;margin-top:14px;border:0;border-radius:10px;background:#1a1714;color:#e4c590;font-weight:700;cursor:pointer}}@media print{{.btn{{display:none}}body{{background:#fff}}}}</style></head>
<body><div class='card'><h1>{H(s.Name)}</h1><p class='sub'>{H(s.Address)}<br>{H(s.Phone)}</p>
<div style='font-size:12px;display:flex;justify-content:space-between'><span><b>{H(b.InvoiceNo)}</b> · #{b.TokenNumber}</span><span>{ist:dd-MM-yy hh:mm tt}</span></div>
<div style='font-size:12px;margin-top:4px'>{H(b.SpaceName)}{(string.IsNullOrWhiteSpace(b.CustomerName) ? "" : $" · {H(b.CustomerName)}")}</div>
<table><thead><tr><th style='text-align:left'>Item</th><th>Qty</th><th style='text-align:right'>Amt</th></tr></thead><tbody>{rows}</tbody></table>
{(b.DiscountAmount > 0 ? $"<div style='display:flex;justify-content:space-between;font-size:13px'><span>Discount</span><span>-₹{b.DiscountAmount:0.00}</span></div>" : "")}
{(b.GstApplied ? $"<div style='display:flex;justify-content:space-between;font-size:13px'><span>GST</span><span>₹{(b.CgstAmount + b.SgstAmount):0.00}</span></div>" : "")}
{(b.TipAmount > 0 ? $"<div style='display:flex;justify-content:space-between;font-size:13px'><span>Tip</span><span>₹{b.TipAmount:0.00}</span></div>" : "")}
<div class='tot'><span>TOTAL</span><span>₹{b.GrandTotal:0.00}</span></div>
<div style='text-align:center;font-size:12px;color:#555;margin-top:10px'>Paid via {H(b.PaymentMode)} · {H(b.Status.ToUpperInvariant())}</div>
<button class='btn' onclick='window.print()'>Print / Save PDF</button></div></body></html>";
    return Results.Content(html, "text/html; charset=utf-8");
});

// ==================== 4. INVENTORY & RECIPE LOW-STOCK ALERTS ====================
app.MapGet("/api/pos/inventory", async (DataStore db) =>
{
    var res = await db.ReadAsync(d => new
    {
        items = d.Inventory.OrderBy(i => i.Name).ToList(),
        lowStock = d.Inventory.Where(i => i.StockQty <= i.LowThreshold).ToList(),
        recipes = d.Recipes
    });
    return Results.Ok(res);
});

app.MapPost("/api/pos/inventory", async (InventoryUpsertRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.Name)) return Results.BadRequest(new { error = "Ingredient name required." });
    var item = await db.WriteAsync(d =>
    {
        var it = new InventoryItem
        {
            Id = $"inv-{Guid.NewGuid():N}"[..11],
            Name = req.Name.Trim(),
            Unit = string.IsNullOrWhiteSpace(req.Unit) ? "kg" : req.Unit.Trim(),
            StockQty = Math.Max(0m, req.StockQty),
            LowThreshold = Math.Max(0m, req.LowThreshold),
            CostPerUnit = Math.Max(0m, req.CostPerUnit),
            UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        };
        d.Inventory.Add(it);
        return it;
    });
    return Results.Ok(new { ok = true, item });
});

app.MapPut("/api/pos/inventory/{id}", async (string id, InventoryUpsertRequest req, DataStore db) =>
{
    var updated = await db.WriteAsync<InventoryItem?>(d =>
    {
        var it = d.Inventory.FirstOrDefault(x => x.Id == id);
        if (it is null) return null;
        it.Name = req.Name.Trim();
        if (!string.IsNullOrWhiteSpace(req.Unit)) it.Unit = req.Unit.Trim();
        it.StockQty = Math.Max(0m, req.StockQty);
        it.LowThreshold = Math.Max(0m, req.LowThreshold);
        it.CostPerUnit = Math.Max(0m, req.CostPerUnit);
        it.UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return it;
    });
    return updated is null ? Results.NotFound(new { error = "Inventory item not found." }) : Results.Ok(new { ok = true, item = updated });
});

app.MapDelete("/api/pos/inventory/{id}", async (string id, DataStore db) =>
{
    await db.WriteAsync(d =>
    {
        d.Inventory.RemoveAll(x => x.Id == id);
        d.Recipes.RemoveAll(r => r.InventoryItemId == id);
        return true;
    });
    return Results.Ok(new { ok = true });
});

app.MapPost("/api/pos/inventory/{id}/adjust", async (string id, InventoryAdjustRequest req, DataStore db) =>
{
    var updated = await db.WriteAsync<InventoryItem?>(d =>
    {
        var it = d.Inventory.FirstOrDefault(x => x.Id == id);
        if (it is null) return null;
        var before = it.StockQty;
        it.StockQty = Math.Max(0m, Math.Round(it.StockQty + req.Delta, 3));
        it.UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        AdvancedFeatures.AppendAudit(d, "INVENTORY_ADJUSTED", "Staff", d.Settings.MasterDeviceName, it.Id, $"{it.Name}: {req.Reason ?? "Manual adjust"}", $"{before}", $"{it.StockQty}");
        return it;
    });
    return updated is null ? Results.NotFound(new { error = "Inventory item not found." }) : Results.Ok(new { ok = true, item = updated });
});

app.MapPost("/api/pos/recipes", async (RecipeSetRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.MenuItemId)) return Results.BadRequest(new { error = "menuItemId required." });
    await db.WriteAsync(d =>
    {
        d.Recipes.RemoveAll(r => r.MenuItemId == req.MenuItemId);
        foreach (var l in (req.Lines ?? new List<RecipeLine>()).Where(x => !string.IsNullOrWhiteSpace(x.InventoryItemId) && x.QtyPerUnit > 0))
            d.Recipes.Add(new RecipeLine { MenuItemId = req.MenuItemId, InventoryItemId = l.InventoryItemId, QtyPerUnit = l.QtyPerUnit });
        return true;
    });
    return Results.Ok(new { ok = true });
});

// ==================== 5. IMMUTABLE AUDIT LOG ====================
app.MapGet("/api/pos/audit", async (int? limit, DataStore db) =>
{
    var lim = Math.Clamp(limit ?? 100, 1, 500);
    var res = await db.ReadAsync(d => new
    {
        entries = d.AuditLogs.OrderByDescending(e => e.Seq).Take(lim).ToList(),
        chain = AdvancedFeatures.VerifyAuditChain(d.AuditLogs) is var c ? new { c.Valid, c.Count, c.BrokenAtSeq } : null
    });
    return Results.Ok(res);
});

app.MapGet("/api/pos/audit/verify", async (DataStore db) =>
{
    var (valid, count, brokenAtSeq) = await db.ReadAsync(d => AdvancedFeatures.VerifyAuditChain(d.AuditLogs));
    return Results.Ok(new { valid, count, brokenAtSeq });
});

// ==================== 6. SPLIT BILL BY ITEM / SEAT & TIPPING ====================
app.MapPost("/api/pos/orders/split-settle", async (SplitSettleRequest req, DataStore db) =>
{
    if (string.IsNullOrWhiteSpace(req.OrderId) || req.LineIds is null || req.LineIds.Count == 0)
        return Results.BadRequest(new { error = "Select at least one item to split & settle." });

    var res = await db.WriteAsync<(string? Error, BillRecord? Bill, OrderRecord? Remaining)>(d =>
    {
        var ord = d.ActiveOrders.FirstOrDefault(o => o.Id == req.OrderId);
        if (ord is null) return ("Order not found.", null, null);
        var idSet = req.LineIds.ToHashSet(StringComparer.Ordinal);
        var picked = ord.Items.Where(i => idSet.Contains(i.LineId)).ToList();
        if (picked.Count == 0) return ("Selected lines not found on order.", null, null);

        var t = BillingCalculator.Compute(picked, 0m, "flat", ord.ApplyGst, d.Settings);
        var tip = Math.Clamp(Math.Round(req.TipAmount ?? 0m, 2), 0m, 100_000m);
        var grand = Math.Round(t.GrandTotal + tip, 2);
        var bNo = d.NextBillNumber++;
        var mode = req.PaymentMode is "Cash" or "UPI" or "Card" or "Split" ? req.PaymentMode : "Cash";
        var bill = new BillRecord
        {
            Id = $"spl-{Guid.NewGuid():N}"[..12],
            BillNumber = bNo,
            InvoiceNo = $"INV-{bNo}",
            TokenNumber = ord.TokenNumber,
            SpaceId = ord.SpaceId,
            SpaceName = $"{ord.SpaceName} (Split)",
            SpaceType = ord.OrderType,
            OrderType = ord.OrderType,
            CustomerName = ord.CustomerName,
            CustomerPhone = ord.CustomerPhone,
            Guests = 1,
            Items = picked,
            Subtotal = t.Subtotal,
            GstApplied = ord.ApplyGst,
            CgstPercent = ord.ApplyGst ? d.Settings.CgstPercent : 0m,
            SgstPercent = ord.ApplyGst ? d.Settings.SgstPercent : 0m,
            CgstAmount = t.CgstAmount,
            SgstAmount = t.SgstAmount,
            RoundOff = t.RoundOff,
            TipAmount = tip,
            GrandTotal = grand,
            PaymentMode = mode,
            CashPaid = mode == "Cash" ? grand : 0m,
            UpiPaid = mode == "UPI" ? grand : 0m,
            CardPaid = mode == "Card" ? grand : 0m,
            CashTendered = grand,
            StaffName = string.IsNullOrWhiteSpace(req.StaffName) ? ord.StaffName : req.StaffName.Trim(),
            DeviceName = d.Settings.MasterDeviceName,
            Status = "paid",
            SettledAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        };
        d.Bills.Insert(0, bill);
        AdvancedFeatures.DeductRecipeStock(d, picked);
        ord.Items.RemoveAll(i => idSet.Contains(i.LineId));
        OrderRecord? rem = null;
        if (ord.Items.Count == 0)
            d.ActiveOrders.Remove(ord);
        else
        {
            ord.UpdatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            rem = ord;
        }
        AdvancedFeatures.AppendAudit(d, "BILL_SPLIT", bill.StaffName, bill.DeviceName, bill.InvoiceNo, $"Split settled {picked.Count} item(s) from {ord.SpaceName} (tip ₹{tip:0.00})", "", $"{grand:0.00}");
        return (null, bill, rem);
    });
    if (res.Error is not null) return Results.BadRequest(new { error = res.Error });
    return Results.Ok(new { ok = true, bill = res.Bill, remainingOrder = res.Remaining });
});

// ==================== 7. EMERGENCY RECOVERY CODES ====================
app.MapPost("/api/pos/auth/recovery-codes/generate", async (DataStore db) =>
{
    var (plain, hashes) = AdvancedFeatures.GenerateRecoveryCodes(6);
    await db.WriteAsync(d =>
    {
        d.Settings.Otp.RecoveryCodeHashes = hashes;
        AdvancedFeatures.AppendAudit(d, "RECOVERY_CODES_GENERATED", "Admin", d.Settings.MasterDeviceName, "auth", "Generated 6 single-use emergency recovery codes");
        return true;
    });
    return Results.Ok(new { ok = true, codes = plain, count = plain.Count });
});

// ==================== 9. MULTI-BRANCH / FRANCHISE SUMMARY HUB ====================
app.MapPost("/api/hub/branch-summary", async (BranchPushRequest req, HttpContext ctx, DataStore db) =>
{
    var ip = ClientIpKey(ctx);
    var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    var hc = hubRateLimit.AddOrUpdate(ip, _ => (nowMs, 1), (_, prev) => nowMs - prev.WindowStartMs > 60_000 ? (nowMs, 1) : (prev.WindowStartMs, prev.Count + 1));
    if (hc.Count > 20) return Results.Json(new { ok = false, error = "Hub rate limit exceeded." }, statusCode: 429);

    var expectedKey = await db.ReadAsync(d => d.Settings.Branch.IsCentralHub ? d.Settings.Branch.HubApiKey : "");
    var providedKey = ctx.Request.Headers["X-BM-Hub-Key"].FirstOrDefault()?.Trim() ?? "";
    if (string.IsNullOrWhiteSpace(expectedKey) || expectedKey.Length != providedKey.Length ||
        !System.Security.Cryptography.CryptographicOperations.FixedTimeEquals(Encoding.UTF8.GetBytes(expectedKey), Encoding.UTF8.GetBytes(providedKey)))
        return Results.Json(new { ok = false, error = "Invalid Hub API key or Central Hub mode is disabled." }, statusCode: 401);

    if (req.Summary is null || string.IsNullOrWhiteSpace(req.Summary.BranchId))
        return Results.BadRequest(new { error = "Valid summary required." });
    req.Summary.BranchId = SanitizeSingleLine(req.Summary.BranchId, 40);
    req.Summary.BranchName = SanitizeSingleLine(req.Summary.BranchName, 60);
    req.Summary.DateIso = SanitizeSingleLine(req.Summary.DateIso, 12);

    await db.WriteAsync(d =>
    {
        d.BranchSummaries.RemoveAll(b => b.BranchId.Equals(req.Summary.BranchId, StringComparison.OrdinalIgnoreCase) && b.DateIso == req.Summary.DateIso);
        d.BranchSummaries.Add(req.Summary);
        if (d.BranchSummaries.Count > 500)
            d.BranchSummaries = d.BranchSummaries.OrderByDescending(b => b.ReportedAtMs).Take(500).ToList();
        AdvancedFeatures.AppendAudit(d, "BRANCH_SUMMARY_PUSHED", req.Summary.BranchName, "remote-branch", req.Summary.BranchId, $"Received {req.Summary.DateIso} sales ₹{req.Summary.Sales:0.00}");
        return true;
    });
    return Results.Ok(new { ok = true });
});

app.MapGet("/api/hub/summary", async (string? date, DataStore db) =>
{
    var targetDate = string.IsNullOrWhiteSpace(date) ? EscPosPrinter.ToIst(DateTime.UtcNow).ToString("yyyy-MM-dd") : date.Trim();
    var res = await db.ReadAsync(d =>
    {
        var list = d.BranchSummaries.Where(b => b.DateIso == targetDate).OrderByDescending(b => b.Sales).ToList();
        return new
        {
            dateIso = targetDate,
            branchCount = list.Count,
            totalSales = list.Sum(b => b.Sales),
            totalExpenses = list.Sum(b => b.Expenses),
            totalNetProfit = list.Sum(b => b.NetProfit),
            branches = list
        };
    });
    return Results.Ok(res);
});

        primaryWifiUrl = PrimaryWifiUrl(port);
        app.StartAsync().GetAwaiter().GetResult();

        var autoTunnel = store.ReadAsync(d => d.Settings.AutoStartMobileTunnel).GetAwaiter().GetResult();
        if (autoTunnel && tunnelSvc.BinaryAvailable)
        {
            tunnelSvc.Start();
        }
        return app;
    }
}
