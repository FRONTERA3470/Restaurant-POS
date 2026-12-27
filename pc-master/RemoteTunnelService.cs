using System.Diagnostics;
using System.Text.RegularExpressions;

namespace UniversalPos;

/// <summary>
/// Manages an optional Cloudflare Quick Tunnel (cloudflared.exe) so Android POS devices
/// on mobile data (4G/5G outside the hotel Wi-Fi) can sync seamlessly with this PC Master Server
/// over HTTPS — solving Jio AirFiber / ISP CGNAT with zero router port-forwarding.
/// </summary>
public sealed class RemoteTunnelService : IDisposable
{
    private static readonly Regex TunnelUrlRegex = new(@"https://[a-z0-9-]+\.trycloudflare\.com", RegexOptions.IgnoreCase | RegexOptions.Compiled);

    private readonly object _sync = new();
    private readonly string _rootDir;
    private readonly int _port;
    private Process? _proc;

    public bool Running { get; private set; }
    public string PublicUrl { get; private set; } = "";
    public string Status { get; private set; } = "Stopped";
    public string LastError { get; private set; } = "";
    public long StartedAtMs { get; private set; }
    public bool BinaryAvailable => FindBinary() is not null;

    public RemoteTunnelService(string rootDir, int port)
    {
        _rootDir = rootDir;
        _port = port;
    }

    public string? FindBinary()
    {
        var isWin = OperatingSystem.IsWindows();
        var binName = isWin ? "cloudflared.exe" : "cloudflared";
        var candidates = isWin
            ? new[]
            {
                Path.Combine(_rootDir, binName),
                Path.Combine(AppContext.BaseDirectory, binName),
                @"C:\Program Files (x86)\cloudflared\cloudflared.exe",
                @"C:\Program Files\cloudflared\cloudflared.exe"
            }
            : new[]
            {
                Path.Combine(_rootDir, binName),
                Path.Combine(AppContext.BaseDirectory, binName),
                "/usr/local/bin/cloudflared",
                "/usr/bin/cloudflared"
            };
        foreach (var c in candidates)
        {
            if (File.Exists(c)) return c;
        }
        return null;
    }

    public object GetStatus()
    {
        lock (_sync)
        {
            return new
            {
                available = BinaryAvailable,
                running = Running && _proc is { HasExited: false },
                publicUrl = PublicUrl,
                status = Status,
                lastError = LastError,
                startedAtMs = StartedAtMs
            };
        }
    }

    public (bool Ok, string Message) Start()
    {
        lock (_sync)
        {
            if (Running && _proc is { HasExited: false })
                return (true, string.IsNullOrEmpty(PublicUrl) ? "Tunnel starting…" : $"Already running: {PublicUrl}");

            var exe = FindBinary();
            if (exe is null)
            {
                Status = "cloudflared.exe missing";
                LastError = "Place cloudflared.exe next to UniversalPos-Master.exe to enable mobile-data sync.";
                return (false, LastError);
            }

            try
            {
                var psi = new ProcessStartInfo
                {
                    FileName = exe,
                    Arguments = $"tunnel --url http://127.0.0.1:{_port} --protocol http2 --no-autoupdate",
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true
                };

                var p = new Process { StartInfo = psi, EnableRaisingEvents = true };
                p.OutputDataReceived += (_, e) => HandleLine(e.Data);
                p.ErrorDataReceived += (_, e) => HandleLine(e.Data);
                p.Exited += (_, _) =>
                {
                    lock (_sync)
                    {
                        if (_proc == p)
                        {
                            Running = false;
                            if (Status != "Stopped") Status = "Disconnected";
                        }
                    }
                };

                PublicUrl = "";
                LastError = "";
                Status = "Connecting…";
                StartedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                Running = true;
                _proc = p;

                if (!p.Start())
                {
                    Running = false;
                    Status = "Failed to start";
                    LastError = "Could not launch cloudflared.exe.";
                    return (false, LastError);
                }

                p.BeginOutputReadLine();
                p.BeginErrorReadLine();
                return (true, "Starting remote HTTPS tunnel…");
            }
            catch (Exception ex)
            {
                Running = false;
                Status = "Error";
                LastError = ex.Message;
                return (false, ex.Message);
            }
        }
    }

    private void HandleLine(string? line)
    {
        if (string.IsNullOrWhiteSpace(line)) return;
        var m = TunnelUrlRegex.Match(line);
        if (m.Success)
        {
            lock (_sync)
            {
                PublicUrl = m.Value.TrimEnd('/');
                Status = "Live (Mobile Data Ready)";
                LastError = "";
            }
        }
        else if (line.Contains("ERR ", StringComparison.OrdinalIgnoreCase) && string.IsNullOrEmpty(PublicUrl))
        {
            lock (_sync)
            {
                LastError = line.Length > 180 ? line[..180] : line;
            }
        }
    }

    public void Stop()
    {
        lock (_sync)
        {
            Status = "Stopped";
            Running = false;
            PublicUrl = "";
            if (_proc is not null)
            {
                try { if (!_proc.HasExited) _proc.Kill(entireProcessTree: true); } catch { }
                try { _proc.Dispose(); } catch { }
                _proc = null;
            }
        }
    }

    public void Dispose() => Stop();
}
