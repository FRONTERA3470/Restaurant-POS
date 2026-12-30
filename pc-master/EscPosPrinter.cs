using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;

namespace UniversalPos;

public record PrinterHardwareInfo(
    List<string> InstalledPrinters,
    List<string> ComPorts,
    string RecommendedPrinter,
    string RecommendedComPort
);

public record PrintResult(
    bool Success,
    string Mode,
    string Target,
    string Message,
    string PreviewText,
    int ByteCount
);

/// <summary>
/// Universal ESC/POS thermal receipt printer engine (USB RAW, Serial COM, Network TCP 9100).
/// - Explicit normal 1x1 resets (ESC @, ESC ! 0x00, GS ! 0x00, ESC 2, ESC M 0) fix vertical stretching.
/// - Works with any 58mm / 76mm / 80mm thermal printer + optional RJ11 cash drawer kick.
/// </summary>
public static class EscPosPrinter
{
    private static readonly Encoding AsciiEnc = Encoding.ASCII;

    public static PrinterHardwareInfo DetectHardware()
    {
        var printers = new List<string>();
        var comPorts = new List<string>();

        if (RuntimeInformation.IsOSPlatform(OSPlatform.Windows))
        {
#if WINDOWS
            try { printers = EnumWindowsPrinters(); } catch { }
            try
            {
                using var key = Microsoft.Win32.Registry.LocalMachine.OpenSubKey(@"HARDWARE\DEVICEMAP\SERIALCOMM");
                if (key is not null)
                {
                    foreach (var name in key.GetValueNames())
                    {
                        var val = key.GetValue(name)?.ToString();
                        if (!string.IsNullOrWhiteSpace(val) && !comPorts.Contains(val))
                            comPorts.Add(val);
                    }
                }
                comPorts.Sort(StringComparer.OrdinalIgnoreCase);
            }
            catch { }
#endif
        }
        else if (RuntimeInformation.IsOSPlatform(OSPlatform.Linux))
        {
            try
            {
                if (Directory.Exists("/dev/usb"))
                    printers.AddRange(Directory.GetFiles("/dev/usb", "lp*"));
                foreach (var p in Directory.GetFiles("/dev", "ttyUSB*").Concat(Directory.GetFiles("/dev", "ttyACM*")).Concat(Directory.GetFiles("/dev", "rfcomm*")))
                    comPorts.Add(p);
                printers.Sort(StringComparer.OrdinalIgnoreCase);
                comPorts.Sort(StringComparer.OrdinalIgnoreCase);
            }
            catch { }
        }

        var recPrinter = printers.FirstOrDefault(p =>
                p.Contains("Thermal", StringComparison.OrdinalIgnoreCase) ||
                p.Contains("POS", StringComparison.OrdinalIgnoreCase) ||
                p.Contains("Receipt", StringComparison.OrdinalIgnoreCase) ||
                p.Contains("ESC", StringComparison.OrdinalIgnoreCase) ||
                p.Contains("58", StringComparison.OrdinalIgnoreCase) ||
                p.Contains("80", StringComparison.OrdinalIgnoreCase) ||
                p.Contains("TM-", StringComparison.OrdinalIgnoreCase) ||
                p.Contains("XP-", StringComparison.OrdinalIgnoreCase) ||
                p.Contains("RP", StringComparison.OrdinalIgnoreCase))
            ?? printers.FirstOrDefault()
            ?? "";

        var recCom = comPorts.FirstOrDefault() ?? "COM1";

        return new PrinterHardwareInfo(printers, comPorts, recPrinter, recCom);
    }

    public static string? BuildUpiUri(RestaurantSettings settings, decimal amount, string refNote)
    {
        var upiId = (settings.UpiId ?? "").Trim();
        if (string.IsNullOrEmpty(upiId) || !upiId.Contains('@') || amount <= 0) return null;
        var payee = Sanitize(string.IsNullOrWhiteSpace(settings.UpiPayeeName) ? settings.Name : settings.UpiPayeeName).Trim();
        if (string.IsNullOrEmpty(payee)) payee = "Restaurant";
        var note = Sanitize(refNote ?? "").Trim();
        if (note.Length > 40) note = note[..40];
        var amtStr = amount.ToString("0.00", System.Globalization.CultureInfo.InvariantCulture);
        return $"upi://pay?pa={upiId}&pn={Uri.EscapeDataString(payee)}&am={amtStr}&cu=INR&tn={Uri.EscapeDataString(note)}";
    }

    public static (byte[] RawBytes, string PreviewText) BuildBillSlip(
        BillRecord bill,
        RestaurantSettings settings,
        bool isProforma = false,
        bool includeQr = false)
    {
        var width = Math.Clamp(settings.Printer.LineWidth, 28, 48);
        var buf = new EscPosBuilder(width);
        var ist = ToIstMs(bill.SettledAtMs);

        buf.Init().AlignCenter().Bold(true);
        buf.Line(settings.Name.ToUpperInvariant());
        buf.Bold(false);
        if (!string.IsNullOrWhiteSpace(settings.Tagline)) buf.Line(Sanitize(settings.Tagline));
        if (!string.IsNullOrWhiteSpace(settings.Address)) buf.Line(Sanitize(settings.Address));
        if (!string.IsNullOrWhiteSpace(settings.Phone)) buf.Line($"Ph: {Sanitize(settings.Phone)}");
        if (bill.GstApplied && !string.IsNullOrWhiteSpace(settings.Gstin)) buf.Line($"GSTIN: {Sanitize(settings.Gstin)}");
        if (!string.IsNullOrWhiteSpace(settings.Fssai)) buf.Line($"FSSAI: {Sanitize(settings.Fssai)}");

        buf.Rule('=').Bold(true);
        buf.Line(isProforma
            ? "*** ESTIMATE BILL ***"
            : (bill.Status == "cancelled" ? "*** CANCELLED BILL ***" : (bill.OrderType == "token" ? "*** PREPAID TOKEN BILL ***" : (bill.GstApplied ? "CASH / TAX RECEIPT" : "CASH / BILL RECEIPT"))));
        buf.Bold(false).Rule('-').AlignLeft();

        buf.Pair($"Bill: {bill.InvoiceNo}", $"Tkn: #{bill.TokenNumber}");
        buf.Pair($"Date: {ist:dd-MM-yy}", $"{ist:hh:mm tt}");
        buf.Pair($"Area: {Sanitize(bill.SpaceName)}", bill.OrderType == "parcel" ? "PARCEL" : (bill.OrderType == "token" ? "PREPAID" : ""));
        if (!string.IsNullOrWhiteSpace(bill.CustomerName) || !string.IsNullOrWhiteSpace(bill.CustomerPhone))
        {
            var cust = Sanitize(string.Join(" ", new[] { bill.CustomerName, bill.CustomerPhone }.Where(s => !string.IsNullOrWhiteSpace(s)))).Trim();
            if (!string.IsNullOrWhiteSpace(cust)) buf.Line($"Guest: {cust}");
        }
        if (!string.IsNullOrWhiteSpace(bill.StaffName))
            buf.Line($"Billed By: {Sanitize(bill.StaffName)}");

        buf.Rule('-').Bold(true).ItemRow("ITEM", "QTY", "AMT").Bold(false).Rule('-');

        foreach (var item in bill.Items)
        {
            var title = string.IsNullOrWhiteSpace(item.VariantLabel) || item.VariantLabel == "Regular"
                ? item.Name
                : $"{item.Name} ({item.VariantLabel})";
            buf.ItemRow(Sanitize(title), item.Quantity.ToString(), (item.UnitPrice * item.Quantity).ToString("0.00"));
            if (item.Quantity > 1) buf.Line($"  @ {item.UnitPrice:0.00} each");
        }

        buf.Rule('-');
        if (bill.DiscountAmount > 0)
        {
            var label = bill.DiscountType == "percent" ? $"Discount ({bill.DiscountValue:0.#}%)" : "Discount";
            buf.Pair(label, $"-Rs.{bill.DiscountAmount:0.00}");
        }
        if (bill.GstApplied && (bill.CgstAmount > 0 || bill.SgstAmount > 0))
        {
            buf.Pair($"CGST ({bill.CgstPercent:0.##}%)", $"Rs.{bill.CgstAmount:0.00}");
            buf.Pair($"SGST ({bill.SgstPercent:0.##}%)", $"Rs.{bill.SgstAmount:0.00}");
        }
        if (Math.Abs(bill.RoundOff) >= 0.01m)
            buf.Pair("Round Off", $"{(bill.RoundOff >= 0 ? "+" : "")}Rs.{bill.RoundOff:0.00}");

        buf.Rule('=').Bold(true);
        buf.Pair("TOTAL", $"Rs.{bill.GrandTotal:0.00}");
        buf.Bold(false).Rule('=');

        if (!isProforma)
        {
            buf.Pair($"Payment: {bill.PaymentMode}", bill.Status == "cancelled" ? "CANCELLED" : "PAID");
            if (bill.PaymentMode == "Split")
            {
                if (bill.CashPaid > 0) buf.Pair("  Cash", $"Rs.{bill.CashPaid:0.00}");
                if (bill.UpiPaid > 0) buf.Pair("  UPI", $"Rs.{bill.UpiPaid:0.00}");
                if (bill.CardPaid > 0) buf.Pair("  Card", $"Rs.{bill.CardPaid:0.00}");
            }
            else if (bill.PaymentMode == "Cash" && bill.CashTendered > 0)
            {
                buf.Pair("  Cash Given", $"Rs.{bill.CashTendered:0.00}");
                if (bill.ChangeReturned > 0) buf.Pair("  Change", $"Rs.{bill.ChangeReturned:0.00}");
            }
            buf.Rule('-');
        }

        if (includeQr && bill.GrandTotal > 0)
        {
            var upiUri = BuildUpiUri(settings, bill.GrandTotal, bill.InvoiceNo);
            if (!string.IsNullOrEmpty(upiUri))
            {
                buf.Rule('-').AlignCenter().Bold(true);
                buf.Line("SCAN TO PAY (UPI)");
                buf.Bold(false);
                buf.QrCode(upiUri, $"Rs.{bill.GrandTotal:0.00}");
                buf.Line(Sanitize(settings.UpiId));
            }
        }

        buf.AlignCenter();
        foreach (var line in (settings.ReceiptFooter ?? "").Split('\n', StringSplitOptions.RemoveEmptyEntries))
            buf.Line(Sanitize(line.Trim()));
        if (!string.IsNullOrWhiteSpace(settings.ReceiptSubFooter))
            buf.Line(Sanitize(settings.ReceiptSubFooter));
        if (!string.IsNullOrWhiteSpace(settings.PlusCode))
            buf.Line($"* {Sanitize(settings.PlusCode)} *");

        buf.Feed(Math.Clamp(settings.Printer.FeedLinesAfter, 2, 10));
        if (settings.Printer.AutoCut) buf.Cut();
        if (!isProforma && settings.Printer.OpenCashDrawer) buf.KickDrawer();
        return (buf.ToBytes(), buf.ToPreview());
    }

    public static (byte[] RawBytes, string PreviewText) BuildProformaFromOrder(OrderRecord order, RestaurantSettings settings, bool includeQr = false)
    {
        var t = BillingCalculator.Compute(order.Items, order.DiscountValue, order.DiscountType, order.ApplyGst, settings);
        var temp = new BillRecord
        {
            BillNumber = order.TokenNumber,
            InvoiceNo = $"EST-{order.TokenNumber}",
            TokenNumber = order.TokenNumber,
            SpaceId = order.SpaceId,
            SpaceName = order.SpaceName,
            OrderType = order.OrderType,
            CustomerName = order.CustomerName,
            CustomerPhone = order.CustomerPhone,
            Guests = order.Guests,
            Items = order.Items,
            Subtotal = t.Subtotal,
            DiscountAmount = t.DiscountAmount,
            DiscountType = order.DiscountType,
            DiscountValue = order.DiscountValue,
            GstApplied = order.ApplyGst,
            CgstPercent = settings.CgstPercent,
            SgstPercent = settings.SgstPercent,
            CgstAmount = t.CgstAmount,
            SgstAmount = t.SgstAmount,
            RoundOff = t.RoundOff,
            GrandTotal = t.GrandTotal,
            StaffName = order.StaffName,
            PaymentMode = "Pending",
            Status = "estimate",
            SettledAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        };
        return BuildBillSlip(temp, settings, isProforma: true, includeQr: includeQr);
    }

    /// <summary>Prepaid Token with restaurant name header, normal 1:1 height.</summary>
    public static (byte[] RawBytes, string PreviewText) BuildPrepaidTokenSlip(
        int tokenNumber,
        List<OrderLineItem> items,
        string customerPhone,
        string customerName,
        long orderTimeMs,
        RestaurantSettings settings)
    {
        var width = Math.Clamp(settings.Printer.LineWidth, 28, 48);
        var buf = new EscPosBuilder(width);
        var ist = ToIstMs(orderTimeMs);

        buf.Init().AlignCenter().Bold(true);
        if (!string.IsNullOrWhiteSpace(settings.Name))
            buf.Line(Sanitize(settings.Name).ToUpperInvariant());
        buf.Line($"TOKEN #{tokenNumber} (PREPAID)");
        buf.Bold(false).Rule('-').AlignLeft();

        foreach (var item in items.Where(i => i.MenuItemId != "cabin-fee"))
        {
            var v = string.IsNullOrWhiteSpace(item.VariantLabel) || item.VariantLabel == "Regular" ? "" : $" [{item.VariantLabel}]";
            buf.Bold(true).Line($"{item.Quantity}x {Sanitize(item.Name)}{Sanitize(v)}").Bold(false);
            if (!string.IsNullOrWhiteSpace(item.Note)) buf.Line($"  * {Sanitize(item.Note)}");
        }

        buf.Rule('-').AlignCenter();
        buf.Line($"Time: {ist:hh:mm tt}");
        var contact = string.Join(" | ", new[] { customerPhone, customerName }.Where(s => !string.IsNullOrWhiteSpace(s)));
        if (!string.IsNullOrWhiteSpace(contact))
            buf.Bold(true).Line(Sanitize(contact)).boldOff();

        buf.Feed(Math.Clamp(settings.Printer.FeedLinesAfter, 2, 10));
        if (settings.Printer.AutoCut) buf.Cut();
        return (buf.ToBytes(), buf.ToPreview());
    }

    /// <summary>Minimal KOT — STRICTLY normal 1:1 height (Order #, Table/Area, items, time only).</summary>
    public static (byte[] RawBytes, string PreviewText) BuildKotSlip(
        OrderRecord order,
        List<OrderLineItem> items,
        RestaurantSettings settings)
    {
        var width = Math.Clamp(settings.Printer.LineWidth, 28, 48);
        var buf = new EscPosBuilder(width);
        var ist = ToIst(DateTime.UtcNow);

        buf.Init().AlignLeft().Bold(true);
        buf.Pair($"ORDER #{order.TokenNumber}", $"{ist:hh:mm tt}");
        buf.Line(Sanitize(order.SpaceName).ToUpperInvariant());
        buf.Bold(false).Rule('-');

        foreach (var item in items)
        {
            var v = string.IsNullOrWhiteSpace(item.VariantLabel) || item.VariantLabel == "Regular" ? "" : $" [{item.VariantLabel}]";
            buf.Bold(true).Line($"{item.Quantity}x {Sanitize(item.Name)}{Sanitize(v)}").Bold(false);
            if (!string.IsNullOrWhiteSpace(item.Note)) buf.Line($"  * {Sanitize(item.Note)}");
        }

        buf.Feed(Math.Clamp(settings.Printer.FeedLinesAfter, 2, 10));
        if (settings.Printer.AutoCut) buf.Cut();
        return (buf.ToBytes(), buf.ToPreview());
    }

    public static (byte[] RawBytes, string PreviewText) BuildTestSlip(RestaurantSettings settings)
    {
        var width = Math.Clamp(settings.Printer.LineWidth, 28, 48);
        var buf = new EscPosBuilder(width);
        var ist = ToIst(DateTime.UtcNow);

        buf.Init().AlignCenter().Bold(true);
        buf.Line(settings.Name.ToUpperInvariant());
        buf.Bold(false).Line("MASTER SERVER TEST SLIP");
        buf.Rule('=').AlignLeft();
        buf.Pair("Mode", settings.Printer.Mode);
        buf.Pair("Target", settings.Printer.Mode == "serial-com" ? settings.Printer.ComPort : settings.Printer.Mode == "tcp-9100" ? $"{settings.Printer.NetworkHost}:{settings.Printer.NetworkPort}" : settings.Printer.PrinterName);
        buf.Pair("Width", $"{width} chars");
        buf.Pair("Time", $"{ist:dd-MM-yy hh:mm tt}");
        buf.Rule('-');
        buf.Line("01234567890123456789012345678901"[..Math.Min(32, width)]);
        buf.Bold(true).Line("Normal height check - Rs.450.00").Bold(false);
        buf.Rule('-').AlignCenter();
        buf.Line("Universal Restaurant POS");
        buf.Feed(Math.Clamp(settings.Printer.FeedLinesAfter, 2, 10));
        if (settings.Printer.AutoCut) buf.Cut();
        if (settings.Printer.OpenCashDrawer) buf.KickDrawer();
        return (buf.ToBytes(), buf.ToPreview());
    }

    public static PrintResult SendBytes(byte[] rawBytes, string previewText, PrinterSettings printerSettings, string jobName)
    {
        var mode = printerSettings.Mode ?? "usb-raw";
        if (string.Equals(mode, "browser", StringComparison.OrdinalIgnoreCase))
            return new PrintResult(true, "browser", "Preview Only", "Formatted for thermal preview.", previewText, rawBytes.Length);

        var copies = Math.Clamp(printerSettings.Copies, 1, 3);
        try
        {
            // Universal LAN / Wi-Fi ESC/POS Raw TCP 9100 (works on ANY OS & ANY network thermal printer!)
            if (string.Equals(mode, "tcp-9100", StringComparison.OrdinalIgnoreCase))
            {
                var host = (printerSettings.NetworkHost ?? "").Trim();
                if (host.Any(c => char.IsWhiteSpace(c) || char.IsControl(c)))
                    return new PrintResult(false, mode, "", "Invalid printer IP or hostname.", previewText, rawBytes.Length);
                var port = printerSettings.NetworkPort is > 0 and <= 65535 ? printerSettings.NetworkPort : 9100;
                if (string.IsNullOrWhiteSpace(host))
                    return new PrintResult(false, mode, "", "Enter printer IP address (e.g. 192.168.1.50).", previewText, rawBytes.Length);
                for (int i = 0; i < copies; i++)
                {
                    using var tcp = new System.Net.Sockets.TcpClient();
                    var connTask = tcp.ConnectAsync(host, port);
                    if (!connTask.Wait(TimeSpan.FromSeconds(4)))
                        throw new TimeoutException($"Timed out connecting to {host}:{port}");
                    using var ns = tcp.GetStream();
                    ns.WriteTimeout = 4000;
                    ns.Write(rawBytes, 0, rawBytes.Length);
                    ns.Flush();
                }
                return new PrintResult(true, "tcp-9100", $"{host}:{port}", $"Sent {copies} copy(s) to {host}:{port}.", previewText, rawBytes.Length);
            }

            if (!RuntimeInformation.IsOSPlatform(OSPlatform.Windows))
            {
                if (RuntimeInformation.IsOSPlatform(OSPlatform.Linux) && mode is "usb-raw" or "serial-com")
                {
                    var devPath = (mode == "serial-com" ? printerSettings.ComPort : printerSettings.PrinterName)?.Trim() ?? "";
                    if (string.IsNullOrWhiteSpace(devPath) || !devPath.StartsWith("/dev/", StringComparison.Ordinal) || devPath.Contains(".."))
                        return new PrintResult(false, mode, devPath, "On Linux, select a /dev/usb/lp* or /dev/ttyUSB* / /dev/rfcomm* device, or use tcp-9100.", previewText, rawBytes.Length);
                    for (int i = 0; i < copies; i++)
                    {
                        using var fs = new FileStream(devPath, FileMode.Open, FileAccess.Write, FileShare.ReadWrite);
                        fs.Write(rawBytes, 0, rawBytes.Length);
                        fs.Flush();
                    }
                    return new PrintResult(true, mode, devPath, $"Sent {copies} copy(s) to {devPath}.", previewText, rawBytes.Length);
                }
                return new PrintResult(false, mode, printerSettings.PrinterName, "Direct USB/COM spooler is Windows/Linux-dev only. Use tcp-9100 or browser.", previewText, rawBytes.Length);
            }

            if (string.Equals(mode, "serial-com", StringComparison.OrdinalIgnoreCase))
            {
                var port = string.IsNullOrWhiteSpace(printerSettings.ComPort) ? "COM1" : printerSettings.ComPort.Trim();
                for (int i = 0; i < copies; i++) WriteToSerialComPort(port, rawBytes);
                return new PrintResult(true, "serial-com", port, $"Printed {copies} copy(s) to {port}.", previewText, rawBytes.Length);
            }
            var name = string.IsNullOrWhiteSpace(printerSettings.PrinterName) ? "Thermal-Printer" : printerSettings.PrinterName.Trim();
            for (int i = 0; i < copies; i++) SendBytesToWindowsPrinter(name, rawBytes, jobName);
            return new PrintResult(true, "usb-raw", name, $"Sent {copies} copy(s) to {name}.", previewText, rawBytes.Length);
        }
        catch (Exception ex)
        {
            var tgt = mode == "serial-com" ? printerSettings.ComPort : mode == "tcp-9100" ? $"{printerSettings.NetworkHost}:{printerSettings.NetworkPort}" : printerSettings.PrinterName;
            return new PrintResult(false, mode, tgt, $"Printer error: {ex.Message}", previewText, rawBytes.Length);
        }
    }

    public static DateTime ToIstMs(long unixMs) =>
        ToIst(DateTimeOffset.FromUnixTimeMilliseconds(unixMs).UtcDateTime);

    public static DateTime ToIst(DateTime utc)
    {
        try
        {
            var tz = TimeZoneInfo.FindSystemTimeZoneById(
                RuntimeInformation.IsOSPlatform(OSPlatform.Windows) ? "India Standard Time" : "Asia/Kolkata");
            return TimeZoneInfo.ConvertTimeFromUtc(DateTime.SpecifyKind(utc, DateTimeKind.Utc), tz);
        }
        catch { return utc.AddHours(5.5); }
    }

    private static string Sanitize(string? input)
    {
        if (string.IsNullOrEmpty(input)) return "";
        var sb = new StringBuilder(input.Length);
        foreach (var ch in input)
        {
            if (ch == '₹') sb.Append("Rs.");
            else if (ch is '–' or '—') sb.Append('-');
            else if (ch is '·' or '•' or '★') sb.Append('*');
            else if (ch is '’' or '‘') sb.Append('\'');
            else if (ch is '“' or '”') sb.Append('"');
            else if (ch >= 32 && ch <= 126) sb.Append(ch);
            else if (ch == '\t') sb.Append(' ');
        }
        return sb.ToString();
    }

    // ==================== Win32 winspool.drv RAW Printing ====================
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct DOCINFO { public string pDocName; public string? pOutputFile; public string pDataType; }
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct PRINTER_INFO_4 { public string pPrinterName; public string pServerName; public uint Attributes; }

    [DllImport("winspool.drv", EntryPoint = "EnumPrintersW", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool EnumPrinters(uint flags, string? name, uint level, IntPtr pPrinterEnum, uint cbBuf, out uint pcbNeeded, out uint pcReturned);
    [DllImport("winspool.drv", EntryPoint = "OpenPrinterW", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool OpenPrinter(string szPrinter, out IntPtr hPrinter, IntPtr pd);
    [DllImport("winspool.drv", SetLastError = true)]
    private static extern bool ClosePrinter(IntPtr hPrinter);
    [DllImport("winspool.drv", EntryPoint = "StartDocPrinterW", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern int StartDocPrinter(IntPtr hPrinter, int level, ref DOCINFO di);
    [DllImport("winspool.drv", SetLastError = true)]
    private static extern bool EndDocPrinter(IntPtr hPrinter);
    [DllImport("winspool.drv", SetLastError = true)]
    private static extern bool StartPagePrinter(IntPtr hPrinter);
    [DllImport("winspool.drv", SetLastError = true)]
    private static extern bool EndPagePrinter(IntPtr hPrinter);
    [DllImport("winspool.drv", SetLastError = true)]
    private static extern bool WritePrinter(IntPtr hPrinter, IntPtr pBytes, int dwCount, out int dwWritten);

    private static List<string> EnumWindowsPrinters()
    {
        const uint FLAGS = 0x00000002 | 0x00000004;
        EnumPrinters(FLAGS, null, 4, IntPtr.Zero, 0, out var needed, out _);
        if (needed == 0) return new List<string>();
        var buffer = Marshal.AllocHGlobal((int)needed);
        try
        {
            if (!EnumPrinters(FLAGS, null, 4, buffer, needed, out _, out var count)) return new List<string>();
            var list = new List<string>();
            var size = Marshal.SizeOf<PRINTER_INFO_4>();
            for (int i = 0; i < count; i++)
            {
                var info = Marshal.PtrToStructure<PRINTER_INFO_4>(IntPtr.Add(buffer, i * size));
                if (!string.IsNullOrWhiteSpace(info.pPrinterName)) list.Add(info.pPrinterName);
            }
            return list;
        }
        finally { Marshal.FreeHGlobal(buffer); }
    }

    private static void SendBytesToWindowsPrinter(string printerName, byte[] bytes, string docName)
    {
        if (!OpenPrinter(printerName.Normalize(), out var hPrinter, IntPtr.Zero))
            throw new Win32Exception(Marshal.GetLastWin32Error(), $"Cannot open printer '{printerName}'.");
        try
        {
            var di = new DOCINFO { pDocName = docName, pDataType = "RAW" };
            if (StartDocPrinter(hPrinter, 1, ref di) == 0)
                throw new Win32Exception(Marshal.GetLastWin32Error(), "StartDocPrinter failed.");
            try
            {
                if (!StartPagePrinter(hPrinter))
                    throw new Win32Exception(Marshal.GetLastWin32Error(), "StartPagePrinter failed.");
                try
                {
                    var pBytes = Marshal.AllocCoTaskMem(bytes.Length);
                    try
                    {
                        Marshal.Copy(bytes, 0, pBytes, bytes.Length);
                        if (!WritePrinter(hPrinter, pBytes, bytes.Length, out _))
                            throw new Win32Exception(Marshal.GetLastWin32Error(), "WritePrinter failed.");
                    }
                    finally { Marshal.FreeCoTaskMem(pBytes); }
                }
                finally { EndPagePrinter(hPrinter); }
            }
            finally { EndDocPrinter(hPrinter); }
        }
        finally { ClosePrinter(hPrinter); }
    }

    // ==================== Win32 Serial COM Port Writer ====================
    [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern IntPtr CreateFile(string lpFileName, uint dwDesiredAccess, uint dwShareMode, IntPtr lpSecurityAttributes, uint dwCreationDisposition, uint dwFlagsAndAttributes, IntPtr hTemplateFile);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool WriteFile(IntPtr hFile, byte[] lpBuffer, uint nNumberOfBytesToWrite, out uint lpNumberOfBytesWritten, IntPtr lpOverlapped);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CloseHandle(IntPtr hObject);

    private static void WriteToSerialComPort(string comPort, byte[] bytes)
    {
        var path = comPort.StartsWith(@"\\.\") ? comPort : $@"\\.\{comPort}";
        var handle = CreateFile(path, 0x40000000, 0, IntPtr.Zero, 3, 0, IntPtr.Zero);
        if (handle == new IntPtr(-1))
            throw new Win32Exception(Marshal.GetLastWin32Error(), $"Cannot open serial port '{comPort}'.");
        try
        {
            if (!WriteFile(handle, bytes, (uint)bytes.Length, out _, IntPtr.Zero))
                throw new Win32Exception(Marshal.GetLastWin32Error(), $"Failed writing to '{comPort}'.");
        }
        finally { CloseHandle(handle); }
    }

    // ==================== ESC/POS Builder (Explicit 1x1 Normal Height Reset) ====================
    private sealed class EscPosBuilder
    {
        private readonly int _width;
        private readonly List<byte> _bytes = new();
        private readonly StringBuilder _preview = new();
        private int _align = 0;

        public EscPosBuilder(int width) => _width = width;

        public EscPosBuilder Init()
        {
            _bytes.AddRange(new byte[]
            {
                0x1B, 0x40,       // ESC @ initialize
                0x1B, 0x21, 0x00, // ESC ! 0 (normal Font A 1x1)
                0x1D, 0x21, 0x00, // GS ! 0 (normal width & height)
                0x1B, 0x32,       // ESC 2 default line spacing
                0x1B, 0x4D, 0x00  // ESC M 0 Font A
            });
            return this;
        }

        public EscPosBuilder AlignLeft() { _align = 0; _bytes.AddRange(new byte[] { 0x1B, 0x61, 0x00 }); return this; }
        public EscPosBuilder AlignCenter() { _align = 1; _bytes.AddRange(new byte[] { 0x1B, 0x61, 0x01 }); return this; }
        public EscPosBuilder Bold(bool on) { _bytes.AddRange(new byte[] { 0x1B, 0x45, (byte)(on ? 1 : 0) }); return this; }
        public EscPosBuilder boldOff() => Bold(false);

        /// <summary>Standard ESC/POS GS ( k QR code (model 2, module size 6, ECC M).</summary>
        public EscPosBuilder QrCode(string data, string amountLabel)
        {
            var payload = Encoding.UTF8.GetBytes(data);
            int storeLen = payload.Length + 3;
            byte pL = (byte)(storeLen & 0xFF);
            byte pH = (byte)((storeLen >> 8) & 0xFF);
            _bytes.AddRange(new byte[] { 0x1D, 0x28, 0x6B, 0x04, 0x00, 0x31, 0x41, 0x32, 0x00 });
            _bytes.AddRange(new byte[] { 0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x43, 0x06 });
            _bytes.AddRange(new byte[] { 0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x45, 0x31 });
            _bytes.AddRange(new byte[] { 0x1D, 0x28, 0x6B, pL, pH, 0x31, 0x50, 0x30 });
            _bytes.AddRange(payload);
            _bytes.AddRange(new byte[] { 0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x51, 0x30 });
            _bytes.Add(0x0A);
            _preview.AppendLine("       [  UPI QR CODE  ]");
            _preview.AppendLine($"       [  {amountLabel}  ]");
            return this;
        }

        public EscPosBuilder Rule(char ch)
        {
            var r = new string(ch, _width);
            _bytes.AddRange(AsciiEnc.GetBytes(r));
            _bytes.Add(0x0A);
            _preview.AppendLine(r);
            return this;
        }

        public EscPosBuilder Line(string text)
        {
            foreach (var wrapped in Wrap(text, _width))
            {
                _bytes.AddRange(AsciiEnc.GetBytes(wrapped));
                _bytes.Add(0x0A);
                if (_align == 1)
                    _preview.AppendLine(new string(' ', Math.Max(0, (_width - wrapped.Length) / 2)) + wrapped);
                else
                    _preview.AppendLine(wrapped);
            }
            return this;
        }

        public EscPosBuilder Pair(string left, string right)
        {
            var maxLeft = Math.Max(4, _width - right.Length - 1);
            var l = left.Length > maxLeft ? left[..maxLeft] : left;
            var line = l + new string(' ', Math.Max(1, _width - l.Length - right.Length)) + right;
            _bytes.AddRange(AsciiEnc.GetBytes(line));
            _bytes.Add(0x0A);
            _preview.AppendLine(line);
            return this;
        }

        public EscPosBuilder ItemRow(string item, string qty, string amt)
        {
            var qtyW = _width >= 42 ? 5 : 4;
            var amtW = _width >= 42 ? 11 : 9;
            var itemW = Math.Max(10, _width - qtyW - amtW - 2);
            var lines = Wrap(item, itemW);
            for (int i = 0; i < lines.Count; i++)
            {
                var row = i == 0 ? lines[i].PadRight(itemW) + " " + qty.PadLeft(qtyW) + " " + amt.PadLeft(amtW) : lines[i];
                _bytes.AddRange(AsciiEnc.GetBytes(row));
                _bytes.Add(0x0A);
                _preview.AppendLine(row);
            }
            return this;
        }

        public EscPosBuilder Feed(int lines)
        {
            for (int i = 0; i < lines; i++) { _bytes.Add(0x0A); _preview.AppendLine(); }
            return this;
        }

        public EscPosBuilder Cut() { _bytes.AddRange(new byte[] { 0x1D, 0x56, 0x41, 0x03 }); return this; }
        public EscPosBuilder KickDrawer() { _bytes.AddRange(new byte[] { 0x1B, 0x70, 0x00, 0x19, 0xFA }); return this; }
        public byte[] ToBytes() => _bytes.ToArray();
        public string ToPreview() => _preview.ToString();

        private static List<string> Wrap(string text, int maxWidth)
        {
            if (string.IsNullOrEmpty(text)) return new List<string> { "" };
            var result = new List<string>();
            var words = text.Split(' ', StringSplitOptions.RemoveEmptyEntries);
            if (words.Length == 0) return new List<string> { "" };
            var current = "";
            foreach (var w in words)
            {
                var word = w;
                while (word.Length > maxWidth)
                {
                    if (current.Length > 0) { result.Add(current); current = ""; }
                    result.Add(word[..maxWidth]);
                    word = word[maxWidth..];
                }
                if (current.Length == 0) current = word;
                else if (current.Length + 1 + word.Length <= maxWidth) current += " " + word;
                else { result.Add(current); current = word; }
            }
            if (current.Length > 0) result.Add(current);
            return result;
        }
    }
}
