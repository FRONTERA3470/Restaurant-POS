using System.Diagnostics;
using System.Reflection;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace UniversalPos;

internal static class DesktopApp
{
    private const string MutexName = @"Local\UniversalPosMaster_SingleInstance_v2";
    private const string ShowEventName = @"Local\UniversalPosMaster_ShowWindow_v2";

    [STAThread]
    private static void Main(string[] args)
    {
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        Application.SetHighDpiMode(HighDpiMode.PerMonitorV2);

        bool createdNew;
        using var mutex = new Mutex(true, MutexName, out createdNew);
        if (!createdNew)
        {
            try
            {
                using var showEvt = EventWaitHandle.OpenExisting(ShowEventName);
                showEvt.Set();
            }
            catch { }
            return;
        }

        var portStr = Environment.GetEnvironmentVariable("PORT") ?? "8080";
        if (!int.TryParse(portStr, out var port)) port = 8080;

        // Resolve writable data directory next to the EXE (fallback to %LOCALAPPDATA%\UniversalPOS)
        var dataRoot = ResolveWritableDataRoot();

        // Check if --headless flag passed (optional server-only startup)
        var headless = args.Any(a => string.Equals(a, "--headless", StringComparison.OrdinalIgnoreCase));

        WebApplication? serverApp = null;
        RemoteTunnelService? tunnel = null;
        string primaryWifiUrl = $"http://localhost:{port}";
        try
        {
            serverApp = MasterServerHost.BuildAndStart(dataRoot, port, out primaryWifiUrl, out tunnel);
        }
        catch (Exception ex)
        {
            MessageBox.Show(
                $"Could not start My Restaurant Master Server on port {port}.\n\n{ex.Message}\n\nMake sure no other copy of the server is using port {port}.",
                "My Restaurant Master POS — Startup Error",
                MessageBoxButtons.OK,
                MessageBoxIcon.Error);
            return;
        }

        using var showSignal = new EventWaitHandle(false, EventResetMode.AutoReset, ShowEventName);
        using var form = new MainPosForm(port, primaryWifiUrl, dataRoot, serverApp, tunnel, showSignal, headless);
        Application.Run(form);

        try { tunnel.Stop(); } catch { }
        try { serverApp.StopAsync(TimeSpan.FromSeconds(3)).GetAwaiter().GetResult(); } catch { }
        try { serverApp.DisposeAsync().AsTask().GetAwaiter().GetResult(); } catch { }
    }

    private static string ResolveWritableDataRoot()
    {
        try
        {
            var exePath = Environment.ProcessPath;
            var exeDir = !string.IsNullOrWhiteSpace(exePath)
                ? Path.GetDirectoryName(exePath)
                : AppContext.BaseDirectory;

            if (!string.IsNullOrWhiteSpace(exeDir) && Directory.Exists(exeDir))
            {
                var probe = Path.Combine(exeDir, ".bm_write_test");
                File.WriteAllText(probe, "ok");
                File.Delete(probe);
                return exeDir;
            }
        }
        catch { }

        var fallback = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "UniversalPOS");
        Directory.CreateDirectory(fallback);
        return fallback;
    }

    internal static Icon? LoadAppIcon()
    {
        try
        {
            var asm = Assembly.GetExecutingAssembly();
            var resName = asm.GetManifestResourceNames()
                .FirstOrDefault(n => n.EndsWith("app.ico", StringComparison.OrdinalIgnoreCase));
            if (resName is null) return null;
            using var s = asm.GetManifestResourceStream(resName);
            return s is null ? null : new Icon(s);
        }
        catch { return null; }
    }
}

internal sealed class MainPosForm : Form
{
    private readonly int _port;
    private readonly string _wifiUrl;
    private readonly string _dataRoot;
    private readonly WebApplication _server;
    private readonly RemoteTunnelService _tunnel;
    private readonly EventWaitHandle _showSignal;
    private readonly NotifyIcon _tray;
    private readonly WebView2? _webView;
    private bool _exiting;
    private bool _trayHintShown;
    private System.Threading.Thread? _wakeThread;

    public MainPosForm(int port, string wifiUrl, string dataRoot, WebApplication server, RemoteTunnelService tunnel, EventWaitHandle showSignal, bool headless)
    {
        _port = port;
        _wifiUrl = wifiUrl;
        _dataRoot = dataRoot;
        _server = server;
        _tunnel = tunnel;
        _showSignal = showSignal;

        Text = $"My Restaurant — Master POS & Wi-Fi Sync Server ({_wifiUrl})";
        Width = 1360;
        Height = 840;
        MinimumSize = new Size(980, 640);
        StartPosition = FormStartPosition.CenterScreen;
        WindowState = FormWindowState.Maximized;
        BackColor = Color.FromArgb(11, 10, 9);

        var appIcon = DesktopApp.LoadAppIcon();
        if (appIcon is not null) Icon = appIcon;

        // System Tray Menu so Wi-Fi Sync keeps running when window is minimized/closed
        var menu = new ContextMenuStrip();
        menu.Items.Add("Open My Restaurant POS", null, (_, _) => ShowAndActivate());
        menu.Items.Add($"Copy Hotel Wi-Fi URL ({_wifiUrl})", null, (_, _) => CopySyncUrl(_wifiUrl, "Wi-Fi Sync URL Copied"));
        menu.Items.Add("Copy Mobile Data URL (4G/5G)", null, (_, _) =>
        {
            var pub = _tunnel.PublicUrl;
            if (!string.IsNullOrWhiteSpace(pub)) CopySyncUrl(pub, "Mobile Data Sync URL Copied");
            else _tray?.ShowBalloonTip(2500, "Mobile Data Tunnel", $"Status: {_tunnel.Status}", ToolTipIcon.Warning);
        });
        menu.Items.Add("Open Data / Backups Folder", null, (_, _) => OpenDataFolder());
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add("Exit Master Server", null, (_, _) => ExitCompletely());

        _tray = new NotifyIcon
        {
            Icon = appIcon ?? SystemIcons.Application,
            Text = $"My Restaurant Master POS — {_wifiUrl}".Length > 63
                ? $"My Restaurant POS ({_port})"
                : $"My Restaurant Master POS — {_wifiUrl}",
            ContextMenuStrip = menu,
            Visible = true
        };
        _tray.DoubleClick += (_, _) => ShowAndActivate();

        // Embedded native WebView2 window (falls back to default browser if runtime unavailable)
        try
        {
            _webView = new WebView2
            {
                Dock = DockStyle.Fill,
                DefaultBackgroundColor = Color.FromArgb(11, 10, 9)
            };
            Controls.Add(_webView);
            Load += async (_, _) => await InitWebViewAsync();
        }
        catch
        {
            _webView = null;
            Load += (_, _) => OpenExternalFallback();
        }

        FormClosing += OnFormClosingHandler;

        // Listen for second-instance launches to pop this window back to front
        _wakeThread = new System.Threading.Thread(() =>
        {
            while (!_exiting)
            {
                if (_showSignal.WaitOne(500) && !_exiting)
                {
                    try { BeginInvoke(ShowAndActivate); } catch { }
                }
            }
        })
        { IsBackground = true };
        _wakeThread.Start();

        if (headless)
        {
            ShowInTaskbar = false;
            WindowState = FormWindowState.Minimized;
            Opacity = 0;
            Load += (_, _) => Hide();
        }
    }

    private async Task InitWebViewAsync()
    {
        if (_webView is null) { OpenExternalFallback(); return; }
        try
        {
            var userDataDir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "UniversalPOS", "WebView2");
            Directory.CreateDirectory(userDataDir);

            var env = await CoreWebView2Environment.CreateAsync(null, userDataDir);
            await _webView.EnsureCoreWebView2Async(env);

            var core = _webView.CoreWebView2;
            core.Settings.AreDefaultContextMenusEnabled = true;
            core.Settings.AreDevToolsEnabled = false;
            core.Settings.IsStatusBarEnabled = false;
            core.Settings.IsZoomControlEnabled = true;
            core.DocumentTitleChanged += (_, _) =>
            {
                if (!string.IsNullOrWhiteSpace(core.DocumentTitle))
                    Text = $"{core.DocumentTitle}  —  Sync: {_wifiUrl}";
            };
            core.DownloadStarting += (_, args) =>
            {
                var dlDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads");
                if (Directory.Exists(dlDir))
                {
                    var fn = Path.GetFileName(args.ResultFilePath);
                    args.ResultFilePath = Path.Combine(dlDir, fn);
                }
                _tray.ShowBalloonTip(2500, "My Restaurant Export", $"Saved to Downloads: {Path.GetFileName(args.ResultFilePath)}", ToolTipIcon.Info);
            };
            core.NavigationStarting += (_, args) =>
            {
                if (Uri.TryCreate(args.Uri, UriKind.Absolute, out var u))
                {
                    var isLocalOrigin = (u.Scheme == Uri.UriSchemeHttp) &&
                                        (u.Host.Equals("localhost", StringComparison.OrdinalIgnoreCase) || u.Host == "127.0.0.1") &&
                                        u.Port == _port;
                    if (!isLocalOrigin)
                    {
                        args.Cancel = true;
                        if (u.Scheme is "http" or "https")
                            try { Process.Start(new ProcessStartInfo(u.AbsoluteUri) { UseShellExecute = true }); } catch { }
                    }
                }
            };
            core.NewWindowRequested += (_, args) =>
            {
                args.Handled = true;
                if (Uri.TryCreate(args.Uri, UriKind.Absolute, out var u) &&
                    (u.Scheme == Uri.UriSchemeHttp || u.Scheme == Uri.UriSchemeHttps))
                {
                    try { Process.Start(new ProcessStartInfo(u.AbsoluteUri) { UseShellExecute = true }); } catch { }
                }
            };

            _webView.Source = new Uri($"http://localhost:{_port}/");
        }
        catch (Exception ex)
        {
            _tray.ShowBalloonTip(4000, "My Restaurant POS", $"WebView2 unavailable ({ex.Message}). Opening default browser.", ToolTipIcon.Warning);
            OpenExternalFallback();
        }
    }

    private void OpenExternalFallback()
    {
        try { Process.Start(new ProcessStartInfo($"http://localhost:{_port}/") { UseShellExecute = true }); } catch { }
    }

    private void ShowAndActivate()
    {
        Opacity = 1;
        ShowInTaskbar = true;
        Show();
        if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Maximized;
        Activate();
        BringToFront();
    }

    private void CopySyncUrl(string url, string title)
    {
        try
        {
            Clipboard.SetText(url);
            _tray.ShowBalloonTip(2000, title, url, ToolTipIcon.Info);
        }
        catch { }
    }

    private void OpenDataFolder()
    {
        try
        {
            var dataDir = Path.Combine(_dataRoot, "data");
            Directory.CreateDirectory(dataDir);
            Process.Start(new ProcessStartInfo("explorer.exe", dataDir) { UseShellExecute = true });
        }
        catch { }
    }

    private void OnFormClosingHandler(object? sender, FormClosingEventArgs e)
    {
        if (!_exiting && e.CloseReason == CloseReason.UserClosing)
        {
            e.Cancel = true;
            Hide();
            if (!_trayHintShown)
            {
                _trayHintShown = true;
                _tray.ShowBalloonTip(3500, "My Restaurant Master Server Running",
                    $"Still syncing phones on {_wifiUrl}. Right-click the BM tray icon to Exit.",
                    ToolTipIcon.Info);
            }
        }
    }

    private void ExitCompletely()
    {
        var confirm = MessageBox.Show(
            "Stop the My Restaurant Master Server?\n\nPhones on Wi-Fi will not be able to sync until you reopen this app.",
            "Exit Master Server",
            MessageBoxButtons.YesNo,
            MessageBoxIcon.Question);
        if (confirm != DialogResult.Yes) return;

        _exiting = true;
        _tray.Visible = false;
        _tray.Dispose();
        try { _webView?.Dispose(); } catch { }
        Close();
        Application.Exit();
    }
}
