using System.Net;
using System.Net.Mail;
using System.Security.Cryptography;
using System.Text;

namespace UniversalPos;

/// <summary>
/// Zero-dependency enterprise extensions for Universal Restaurant POS:
/// - Tamper-evident SHA-256 hash-chained Audit Log
/// - AES-256-GCM encrypted backup export/decrypt (PBKDF2 key derivation)
/// - Single-use emergency recovery codes (salted SHA-256 hashes)
/// - Daily P&amp;L email report generator &amp; SMTP sender
/// - HMAC-signed public digital receipt tokens &amp; WhatsApp receipt links
/// - Recipe stock auto-deduction helper
/// </summary>
public static class AdvancedFeatures
{
    private const string GenesisHash = "0000000000000000000000000000000000000000000000000000000000000000";

    // ==================== 1. TAMPER-EVIDENT AUDIT LOG ====================
    public static AuditLogEntry AppendAudit(
        RestaurantDb db,
        string action,
        string actor,
        string device,
        string targetId,
        string summary,
        string beforeVal = "",
        string afterVal = "")
    {
        db.AuditLogs ??= new List<AuditLogEntry>();
        var prev = db.AuditLogs.Count > 0 ? db.AuditLogs[^1] : null;
        var entry = new AuditLogEntry
        {
            Seq = (prev?.Seq ?? 0) + 1,
            TimestampMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            Action = action,
            Actor = string.IsNullOrWhiteSpace(actor) ? "Counter" : actor.Trim(),
            Device = string.IsNullOrWhiteSpace(device) ? db.Settings.MasterDeviceName : device.Trim(),
            TargetId = targetId ?? "",
            Summary = summary ?? "",
            BeforeVal = beforeVal ?? "",
            AfterVal = afterVal ?? "",
            PrevHash = prev?.EntryHash ?? GenesisHash
        };
        entry.EntryHash = ComputeAuditHash(entry);
        db.AuditLogs.Add(entry);
        if (db.AuditLogs.Count > 2000)
            db.AuditLogs.RemoveAt(0);
        return entry;
    }

    public static string ComputeAuditHash(AuditLogEntry e)
    {
        var raw = $"{e.PrevHash}|{e.Seq}|{e.TimestampMs}|{e.Action}|{e.Actor}|{e.Device}|{e.TargetId}|{e.Summary}|{e.BeforeVal}|{e.AfterVal}";
        return Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(raw))).ToLowerInvariant();
    }

    public static (bool Valid, int Count, long BrokenAtSeq) VerifyAuditChain(List<AuditLogEntry> logs)
    {
        if (logs.Count == 0) return (true, 0, -1);
        for (int i = 0; i < logs.Count; i++)
        {
            var e = logs[i];
            if (i > 0 && e.PrevHash != logs[i - 1].EntryHash)
                return (false, logs.Count, e.Seq);
            if (!string.Equals(ComputeAuditHash(e), e.EntryHash, StringComparison.OrdinalIgnoreCase))
                return (false, logs.Count, e.Seq);
        }
        return (true, logs.Count, -1);
    }

    // ==================== 2. AES-256-GCM ENCRYPTED BACKUP ====================
    public static byte[] EncryptBackup(string plainJson, string passphrase)
    {
        if (string.IsNullOrWhiteSpace(passphrase) || passphrase.Length < 6)
            throw new ArgumentException("Backup encryption passphrase must be at least 6 characters.");
        var salt = RandomNumberGenerator.GetBytes(16);
        var nonce = RandomNumberGenerator.GetBytes(12);
        var key = Rfc2898DeriveBytes.Pbkdf2(passphrase, salt, 100_000, HashAlgorithmName.SHA256, 32);
        var plain = Encoding.UTF8.GetBytes(plainJson);
        var cipher = new byte[plain.Length];
        var tag = new byte[16];
        using (var aes = new AesGcm(key, 16))
            aes.Encrypt(nonce, plain, cipher, tag);

        // Wire format: "UPOS1" (5) | salt (16) | nonce (12) | tag (16) | cipher (N)
        var magic = Encoding.ASCII.GetBytes("UPOS1");
        var outBuf = new byte[magic.Length + salt.Length + nonce.Length + tag.Length + cipher.Length];
        Buffer.BlockCopy(magic, 0, outBuf, 0, 5);
        Buffer.BlockCopy(salt, 0, outBuf, 5, 16);
        Buffer.BlockCopy(nonce, 0, outBuf, 21, 12);
        Buffer.BlockCopy(tag, 0, outBuf, 33, 16);
        Buffer.BlockCopy(cipher, 0, outBuf, 49, cipher.Length);
        return outBuf;
    }

    public static string DecryptBackup(byte[] blob, string passphrase)
    {
        if (blob.Length < 50 || Encoding.ASCII.GetString(blob, 0, 5) != "UPOS1")
            throw new InvalidDataException("Invalid encrypted backup format.");
        var salt = blob[5..21];
        var nonce = blob[21..33];
        var tag = blob[33..49];
        var cipher = blob[49..];
        var key = Rfc2898DeriveBytes.Pbkdf2(passphrase, salt, 100_000, HashAlgorithmName.SHA256, 32);
        var plain = new byte[cipher.Length];
        using (var aes = new AesGcm(key, 16))
            aes.Decrypt(nonce, cipher, tag, plain);
        return Encoding.UTF8.GetString(plain);
    }

    // ==================== 3. SINGLE-USE RECOVERY CODES ====================
    public static (List<string> PlainCodes, List<string> StoredHashes) GenerateRecoveryCodes(int count = 6)
    {
        const string chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        var plain = new List<string>(count);
        var hashes = new List<string>(count);
        for (int i = 0; i < count; i++)
        {
            var sb = new StringBuilder(9);
            for (int j = 0; j < 8; j++)
            {
                if (j == 4) sb.Append('-');
                sb.Append(chars[RandomNumberGenerator.GetInt32(chars.Length)]);
            }
            var code = sb.ToString();
            plain.Add(code);
            hashes.Add(HashRecoveryCode(code));
        }
        return (plain, hashes);
    }

    private static string HashRecoveryCode(string code)
    {
        var norm = code.Trim().ToUpperInvariant().Replace("-", "").Replace(" ", "");
        var salt = RandomNumberGenerator.GetBytes(16);
        var hash = SHA256.HashData(salt.Concat(Encoding.UTF8.GetBytes(norm)).ToArray());
        return $"{Convert.ToHexString(salt)}:{Convert.ToHexString(hash)}";
    }

    public static bool ConsumeRecoveryCode(List<string> storedHashes, string? provided)
    {
        if (storedHashes is null || storedHashes.Count == 0 || string.IsNullOrWhiteSpace(provided)) return false;
        var norm = provided.Trim().ToUpperInvariant().Replace("-", "").Replace(" ", "");
        var normBytes = Encoding.UTF8.GetBytes(norm);
        for (int i = 0; i < storedHashes.Count; i++)
        {
            var parts = storedHashes[i].Split(':');
            if (parts.Length != 2) continue;
            try
            {
                var salt = Convert.FromHexString(parts[0]);
                var expected = Convert.FromHexString(parts[1]);
                var actual = SHA256.HashData(salt.Concat(normBytes).ToArray());
                if (CryptographicOperations.FixedTimeEquals(expected, actual))
                {
                    storedHashes.RemoveAt(i);
                    return true;
                }
            }
            catch { }
        }
        return false;
    }

    // ==================== 4. INVENTORY RECIPE AUTO-DEDUCTION ====================
    public static List<InventoryItem> DeductRecipeStock(RestaurantDb db, IEnumerable<OrderLineItem> items)
    {
        if (db.Recipes.Count == 0 || db.Inventory.Count == 0) return new List<InventoryItem>();
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        foreach (var line in items)
        {
            if (line.Quantity <= 0) continue;
            foreach (var r in db.Recipes.Where(x => x.MenuItemId == line.MenuItemId))
            {
                var inv = db.Inventory.FirstOrDefault(i => i.Id == r.InventoryItemId);
                if (inv is null) continue;
                inv.StockQty = Math.Max(0m, Math.Round(inv.StockQty - r.QtyPerUnit * line.Quantity, 3));
                inv.UpdatedAtMs = now;
            }
        }
        return db.Inventory.Where(i => i.StockQty <= i.LowThreshold).ToList();
    }

    // ==================== 5. SIGNED DIGITAL RECEIPT & WHATSAPP LINK ====================
    public static string SignReceiptId(string billId, string secretSeed)
    {
        var key = Encoding.UTF8.GetBytes(string.IsNullOrWhiteSpace(secretSeed) ? "universal-pos-receipt" : secretSeed);
        using var hmac = new HMACSHA256(key);
        return Convert.ToHexString(hmac.ComputeHash(Encoding.UTF8.GetBytes(billId)))[..20].ToLowerInvariant();
    }

    public static bool VerifyReceiptSig(string billId, string? sig, string secretSeed)
    {
        if (string.IsNullOrWhiteSpace(sig)) return false;
        var expected = SignReceiptId(billId, secretSeed);
        var actual = sig.Trim().ToLowerInvariant();
        return expected.Length == actual.Length &&
               CryptographicOperations.FixedTimeEquals(Encoding.ASCII.GetBytes(expected), Encoding.ASCII.GetBytes(actual));
    }

    public static string BuildWhatsAppShareUrl(BillRecord bill, RestaurantSettings settings, string receiptUrl)
    {
        var digits = new string((bill.CustomerPhone ?? "").Where(char.IsDigit).ToArray());
        if (digits.Length == 10) digits = "91" + digits;
        var msg = $"{settings.Name}\nBill: {bill.InvoiceNo}\nArea: {bill.SpaceName}\nTotal: ₹{bill.GrandTotal:0.00}{(bill.TipAmount > 0 ? $" (incl. Tip ₹{bill.TipAmount:0.00})" : "")}\nMode: {bill.PaymentMode}\nDigital Receipt: {receiptUrl}\nThank you!";
        var enc = Uri.EscapeDataString(msg);
        return digits.Length >= 10 ? $"https://wa.me/{digits}?text={enc}" : $"https://wa.me/?text={enc}";
    }

    // ==================== 6. DAILY P&L SUMMARY & EMAIL ====================
    public static BranchSummarySnapshot BuildDailySummary(RestaurantDb db, string dateIso)
    {
        static string DayIso(long ms) => EscPosPrinter.ToIstMs(ms).ToString("yyyy-MM-dd");
        var dayBills = db.Bills.Where(b => DayIso(b.SettledAtMs) == dateIso).ToList();
        var paid = dayBills.Where(b => b.Status == "paid").ToList();
        var cancelled = dayBills.Count(b => b.Status == "cancelled");
        var cash = paid.Sum(b => b.PaymentMode == "Split" ? b.CashPaid : (b.PaymentMode == "Cash" ? b.GrandTotal : 0m));
        var upi = paid.Sum(b => b.PaymentMode == "Split" ? b.UpiPaid : (b.PaymentMode == "UPI" ? b.GrandTotal : 0m));
        var card = paid.Sum(b => b.PaymentMode == "Split" ? b.CardPaid : (b.PaymentMode == "Card" ? b.GrandTotal : 0m));
        var sales = paid.Sum(b => b.GrandTotal);
        var exp = db.Expenses.Where(e => e.DateIso == dateIso).Sum(e => e.Amount);
        return new BranchSummarySnapshot
        {
            BranchId = db.Settings.Branch.BranchId,
            BranchName = db.Settings.Branch.BranchName,
            DateIso = dateIso,
            Sales = sales,
            Cash = cash,
            Upi = upi,
            Card = card,
            Expenses = exp,
            NetProfit = sales - exp,
            BillCount = paid.Count,
            CancelledCount = cancelled,
            ReportedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        };
    }

    public static string FormatDailySummaryText(RestaurantDb db, BranchSummarySnapshot s)
    {
        var closeBal = db.CounterBalances.TryGetValue(s.DateIso, out var cb) ? cb.ClosingBalance : 0m;
        var lowStock = db.Inventory.Where(i => i.StockQty <= i.LowThreshold).Select(i => $"{i.Name} ({i.StockQty}{i.Unit})").ToList();
        return new StringBuilder()
            .AppendLine($"{db.Settings.Name} — Daily P&L Summary ({s.DateIso})")
            .AppendLine($"Branch: {s.BranchName}")
            .AppendLine($"Sales: ₹{s.Sales:0.00} ({s.BillCount} paid bills, {s.CancelledCount} cancelled)")
            .AppendLine($"  Cash: ₹{s.Cash:0.00} | UPI: ₹{s.Upi:0.00} | Card: ₹{s.Card:0.00}")
            .AppendLine($"Expenses: ₹{s.Expenses:0.00}")
            .AppendLine($"Net Profit: ₹{s.NetProfit:0.00}")
            .AppendLine($"Counter Closing Balance: ₹{closeBal:0.00}")
            .AppendLine(lowStock.Count > 0 ? $"Low Stock Alerts: {string.Join(", ", lowStock)}" : "Inventory: All items above threshold.")
            .ToString();
    }

    public static async Task<(bool Ok, string Message)> SendDailyEmailAsync(
        RestaurantDb db, BranchSummarySnapshot snap, string rawBackupJson, bool includeEncryptedBackup)
    {
        var o = db.Settings.Otp;
        var to = string.IsNullOrWhiteSpace(db.Settings.DailyEmailRecipient) ? o.AdminOtpEmail : db.Settings.DailyEmailRecipient;
        if (!OtpService.IsValidEmail(to))
            return (false, "Set a valid Daily Email Recipient or Master Email first.");
        if (string.IsNullOrWhiteSpace(o.SmtpHost) || string.IsNullOrWhiteSpace(o.SmtpFromEmail))
            return (false, "Configure SMTP Host and From Email in Settings → OTP / Email first.");

        try
        {
            using var msg = new MailMessage
            {
                From = new MailAddress(o.SmtpFromEmail.Trim(), db.Settings.Name),
                Subject = $"{db.Settings.Name} — Daily P&L ({snap.DateIso})",
                Body = FormatDailySummaryText(db, snap),
                IsBodyHtml = false
            };
            msg.To.Add(to.Trim());
            if (includeEncryptedBackup && !string.IsNullOrWhiteSpace(db.Settings.BackupEncryptionPassphrase))
            {
                var enc = EncryptBackup(rawBackupJson, db.Settings.BackupEncryptionPassphrase);
                msg.Attachments.Add(new Attachment(new MemoryStream(enc), $"backup-{snap.DateIso}.upos.enc", "application/octet-stream"));
            }
            using var smtp = new SmtpClient(o.SmtpHost.Trim(), o.SmtpPort is > 0 and <= 65535 ? o.SmtpPort : 587)
            {
                EnableSsl = o.SmtpUseSsl,
                Timeout = 10_000,
                Credentials = string.IsNullOrWhiteSpace(o.SmtpUser)
                    ? CredentialCache.DefaultNetworkCredentials
                    : new NetworkCredential(o.SmtpUser.Trim(), o.SmtpPassword ?? "")
            };
            await smtp.SendMailAsync(msg);
            return (true, $"Daily P&L emailed to {OtpService.MaskTarget(to)}.");
        }
        catch (Exception ex) { return (false, $"Email failed: {ex.Message}"); }
    }
}
