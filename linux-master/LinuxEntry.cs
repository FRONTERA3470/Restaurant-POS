using System.Diagnostics;

namespace UniversalPos;

/// <summary>
/// Cross-platform headless Master POS &amp; Sync Server entrypoint for Linux (Ubuntu/Debian/Raspberry Pi OS/Arch).
/// Runs the exact same Kestrel API, embedded Web UI (/), KDS (/kitchen), QR Ordering (/order),
/// OTP/TOTP/Email 2FA, Razorpay/Online Payments, and TCP-9100 / /dev/usb/lp* thermal printing as Windows.
/// </summary>
public static class LinuxEntry
{
    public static void Main(string[] args)
    {
        int port = 8080;
        bool openBrowser = false;
        string dataRoot = AppContext.BaseDirectory;

        for (int i = 0; i < args.Length; i++)
        {
            if (args[i] is "--port" or "-p" && i + 1 < args.Length && int.TryParse(args[i + 1], out var p) && p is >= 1025 and <= 65535)
                port = p;
            else if (args[i] is "--data" or "-d" && i + 1 < args.Length)
                dataRoot = Path.GetFullPath(args[i + 1]);
            else if (args[i] == "--open-browser")
                openBrowser = true;
        }

        try
        {
            Directory.CreateDirectory(Path.Combine(dataRoot, "data"));
        }
        catch
        {
            var home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
            dataRoot = Path.Combine(home, ".universalpos");
            Directory.CreateDirectory(Path.Combine(dataRoot, "data"));
        }

        var app = MasterServerHost.BuildAndStart(dataRoot, port, out var primaryWifiUrl, out var tunnel);

        Console.WriteLine("============================================================");
        Console.WriteLine("  Universal Restaurant POS — Linux Master Server v2.6.0");
        Console.WriteLine("============================================================");
        Console.WriteLine($"  Counter / Admin UI : http://127.0.0.1:{port}/");
        Console.WriteLine($"  Kitchen Display    : {primaryWifiUrl}/kitchen");
        Console.WriteLine($"  Guest QR Ordering  : {primaryWifiUrl}/order?table=T1");
        Console.WriteLine($"  Staff Phone Sync   : {primaryWifiUrl}");
        Console.WriteLine($"  Data Directory     : {Path.Combine(dataRoot, "data")}");
        Console.WriteLine("  Press Ctrl+C to stop cleanly.");
        Console.WriteLine("============================================================");

        if (openBrowser && !OperatingSystem.IsWindows())
        {
            try { Process.Start("xdg-open", $"http://127.0.0.1:{port}/"); } catch { }
        }

        var stopEvt = new ManualResetEventSlim(false);
        Console.CancelKeyPress += (_, e) => { e.Cancel = true; stopEvt.Set(); };
        AppDomain.CurrentDomain.ProcessExit += (_, _) => stopEvt.Set();
        stopEvt.Wait();

        Console.WriteLine("\nShutting down Universal POS Master Server…");
        try { tunnel.Stop(); } catch { }
        try { app.StopAsync().GetAwaiter().GetResult(); } catch { }
    }
}
