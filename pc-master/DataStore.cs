using System.Text.Json;
using System.Text.Json.Nodes;

namespace UniversalPos;

public sealed class DataStore
{
    private readonly string _dataDir;
    private readonly string _dbPath;
    private readonly string _backupDir;
    private readonly SemaphoreSlim _lock = new(1, 1);
    private readonly JsonSerializerOptions _jsonOpts = new()
    {
        WriteIndented = true,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true
    };

    private RestaurantDb _db;
    private long _changeSeq = 1;

    public DataStore(string rootDir)
    {
        _dataDir = Path.Combine(rootDir, "data");
        _backupDir = Path.Combine(_dataDir, "backups");
        _dbPath = Path.Combine(_dataDir, "db.json");
        Directory.CreateDirectory(_dataDir);
        Directory.CreateDirectory(_backupDir);
        _db = LoadOrMigrate();
    }

    public long ChangeSeq => Interlocked.Read(ref _changeSeq);

    public async Task<T> ReadAsync<T>(Func<RestaurantDb, T> reader)
    {
        await _lock.WaitAsync();
        try { return reader(_db); }
        finally { _lock.Release(); }
    }

    public async Task<T> WriteAsync<T>(Func<RestaurantDb, T> mutator)
    {
        await _lock.WaitAsync();
        try
        {
            var result = mutator(_db);
            EnsureDefaultsAndMigrations(_db);
            EnsureDailyTokenReset(_db);
            SaveUnsafe(_db);
            Interlocked.Increment(ref _changeSeq);
            return result;
        }
        finally { _lock.Release(); }
    }

    public async Task<T> WriteIfChangedAsync<T>(Func<RestaurantDb, (T Result, bool Changed)> mutator)
    {
        await _lock.WaitAsync();
        try
        {
            var (result, changed) = mutator(_db);
            if (changed)
            {
                EnsureDefaultsAndMigrations(_db);
                EnsureDailyTokenReset(_db);
                SaveUnsafe(_db);
                Interlocked.Increment(ref _changeSeq);
            }
            return result;
        }
        finally { _lock.Release(); }
    }

    /// <summary>
    /// Exact conflict-free merge matching Android PosRepository.mergeDatabases(local, remote).
    /// Also extracts device/staff summary stats so the Master UI displays connected phones live.
    /// </summary>
    public async Task<(string MergedJson, int RemoteBills, int RemoteOrders, int RemoteExpenses, List<string> RemoteDevices, List<string> RemoteStaff)>
        SyncWithAndroidJsonAsync(string rawPayload)
    {
        await _lock.WaitAsync();
        try
        {
            var remoteNode = JsonNode.Parse(rawPayload)?.AsObject()
                ?? throw new InvalidDataException("Invalid sync JSON object.");

            var remoteDb = ParseAndroidDbObject(remoteNode);
            var devices = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            var staff = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

            foreach (var b in remoteDb.Bills)
            {
                if (!string.IsNullOrWhiteSpace(b.DeviceName)) devices.Add(b.DeviceName.Trim());
                if (!string.IsNullOrWhiteSpace(b.StaffName)) staff.Add(b.StaffName.Trim());
            }
            foreach (var o in remoteDb.ActiveOrders)
            {
                if (!string.IsNullOrWhiteSpace(o.DeviceName)) devices.Add(o.DeviceName.Trim());
                if (!string.IsNullOrWhiteSpace(o.StaffName)) staff.Add(o.StaffName.Trim());
            }
            foreach (var e in remoteDb.Expenses)
            {
                if (!string.IsNullOrWhiteSpace(e.DeviceName)) devices.Add(e.DeviceName.Trim());
                if (!string.IsNullOrWhiteSpace(e.StaffName)) staff.Add(e.StaffName.Trim());
            }

            // Track before/after state to skip disk write & changeSeq bump when idle phones poll with zero changes
            static string Snap(RestaurantDb x) =>
                $"{x.Bills.Count}:{x.Bills.Sum(b => b.BillNumber + b.TokenNumber)}:{x.Bills.Count(b => b.Status == "cancelled")}:{x.Bills.Sum(b => b.TokenStatusUpdatedAtMs)}:{x.ActiveOrders.Count}:{x.ActiveOrders.Sum(o => o.UpdatedAtMs)}:{string.Join(",", x.ActiveOrders.OrderBy(o => o.Id).Select(o => $"{o.Id}:{o.TokenNumber}:{o.Status}:{o.PaymentStatus}:{o.Guests}"))}:{x.Expenses.Count}:{x.CounterBalances.Values.Sum(c => c.UpdatedAtMs)}:{x.PendingQrOrders.Count}:{x.PendingQrOrders.Sum(q => q.UpdatedAtMs)}:{x.Staff.Count}:{x.Attendance.Count}:{x.AttendanceUpdatedAt.Values.Sum()}:{x.StaffAdvances.Count}:{x.Bookings.Count}:{x.Bookings.Count(b => b.Status == "cancelled" || b.Status == "completed" || b.Status == "seated")}:{x.TableModes.Count}:{string.Join(",", x.TableModes.OrderBy(k => k.Key).Select(k => $"{k.Key}={k.Value}"))}:{x.TableModeUpdatedAt.Values.Sum()}:{x.LoggedDevices.Count}:{x.LoggedDevices.Sum(l => l.LastSeenMs)}:{x.DeletedOrderIds.Count}:{x.CatalogUpdatedAt}:{x.WebMenuUpdatedAt}:{x.UpiUpdatedAt}";
            var beforeSnap = Snap(_db);

            MergeInto(_db, remoteDb);
            EnsureDefaultsAndMigrations(_db);
            EnsureDailyTokenReset(_db);

            var afterSnap = Snap(_db);
            if (afterSnap != beforeSnap)
            {
                SaveUnsafe(_db);
                Interlocked.Increment(ref _changeSeq);
            }

            var includeCatalog = remoteDb.CatalogUpdatedAt < _db.CatalogUpdatedAt;
            var mergedJson = SerializeForAndroidSync(_db, indented: false, includeCatalog: includeCatalog);
            return (mergedJson, remoteDb.Bills.Count, remoteDb.ActiveOrders.Count, remoteDb.Expenses.Count, devices.ToList(), staff.ToList());
        }
        finally
        {
            _lock.Release();
        }
    }

    public async Task<string> ExportBackupJsonAsync()
    {
        await _lock.WaitAsync();
        try { return SerializeForAndroidSync(_db, indented: true); }
        finally { _lock.Release(); }
    }

    public async Task MergeRestoreBackupAsync(string rawJson)
    {
        await SyncWithAndroidJsonAsync(rawJson);
    }

    private static void MergeInto(RestaurantDb local, RestaurantDb remote)
    {
        // Bills: union by id; never drop settled bills; cancelled beats paid
        var billsMap = new Dictionary<string, BillRecord>(StringComparer.Ordinal);
        foreach (var b in local.Bills) billsMap[b.Id] = b;
        foreach (var rb in remote.Bills)
        {
            if (!billsMap.TryGetValue(rb.Id, out var lb))
                billsMap[rb.Id] = rb;
            else if (lb.Status != "cancelled" && rb.Status == "cancelled")
                billsMap[rb.Id] = rb;
            else if (rb.TokenStatusUpdatedAtMs > lb.TokenStatusUpdatedAtMs)
            {
                lb.TokenStatus = rb.TokenStatus;
                lb.TokenStatusUpdatedAtMs = rb.TokenStatusUpdatedAtMs;
            }
        }
        local.Bills = billsMap.Values.OrderByDescending(b => b.SettledAtMs).ToList();
        var settledIds = local.Bills.Select(b => b.Id).ToHashSet(StringComparer.Ordinal);

        // Active orders: latest updatedAtMs wins; drop orders already settled OR tombstoned (cleared/cancelled)
        var pruneBefore = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - 7L * 86_400_000L;
        var delMap = new Dictionary<string, long>(StringComparer.Ordinal);
        foreach (var kv in local.DeletedOrderIds.Concat(remote.DeletedOrderIds))
        {
            if (kv.Value < pruneBefore) continue;
            if (!delMap.TryGetValue(kv.Key, out var prevTs) || kv.Value > prevTs)
                delMap[kv.Key] = kv.Value;
        }
        local.DeletedOrderIds = delMap;

        var ordersMap = new Dictionary<string, OrderRecord>(StringComparer.Ordinal);
        foreach (var o in local.ActiveOrders.Concat(remote.ActiveOrders))
        {
            if (settledIds.Contains(o.Id)) continue;
            if (delMap.TryGetValue(o.Id, out var delTs) && o.UpdatedAtMs <= delTs) continue;
            if (!ordersMap.TryGetValue(o.Id, out var prev) || o.UpdatedAtMs > prev.UpdatedAtMs)
                ordersMap[o.Id] = o;
        }
        local.ActiveOrders = ordersMap.Values.OrderBy(o => o.CreatedAtMs).ToList();

        // Bookings: union by id; cancelled > completed > seated > confirmed
        static int BookRank(string s) => (s ?? "").ToLowerInvariant() switch
        {
            "cancelled" => 4,
            "completed" => 3,
            "seated" => 2,
            _ => 1
        };
        var bookingsMap = new Dictionary<string, BookingRecord>(StringComparer.Ordinal);
        foreach (var bk in local.Bookings.Concat(remote.Bookings))
        {
            if (!bookingsMap.TryGetValue(bk.Id, out var prev) || BookRank(bk.Status) > BookRank(prev.Status))
                bookingsMap[bk.Id] = bk;
        }
        local.Bookings = bookingsMap.Values.OrderByDescending(b => b.CreatedAtMs).ToList();

        // Expenses: union by id
        var expMap = new Dictionary<string, ExpenseRecord>(StringComparer.Ordinal);
        foreach (var ex in local.Expenses.Concat(remote.Expenses))
            expMap[ex.Id] = ex;
        local.Expenses = expMap.Values.OrderByDescending(e => e.CreatedAtMs).ToList();

        // Staff, Attendance & Staff Advances: union by id / merge keys
        var staffMap = new Dictionary<string, StaffMember>(StringComparer.Ordinal);
        foreach (var st in local.Staff) staffMap[st.Id] = st;
        foreach (var st in remote.Staff) staffMap.TryAdd(st.Id, st);
        local.Staff = staffMap.Values.OrderBy(s => s.CreatedAtMs).ToList();

        // Attendance: Last-Write-Wins per key using AttendanceUpdatedAt (supports cycling & blank clears!)
        var allAttKeys = new HashSet<string>(local.Attendance.Keys, StringComparer.Ordinal);
        allAttKeys.UnionWith(remote.Attendance.Keys);
        allAttKeys.UnionWith(remote.AttendanceUpdatedAt.Keys);
        foreach (var k in allAttKeys)
        {
            var rHasTs = remote.AttendanceUpdatedAt.TryGetValue(k, out var rTs);
            var lHasTs = local.AttendanceUpdatedAt.TryGetValue(k, out var lTs);
            var rVal = remote.Attendance.TryGetValue(k, out var rv) ? rv : "";
            var lVal = local.Attendance.TryGetValue(k, out var lv) ? lv : "";

            if (rHasTs && (!lHasTs || rTs > lTs))
            {
                if (string.IsNullOrWhiteSpace(rVal)) local.Attendance.Remove(k);
                else local.Attendance[k] = rVal;
                local.AttendanceUpdatedAt[k] = rTs;
            }
            else if (!lHasTs && string.IsNullOrWhiteSpace(lVal) && !string.IsNullOrWhiteSpace(rVal))
            {
                // Legacy pre-timestamp import only when local has never touched this cell
                local.Attendance[k] = rVal;
            }
        }

        var advMap = new Dictionary<string, StaffAdvanceRecord>(StringComparer.Ordinal);
        foreach (var ad in local.StaffAdvances.Concat(remote.StaffAdvances))
            advMap[ad.Id] = ad;
        local.StaffAdvances = advMap.Values.OrderByDescending(a => a.CreatedAtMs).ToList();

        // Logged-In Devices: latest lastSeenMs wins per DeviceKey
        var devMap = new Dictionary<string, LoggedDeviceRecord>(StringComparer.OrdinalIgnoreCase);
        foreach (var dv in local.LoggedDevices.Concat(remote.LoggedDevices))
        {
            var key = string.IsNullOrWhiteSpace(dv.DeviceKey) ? $"{dv.DeviceName}|{dv.StaffName}" : dv.DeviceKey;
            dv.DeviceKey = key;
            if (!devMap.TryGetValue(key, out var prev) || dv.LastSeenMs > prev.LastSeenMs)
                devMap[key] = dv;
        }
        local.LoggedDevices = devMap.Values.OrderByDescending(x => x.LastSeenMs).ToList();

        // PC Master is authoritative for menu, prices, categories & tables (spaces).
        // Only adopt remote catalog if this fresh Master has never been initialized (CatalogUpdatedAt == 0).
        if (local.CatalogUpdatedAt == 0 && remote.CatalogUpdatedAt > 0 && remote.MenuItems.Count > 0)
        {
            local.Categories = remote.Categories.OrderBy(c => c.SortOrder).ToList();
            local.MenuItems = remote.MenuItems.OrderBy(m => m.SortOrder).ToList();
            if (remote.Spaces.Count > 0) local.Spaces = remote.Spaces.OrderBy(s => s.SortOrder).ToList();
            local.CatalogUpdatedAt = remote.CatalogUpdatedAt;
        }
        else if (local.CatalogUpdatedAt == 0)
        {
            var catMap = new Dictionary<string, MenuCategory>(StringComparer.Ordinal);
            foreach (var c in local.Categories) catMap[c.Id] = c;
            foreach (var c in remote.Categories) catMap.TryAdd(c.Id, c);
            local.Categories = catMap.Values.OrderBy(c => c.SortOrder).ToList();

            var menuMap = new Dictionary<string, MenuItem>(StringComparer.Ordinal);
            foreach (var m in local.MenuItems) menuMap[m.Id] = m;
            foreach (var m in remote.MenuItems) menuMap.TryAdd(m.Id, m);
            local.MenuItems = menuMap.Values.OrderBy(m => m.SortOrder).ToList();
        }

        // Keep Master PC Admin password hash untouched on sync
        if (string.IsNullOrWhiteSpace(local.Settings.AdminPasswordHash) && !string.IsNullOrWhiteSpace(remote.Settings.AdminPasswordHash))
            local.Settings.AdminPasswordHash = remote.Settings.AdminPasswordHash;

        // Pending QR Orders: latest UpdatedAtMs wins (keep last 24h)
        var qrPrune = DateTimeOffset.UtcNow.AddHours(-24).ToUnixTimeMilliseconds();
        var qrMap = new Dictionary<string, PendingQrOrder>(StringComparer.Ordinal);
        foreach (var q in local.PendingQrOrders.Concat(remote.PendingQrOrders))
        {
            if (string.IsNullOrWhiteSpace(q.Id) || (q.Status != "pending" && q.UpdatedAtMs < qrPrune)) continue;
            if (!qrMap.TryGetValue(q.Id, out var prev) || q.UpdatedAtMs > prev.UpdatedAtMs)
                qrMap[q.Id] = q;
        }
        local.PendingQrOrders = qrMap.Values.OrderByDescending(q => q.CreatedAtMs).Take(60).ToList();

        // Counter closing balances: Last-Write-Wins by UpdatedAtMs per DateIso
        foreach (var kv in remote.CounterBalances)
        {
            if (string.IsNullOrWhiteSpace(kv.Key) || kv.Value is null) continue;
            if (!local.CounterBalances.TryGetValue(kv.Key, out var prev) || kv.Value.UpdatedAtMs > prev.UpdatedAtMs)
                local.CounterBalances[kv.Key] = kv.Value;
        }

        // TableModes: Last-Write-Wins using TableModeUpdatedAt timestamps!
        foreach (var kv in remote.TableModes)
        {
            var rTs = remote.TableModeUpdatedAt.TryGetValue(kv.Key, out var rt) ? rt : 0L;
            var lTs = local.TableModeUpdatedAt.TryGetValue(kv.Key, out var lt) ? lt : -1L;
            if (!string.IsNullOrWhiteSpace(kv.Value) && (!local.TableModes.ContainsKey(kv.Key) || rTs > lTs))
            {
                local.TableModes[kv.Key] = kv.Value;
                local.TableModeUpdatedAt[kv.Key] = rTs;
            }
        }

        // Counters: max across both devices + SERVER-AUTHORITATIVE duplicate TokenNumber & BillNumber resolver
        static string DayKey(long ms) => EscPosPrinter.ToIstMs(ms).ToString("yyyy-MM-dd");
        var todayIso = EscPosPrinter.ToIst(DateTime.UtcNow).ToString("yyyy-MM-dd");
        var maxBillNo = local.Bills.Count > 0 ? local.Bills.Max(b => b.BillNumber) : 1000;
        var nextBillNo = Math.Max(Math.Max(local.NextBillNumber, remote.NextBillNumber), maxBillNo + 1);

        var maxTokenToday = 0;
        foreach (var b in local.Bills)
            if (DayKey(b.SettledAtMs) == todayIso && b.TokenNumber > maxTokenToday) maxTokenToday = b.TokenNumber;
        foreach (var o in local.ActiveOrders)
            if (DayKey(o.CreatedAtMs) == todayIso && o.TokenNumber > maxTokenToday) maxTokenToday = o.TokenNumber;
        var nextTokenNo = Math.Max(Math.Max(local.NextOrderToken, remote.NextOrderToken), maxTokenToday + 1);

        // 1) Guarantee unique BillNumber across all settled bills (earlier bill keeps its number)
        var usedBillNos = new HashSet<int>();
        foreach (var b in local.Bills.OrderBy(x => x.SettledAtMs).ThenBy(x => x.Id, StringComparer.Ordinal))
        {
            if (b.BillNumber <= 0 || !usedBillNos.Add(b.BillNumber))
            {
                b.BillNumber = nextBillNo++;
                b.InvoiceNo = $"INV-{b.BillNumber}";
                usedBillNos.Add(b.BillNumber);
            }
        }

        // 2) Guarantee unique TokenNumber per IST day across BOTH settled bills AND active orders/parcels/tokens
        var usedTokens = new HashSet<(string Day, int Tok)>();
        foreach (var b in local.Bills.OrderBy(x => x.SettledAtMs).ThenBy(x => x.Id, StringComparer.Ordinal))
        {
            var day = DayKey(b.SettledAtMs);
            if (b.TokenNumber > 0 && !usedTokens.Add((day, b.TokenNumber)))
            {
                var oldTok = b.TokenNumber;
                var newTok = nextTokenNo++;
                b.TokenNumber = newTok;
                if (b.SpaceName == $"Prepaid Token #{oldTok}") b.SpaceName = $"Prepaid Token #{newTok}";
                if (b.SpaceName == $"Parcel #{oldTok}") b.SpaceName = $"Parcel #{newTok}";
                usedTokens.Add((day, newTok));
            }
        }
        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        foreach (var o in local.ActiveOrders.OrderBy(x => x.CreatedAtMs).ThenBy(x => x.Id, StringComparer.Ordinal))
        {
            var day = DayKey(o.CreatedAtMs);
            if (o.TokenNumber <= 0 || !usedTokens.Add((day, o.TokenNumber)))
            {
                var oldTok = o.TokenNumber;
                var newTok = nextTokenNo++;
                o.TokenNumber = newTok;
                if (o.SpaceName == $"Parcel #{oldTok}") o.SpaceName = $"Parcel #{newTok}";
                if (o.SpaceName == $"Prepaid Token #{oldTok}") o.SpaceName = $"Prepaid Token #{newTok}";
                o.UpdatedAtMs = Math.Max(o.UpdatedAtMs + 1, nowMs);
                usedTokens.Add((day, newTok));
            }
        }

        local.NextBillNumber = nextBillNo;
        local.NextOrderToken = nextTokenNo;
        local.NextKotNumber = Math.Max(local.NextKotNumber, remote.NextKotNumber);
        if (string.CompareOrdinal(remote.LastResetDate, local.LastResetDate) > 0)
            local.LastResetDate = remote.LastResetDate;
    }

    private RestaurantDb LoadOrMigrate()
    {
        if (File.Exists(_dbPath))
        {
            try
            {
                var raw = File.ReadAllText(_dbPath);
                var obj = JsonNode.Parse(raw)?.AsObject();
                if (obj is not null)
                {
                    var db = ParseAndroidDbObject(obj);
                    EnsureDefaultsAndMigrations(db);
                    EnsureDailyTokenReset(db);
                    SaveUnsafe(db);
                    return db;
                }
            }
            catch
            {
                File.Copy(_dbPath, _dbPath + ".corrupt-" + DateTime.UtcNow.ToString("yyyyMMddHHmmss"), overwrite: true);
            }
        }
        var fresh = BuildFreshDb();
        EnsureDefaultsAndMigrations(fresh);
        SaveUnsafe(fresh);
        return fresh;
    }

    private void SaveUnsafe(RestaurantDb db)
    {
        var json = JsonSerializer.Serialize(db, _jsonOpts);
        var tmp = $"{_dbPath}.{Guid.NewGuid().ToString("N")[..6]}.tmp";
        File.WriteAllText(tmp, json);
        Exception? lastEx = null;
        for (int attempt = 0; attempt < 5; attempt++)
        {
            try
            {
                File.Move(tmp, _dbPath, overwrite: true);
                lastEx = null;
                break;
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                lastEx = ex;
                Thread.Sleep(20 * (attempt + 1));
            }
        }
        if (lastEx is not null)
        {
            try { File.Delete(tmp); } catch { }
            throw lastEx;
        }

        var dailyBackup = Path.Combine(_backupDir, $"db-{EscPosPrinter.ToIst(DateTime.UtcNow):yyyy-MM-dd}.json");
        if (!File.Exists(dailyBackup))
        {
            try { File.WriteAllText(dailyBackup, json); } catch { }
        }
    }

    private static void EnsureDailyTokenReset(RestaurantDb db)
    {
        var today = EscPosPrinter.ToIst(DateTime.UtcNow).ToString("yyyy-MM-dd");
        if (db.LastResetDate != today)
        {
            db.LastResetDate = today;
            if (db.ActiveOrders.Count == 0)
            {
                db.NextOrderToken = 1;
                db.NextKotNumber = 1;
            }
        }
    }

    private static void EnsureDefaultsAndMigrations(RestaurantDb db)
    {
        // Only seed spaces if missing; preserve Admin edits/renames/extra tables!
        if (db.Spaces is null || db.Spaces.Count == 0)
        {
            db.Spaces = DefaultSpaces(db.Settings.CabinHourlyRate);
        }
        else if (db.CatalogUpdatedAt == 0)
        {
            var defaults = DefaultSpaces(db.Settings.CabinHourlyRate);
            foreach (var def in defaults)
            {
                if (!db.Spaces.Any(s => s.Id == def.Id))
                    db.Spaces.Add(def);
            }
            // Keep cabins synced to configured hourly rate only if unchanged/zero
            foreach (var c in db.Spaces.Where(s => s.Type == "cabin" && s.CabinCharge <= 0))
                c.CabinCharge = db.Settings.CabinHourlyRate;
        }
        db.Expenses ??= new List<ExpenseRecord>();
        db.Staff ??= new List<StaffMember>();
        db.Attendance ??= new Dictionary<string, string>();
        db.AttendanceUpdatedAt ??= new Dictionary<string, long>();
        db.StaffAdvances ??= new List<StaffAdvanceRecord>();
        db.DeletedOrderIds ??= new Dictionary<string, long>();
        db.LoggedDevices ??= new List<LoggedDeviceRecord>();
        db.TableModes ??= new Dictionary<string, string>();
        db.TableModeUpdatedAt ??= new Dictionary<string, long>();
        db.CounterBalances ??= new Dictionary<string, CounterBalanceRecord>();
        db.PendingQrOrders ??= new List<PendingQrOrder>();
        db.Inventory ??= new List<InventoryItem>();
        db.Recipes ??= new List<RecipeLine>();
        db.AuditLogs ??= new List<AuditLogEntry>();
        db.BranchSummaries ??= new List<BranchSummarySnapshot>();
        db.Settings.Printer ??= new PrinterSettings();
        db.Settings.Ecosystem ??= new EcosystemSettings();
        db.Settings.PaymentGateway ??= new PaymentGatewaySettings();
        db.Settings.Otp ??= new OtpSettings();
        db.Settings.Otp.RecoveryCodeHashes ??= new List<string>();
        db.Settings.Branch ??= new BranchSettings();
        if (string.IsNullOrWhiteSpace(db.Settings.Language)) db.Settings.Language = "en";
        if (string.IsNullOrWhiteSpace(db.Settings.MasterDeviceName))
            db.Settings.MasterDeviceName = $"PC Master ({Environment.MachineName})";
        if (db.Settings.CabinHourlyRate <= 0) db.Settings.CabinHourlyRate = 300m;
        if (db.Settings.SyncPort <= 1024) db.Settings.SyncPort = 8080;
        if (db.Settings.SyncIntervalSeconds < 5 || db.Settings.SyncIntervalSeconds > 300) db.Settings.SyncIntervalSeconds = 15;
        if (string.IsNullOrWhiteSpace(db.Settings.AdminPasswordHash))
            db.Settings.AdminPasswordHash = AdminAuth.HashPassword(AdminAuth.DefaultPassword);
        if (string.IsNullOrWhiteSpace(db.Settings.GuestWifiSsid))
            db.Settings.GuestWifiSsid = "YourGuestWiFi";
        if (string.IsNullOrWhiteSpace(db.Settings.GuestWifiPassword))
            db.Settings.GuestWifiPassword = "";
        if (string.IsNullOrWhiteSpace(db.Settings.QrOrderBaseUrl))
            db.Settings.QrOrderBaseUrl = "http://192.168.1.100:8080";

        // Exact same Beverages & Drinks seed IDs as Android PosRepository.kt so sync never duplicates!
        if (!db.Categories.Any(c => c.Id == "cat-beverages"))
        {
            var nextSort = db.Categories.Count > 0 ? db.Categories.Max(c => c.SortOrder) + 1 : 1;
            db.Categories.Add(new MenuCategory { Id = "cat-beverages", Name = "Cold Drinks & Water", Group = "Beverages & Drinks", SortOrder = nextSort });
        }
        var starterDrinks = new[]
        {
            ("bm-bev-water", "Mineral Water (1L)", "Packaged drinking water", "bm-bev-w1", 20m),
            ("bm-bev-cd250", "Cold Drink (250ml)", "Chilled soft drink", "bm-bev-c1", 25m),
            ("bm-bev-cd750", "Cold Drink (750ml)", "Family bottle", "bm-bev-c2", 45m),
            ("bm-bev-masala", "Masala Cold Drink", "Spiced chilled soda", "bm-bev-m1", 40m),
            ("bm-bev-soda", "Fresh Lime Soda", "Sweet / Salted", "bm-bev-s1", 35m),
            ("bm-bev-lassi", "Sweet Lassi", "Creamy Punjabi lassi", "bm-bev-l1", 45m),
            ("bm-bev-chai", "Special Chai / Tea", "Hot milk tea", "bm-bev-t1", 15m),
            ("bm-bev-coffee", "Hot Coffee", "Classic milk coffee", "bm-bev-cf1", 30m)
        };
        int seq = db.MenuItems.Count + 1;
        foreach (var (id, name, desc, vId, price) in starterDrinks)
        {
            if (!db.MenuItems.Any(m => m.Id == id))
            {
                db.MenuItems.Add(new MenuItem
                {
                    Id = id,
                    CategoryId = "cat-beverages",
                    Name = name,
                    Description = desc,
                    Diet = "veg",
                    Available = true,
                    SortOrder = seq++,
                    Variants = new List<MenuVariant> { new() { Id = vId, Label = "Regular", Price = price } }
                });
            }
        }

        // ==================== 12 GENERIC CATEGORIES MIGRATION (Non-destructive; keeps all dish IDs & prices!) ====================
        var genericCats = new List<MenuCategory>
        {
            new() { Id = "cat-thali",          Name = "Thali",            Group = "Generic", SortOrder = 1 },
            new() { Id = "cat-rice",           Name = "Rice",             Group = "Generic", SortOrder = 2 },
            new() { Id = "cat-breads",         Name = "Breads",           Group = "Generic", SortOrder = 3 },
            new() { Id = "cat-chicken",        Name = "Chicken",          Group = "Generic", SortOrder = 4 },
            new() { Id = "cat-paneer",         Name = "Paneer",           Group = "Generic", SortOrder = 5 },
            new() { Id = "cat-mutton",         Name = "Mutton",           Group = "Generic", SortOrder = 6 },
            new() { Id = "cat-egg",            Name = "Egg",              Group = "Generic", SortOrder = 7 },
            new() { Id = "cat-mushroom",       Name = "Mushroom",         Group = "Generic", SortOrder = 8 },
            new() { Id = "cat-dal-sabji",      Name = "Dal & Sabji",      Group = "Generic", SortOrder = 9 },
            new() { Id = "cat-snacks-chinese", Name = "Snacks & Chinese", Group = "Generic", SortOrder = 10 },
            new() { Id = "cat-salad",          Name = "Salad",            Group = "Generic", SortOrder = 11 },
            new() { Id = "cat-beverages",      Name = "Beverages",        Group = "Generic", SortOrder = 12 }
        };

        var genericCatIds = genericCats.Select(c => c.Id).ToHashSet(StringComparer.OrdinalIgnoreCase);

        (string CatId, string SubCat) ClassifyGeneric(MenuItem m)
        {
            var n = (m.Name ?? "").Trim();
            var nl = n.ToLowerInvariant();
            var old = (m.CategoryId ?? "").ToLowerInvariant();
            bool Has(string kw) => nl.Contains(kw, StringComparison.OrdinalIgnoreCase);
            bool HasWord(string kw) => System.Text.RegularExpressions.Regex.IsMatch(nl, $@"\b{System.Text.RegularExpressions.Regex.Escape(kw)}\b", System.Text.RegularExpressions.RegexOptions.IgnoreCase);

            // Combos first (so "Fry Rice + Munchurian" stays in Combos, not Rice!)
            if (old == "cat-combo" || n.Contains('+') || HasWord("combo")) return ("cat-snacks-chinese", "Combos");
            // Beverages (use word boundary for "tea" so "Steam Rice" never matches!)
            if (old is "cat-beverages" or "cat-hot-beverages" ||
                Has("water") || Has("cold drink") || Has("soda") || Has("lassi") || HasWord("chai") || HasWord("tea") || Has("coffee") || Has("juice") || Has("energy drink"))
            {
                var sub = (Has("lassi") || HasWord("chai") || HasWord("tea") || Has("coffee")) ? "Tea & Lassi" : "Cold Drinks";
                return ("cat-beverages", sub);
            }
            // Salad
            if (old == "cat-salad" || Has("salad")) return ("cat-salad", "Salad");
            // Thali
            if (old is "cat-thali-veg" or "cat-thali-nonveg" or "cat-thali" && Has("thali") || Has("thali"))
                return ("cat-thali", m.Diet == "veg" ? "Veg Thali" : "Non-Veg Thali");
            // Rice & Biryani
            if (old is "cat-biryani" or "cat-rice" || Has("rice") || Has("briyani") || Has("biryani") || Has("pulao"))
            {
                if (Has("briyani") || Has("biryani")) return ("cat-rice", "Biryani");
                if (Has("fry rice") || Has("fried rice")) return ("cat-rice", "Fried Rice");
                return ("cat-rice", "Rice");
            }
            // Breads
            if (old is "cat-roti" or "cat-naan" or "cat-paratha" or "cat-breads" || Has("roti") || Has("naan") || Has("paratha") || Has("kulcha"))
            {
                if (Has("naan")) return ("cat-breads", "Naan");
                if (Has("paratha") || Has("kulcha")) return ("cat-breads", "Paratha");
                return ("cat-breads", "Roti");
            }
            // Mutton
            if (old == "cat-mutton" || Has("mutton")) return ("cat-mutton", "Mutton");
            // Chicken
            if (Has("chicken") || Has("murg") || Has("leg patiala") || Has("malai tikka") || old == "cat-chicken")
            {
                if (Has("roll")) return ("cat-chicken", "Rolls");
                if (Has("chowmin") || Has("noodle")) return ("cat-chicken", "Chowmin");
                if (Has("chilli") || Has("munchurian") || Has("manchurian")) return ("cat-chicken", "Chinese");
                if (Has("tanduri") || Has("tikka") || Has("kabab") || Has("patiala")) return ("cat-chicken", "Kebabs");
                if (Has("pakora") || Has("lolipop") || Has("lollipop")) return ("cat-chicken", "Snacks");
                return ("cat-chicken", "Curries");
            }
            // Mushroom (keep Paneer Mushroom Masala under Mushroom just like preview)
            if (Has("mushroom") || Has("babycorn") || Has("baby corn") || old == "cat-mushroom")
            {
                if (Has("chilli") || Has("munchurian") || Has("manchurian")) return ("cat-mushroom", "Chinese");
                return ("cat-mushroom", "Curries");
            }
            // Dal & Sabji (keep Paneer/Egg Dal Tadka under Dal & Sabji just like preview)
            if (Has("dal") || old == "cat-dal") return ("cat-dal-sabji", "Dal");
            if (Has("sabji") || Has("mix. veg") || Has("mix veg") || Has("bhujiya") || old == "cat-sabji") return ("cat-dal-sabji", "Sabji");
            // Paneer
            if (Has("paneer") || old == "cat-paneer")
            {
                if (Has("roll")) return ("cat-paneer", "Rolls");
                if (Has("chowmin") || Has("noodle")) return ("cat-paneer", "Chowmin");
                if (Has("chilli") || Has("munchurian") || Has("manchurian")) return ("cat-paneer", "Chinese");
                if (Has("tikka") || Has("kabab")) return ("cat-paneer", "Kebabs");
                if (Has("pakora")) return ("cat-paneer", "Snacks");
                return ("cat-paneer", "Curries");
            }
            // Egg
            if (Has("egg") || Has("omelette") || old == "cat-eggs" || old == "cat-egg")
            {
                if (Has("roll")) return ("cat-egg", "Rolls");
                if (Has("chowmin") || Has("noodle")) return ("cat-egg", "Chowmin");
                if (Has("curry") || Has("do pyaja")) return ("cat-egg", "Curries");
                return ("cat-egg", "Egg");
            }
            // Snacks & Chinese (Veg)
            if (Has("pakora") || Has("lolipop") || Has("lollipop")) return ("cat-snacks-chinese", "Snacks");
            if (Has("chowmin") || Has("noodle")) return ("cat-snacks-chinese", "Chowmin");
            if (Has("munchurian") || Has("manchurian") || Has("chilli")) return ("cat-snacks-chinese", "Chinese");
            if (genericCatIds.Contains(old)) return (old, m.SubCategory);
            return ("cat-snacks-chinese", "Snacks");
        }

        // Known legacy IDs to replace cleanly with the 12 generic categories
        var legacyCatIds = new HashSet<string>(StringComparer.OrdinalIgnoreCase)
        {
            "cat-thali-veg","cat-thali-nonveg","cat-combo","cat-kebabs","cat-snacks","cat-salad",
            "cat-roll","cat-chowmin","cat-munchurian","cat-chilli","cat-paneer","cat-chicken",
            "cat-mutton","cat-mushroom","cat-eggs","cat-dal","cat-sabji","cat-biryani","cat-rice",
            "cat-roti","cat-naan","cat-paratha","cat-beverages","cat-hot-beverages"
        };

        var customCatIds = new HashSet<string>(
            db.Categories.Where(c => !legacyCatIds.Contains(c.Id) && !genericCatIds.Contains(c.Id)).Select(c => c.Id),
            StringComparer.OrdinalIgnoreCase);

        foreach (var m in db.MenuItems)
        {
            if (legacyCatIds.Contains(m.CategoryId) || string.IsNullOrWhiteSpace(m.CategoryId) || (!genericCatIds.Contains(m.CategoryId) && !customCatIds.Contains(m.CategoryId)))
            {
                var (newCat, subCat) = ClassifyGeneric(m);
                m.CategoryId = newCat;
                if (string.IsNullOrWhiteSpace(m.SubCategory)) m.SubCategory = subCat;
            }
            else if (genericCatIds.Contains(m.CategoryId) && string.IsNullOrWhiteSpace(m.SubCategory))
            {
                var (_, subCat) = ClassifyGeneric(m);
                m.SubCategory = subCat;
            }
        }

        // Keep the 12 generic categories + ALL user-created custom categories (including newly created empty ones)
        var customCats = db.Categories
            .Where(c => !legacyCatIds.Contains(c.Id) && !genericCatIds.Contains(c.Id))
            .ToList();
        int nextOrd = genericCats.Count + 1;
        foreach (var cc in customCats) cc.SortOrder = nextOrd++;
        db.Categories = genericCats.Concat(customCats).OrderBy(c => c.SortOrder).ToList();
    }

    public static List<DiningSpace> DefaultSpaces(decimal cabinRate) => new()
    {
        new() { Id = "C1", Code = "C1", Name = "Cabin 1", Type = "cabin", Capacity = 6, CabinCharge = cabinRate, Description = $"Private Dining Cabin (₹{cabinRate:0}/hr)", SortOrder = 1 },
        new() { Id = "C2", Code = "C2", Name = "Cabin 2", Type = "cabin", Capacity = 6, CabinCharge = cabinRate, Description = $"Private Dining Cabin (₹{cabinRate:0}/hr)", SortOrder = 2 },
        new() { Id = "T1", Code = "T1", Name = "Table 1", Type = "table", Capacity = 4, CabinCharge = 0m, Description = "Shared Indoor Table (Up to 4)", SortOrder = 3 },
        new() { Id = "T2", Code = "T2", Name = "Table 2", Type = "table", Capacity = 4, CabinCharge = 0m, Description = "Shared Indoor Table (Up to 4)", SortOrder = 4 },
        new() { Id = "T3", Code = "T3", Name = "Table 3", Type = "table", Capacity = 4, CabinCharge = 0m, Description = "Shared Indoor Table (Up to 4)", SortOrder = 5 },
        new() { Id = "T4", Code = "T4", Name = "Table 4", Type = "table", Capacity = 4, CabinCharge = 0m, Description = "Shared Indoor Table (Up to 4)", SortOrder = 6 },
        new() { Id = "O1", Code = "O1", Name = "Outdoor 1", Type = "outdoor", Capacity = 4, CabinCharge = 0m, Description = "Outdoor Open Table (Up to 4)", SortOrder = 7 },
        new() { Id = "O2", Code = "O2", Name = "Outdoor 2", Type = "outdoor", Capacity = 4, CabinCharge = 0m, Description = "Outdoor Open Table (Up to 4)", SortOrder = 8 },
        new() { Id = "O3", Code = "O3", Name = "Outdoor 3", Type = "outdoor", Capacity = 4, CabinCharge = 0m, Description = "Outdoor Open Table (Up to 4)", SortOrder = 9 },
        new() { Id = "O4", Code = "O4", Name = "Outdoor 4", Type = "outdoor", Capacity = 4, CabinCharge = 0m, Description = "Outdoor Open Table (Up to 4)", SortOrder = 10 },
        new() { Id = "O5", Code = "O5", Name = "Outdoor 5", Type = "outdoor", Capacity = 4, CabinCharge = 0m, Description = "Outdoor Open Table (Up to 4)", SortOrder = 11 },
        new() { Id = "PARCEL", Code = "P1", Name = "Takeaway / Parcel", Type = "parcel", Capacity = 0, CabinCharge = 0m, Description = "Counter Parcel Pickup", SortOrder = 12 }
    };

    // ==================== ANDROID COMPATIBLE JSON SERIALIZER / PARSER ====================
    private static string SerializeForAndroidSync(RestaurantDb db, bool indented = false, bool includeCatalog = true)
    {
        var root = new JsonObject
        {
            ["nextBillNumber"] = db.NextBillNumber,
            ["nextOrderToken"] = db.NextOrderToken,
            ["nextKotNumber"] = db.NextKotNumber,
            ["lastResetDate"] = db.LastResetDate,
            ["catalogUpdatedAt"] = db.CatalogUpdatedAt,
            ["upiUpdatedAt"] = db.UpiUpdatedAt,
            ["settings"] = new JsonObject
            {
                ["name"] = db.Settings.Name,
                ["hindiName"] = db.Settings.HindiName,
                ["tagline"] = db.Settings.Tagline,
                ["address"] = db.Settings.Address,
                ["plusCode"] = db.Settings.PlusCode,
                ["phone"] = db.Settings.Phone,
                ["fssai"] = db.Settings.Fssai,
                ["gstin"] = db.Settings.Gstin,
                ["gstEnabledByDefault"] = db.Settings.GstEnabledByDefault,
                ["cgstPercent"] = (double)db.Settings.CgstPercent,
                ["sgstPercent"] = (double)db.Settings.SgstPercent,
                ["autoRoundOff"] = db.Settings.AutoRoundOff,
                ["upiId"] = db.Settings.UpiId,
                ["upiPayeeName"] = db.Settings.UpiPayeeName,
                ["receiptFooter"] = db.Settings.ReceiptFooter,
                ["receiptSubFooter"] = db.Settings.ReceiptSubFooter,
                ["printerMac"] = "",
                ["printerName"] = db.Settings.Printer.PrinterName,
                ["networkHost"] = db.Settings.Printer.NetworkHost,
                ["networkPort"] = db.Settings.Printer.NetworkPort,
                ["lineWidth"] = db.Settings.Printer.LineWidth,
                ["feedLinesAfter"] = db.Settings.Printer.FeedLinesAfter,
                ["autoCut"] = db.Settings.Printer.AutoCut,
                ["autoPrintOnSettle"] = db.Settings.Printer.AutoPrintBillOnSettle,
                ["cabinHourlyRate"] = (double)db.Settings.CabinHourlyRate,
                ["ecosystemMode"] = db.Settings.Ecosystem.Mode,
                ["paymentEnabled"] = db.Settings.PaymentGateway.Enabled,
                ["paymentProvider"] = db.Settings.PaymentGateway.Provider,
                ["otpEnabled"] = db.Settings.Otp.Enabled,
                ["syncHostEnabled"] = false,
                ["syncPort"] = db.Settings.SyncPort,
                ["syncIntervalSeconds"] = Math.Clamp(db.Settings.SyncIntervalSeconds, 5, 300),
                ["syncRemoteUrl"] = "",
                ["syncAutoEnabled"] = false
            }
        };

        var cbObj = new JsonObject();
        foreach (var kv in db.CounterBalances)
        {
            cbObj[kv.Key] = new JsonObject
            {
                ["dateIso"] = kv.Value.DateIso,
                ["closingBalance"] = (double)kv.Value.ClosingBalance,
                ["note"] = kv.Value.Note,
                ["staffName"] = kv.Value.StaffName,
                ["deviceName"] = kv.Value.DeviceName,
                ["updatedAtMs"] = kv.Value.UpdatedAtMs
            };
        }
        root["counterBalances"] = cbObj;

        var tmObj = new JsonObject();
        foreach (var kv in db.TableModes) tmObj[kv.Key] = kv.Value;
        root["tableModes"] = tmObj;

        var tmTsObj = new JsonObject();
        foreach (var kv in db.TableModeUpdatedAt) tmTsObj[kv.Key] = kv.Value;
        root["tableModeUpdatedAt"] = tmTsObj;

        if (includeCatalog)
        {
            var spacesArr = new JsonArray();
            foreach (var sp in db.Spaces.OrderBy(s => s.SortOrder))
            {
                spacesArr.Add(new JsonObject
                {
                    ["id"] = sp.Id,
                    ["code"] = sp.Code,
                    ["name"] = sp.Name,
                    ["type"] = sp.Type,
                    ["capacity"] = sp.Capacity,
                    ["description"] = sp.Description,
                    ["cabinCharge"] = (double)sp.CabinCharge,
                    ["sortOrder"] = sp.SortOrder
                });
            }
            root["spaces"] = spacesArr;

            var catsArr = new JsonArray();
            foreach (var c in db.Categories)
                catsArr.Add(new JsonObject { ["id"] = c.Id, ["name"] = c.Name, ["group"] = c.Group, ["sortOrder"] = c.SortOrder });
            root["categories"] = catsArr;

            var menuArr = new JsonArray();
            foreach (var m in db.MenuItems)
            {
                var va = new JsonArray();
                foreach (var v in m.Variants)
                    va.Add(new JsonObject { ["id"] = v.Id, ["label"] = v.Label, ["price"] = (double)v.Price });
                menuArr.Add(new JsonObject
                {
                    ["id"] = m.Id,
                    ["categoryId"] = m.CategoryId,
                    ["subCategory"] = m.SubCategory,
                    ["name"] = m.Name,
                    ["translatedName"] = m.TranslatedName,
                    ["description"] = m.Description,
                    ["diet"] = m.Diet,
                    ["available"] = m.Available,
                    ["sortOrder"] = m.SortOrder,
                    ["variants"] = va
                });
            }
            root["menuItems"] = menuArr;
        }

        static JsonObject LineJson(OrderLineItem l) => new()
        {
            ["lineId"] = l.LineId,
            ["menuItemId"] = l.MenuItemId,
            ["name"] = l.Name,
            ["variantLabel"] = l.VariantLabel,
            ["diet"] = l.Diet,
            ["unitPrice"] = (double)l.UnitPrice,
            ["quantity"] = l.Quantity,
            ["note"] = l.Note,
            ["sentToKitchenQty"] = l.SentToKitchenQty
        };

        var qrArr = new JsonArray();
        foreach (var q in db.PendingQrOrders.OrderByDescending(x => x.CreatedAtMs).Take(60))
        {
            var qi = new JsonArray();
            foreach (var it in q.Items) qi.Add(LineJson(it));
            qrArr.Add(new JsonObject
            {
                ["id"] = q.Id,
                ["spaceId"] = q.SpaceId,
                ["spaceName"] = q.SpaceName,
                ["customerName"] = q.CustomerName,
                ["customerPhone"] = q.CustomerPhone,
                ["note"] = q.Note,
                ["items"] = qi,
                ["estimatedTotal"] = (double)q.EstimatedTotal,
                ["status"] = q.Status,
                ["paymentProvider"] = q.PaymentProvider,
                ["paymentStatus"] = q.PaymentStatus,
                ["paymentOrderId"] = q.PaymentOrderId,
                ["paymentId"] = q.PaymentId,
                ["otpVerified"] = q.OtpVerified,
                ["handledBy"] = q.HandledBy,
                ["clientIp"] = q.ClientIp,
                ["createdAtMs"] = q.CreatedAtMs,
                ["updatedAtMs"] = q.UpdatedAtMs
            });
        }
        root["pendingQrOrders"] = qrArr;

        var ordArr = new JsonArray();
        foreach (var o in db.ActiveOrders)
        {
            var linked = new JsonArray();
            foreach (var sid in o.LinkedSpaceIds) linked.Add(sid);
            var items = new JsonArray();
            foreach (var it in o.Items) items.Add(LineJson(it));
            ordArr.Add(new JsonObject
            {
                ["id"] = o.Id,
                ["tokenNumber"] = o.TokenNumber,
                ["spaceId"] = o.SpaceId,
                ["spaceName"] = o.SpaceName,
                ["orderType"] = o.OrderType,
                ["seatSlot"] = o.SeatSlot,
                ["seatLabel"] = o.SeatLabel,
                ["linkedSpaceIds"] = linked,
                ["status"] = o.Status,
                ["paymentStatus"] = o.PaymentStatus,
                ["customerName"] = o.CustomerName,
                ["customerPhone"] = o.CustomerPhone,
                ["guests"] = o.Guests,
                ["discountValue"] = (double)o.DiscountValue,
                ["discountType"] = o.DiscountType,
                ["applyGst"] = o.ApplyGst,
                ["notes"] = o.Notes,
                ["staffName"] = o.StaffName,
                ["deviceName"] = o.DeviceName,
                ["createdAtMs"] = o.CreatedAtMs,
                ["updatedAtMs"] = o.UpdatedAtMs,
                ["items"] = items
            });
        }
        root["activeOrders"] = ordArr;

        var billsArr = new JsonArray();
        foreach (var b in db.Bills)
        {
            var items = new JsonArray();
            foreach (var it in b.Items) items.Add(LineJson(it));
            billsArr.Add(new JsonObject
            {
                ["id"] = b.Id,
                ["billNumber"] = b.BillNumber,
                ["invoiceNo"] = b.InvoiceNo,
                ["tokenNumber"] = b.TokenNumber,
                ["spaceId"] = b.SpaceId,
                ["spaceName"] = b.SpaceName,
                ["spaceType"] = b.SpaceType,
                ["orderType"] = b.OrderType,
                ["customerName"] = b.CustomerName,
                ["customerPhone"] = b.CustomerPhone,
                ["guests"] = b.Guests,
                ["subtotal"] = (double)b.Subtotal,
                ["discountAmount"] = (double)b.DiscountAmount,
                ["discountType"] = b.DiscountType,
                ["discountValue"] = (double)b.DiscountValue,
                ["gstApplied"] = b.GstApplied,
                ["cgstPercent"] = (double)b.CgstPercent,
                ["sgstPercent"] = (double)b.SgstPercent,
                ["cgstAmount"] = (double)b.CgstAmount,
                ["sgstAmount"] = (double)b.SgstAmount,
                ["roundOff"] = (double)b.RoundOff,
                ["grandTotal"] = (double)b.GrandTotal,
                ["paymentMode"] = b.PaymentMode,
                ["cashPaid"] = (double)b.CashPaid,
                ["upiPaid"] = (double)b.UpiPaid,
                ["cardPaid"] = (double)b.CardPaid,
                ["cashTendered"] = (double)b.CashTendered,
                ["changeReturned"] = (double)b.ChangeReturned,
                ["staffName"] = b.StaffName,
                ["deviceName"] = b.DeviceName,
                ["status"] = b.Status,
                ["cancelReason"] = b.CancelReason,
                ["tokenStatus"] = b.TokenStatus,
                ["tokenStatusUpdatedAtMs"] = b.TokenStatusUpdatedAtMs,
                ["settledAtMs"] = b.SettledAtMs,
                ["items"] = items
            });
        }
        root["bills"] = billsArr;

        var bkArr = new JsonArray();
        foreach (var bk in db.Bookings)
        {
            bkArr.Add(new JsonObject
            {
                ["id"] = bk.Id,
                ["spaceId"] = bk.SpaceId,
                ["spaceName"] = bk.SpaceName,
                ["customerName"] = bk.CustomerName,
                ["customerPhone"] = bk.CustomerPhone,
                ["date"] = bk.Date,
                ["timeSlot"] = bk.TimeSlot,
                ["durationMinutes"] = bk.DurationMinutes,
                ["hourlyRate"] = (double)bk.HourlyRate,
                ["bookingFee"] = (double)bk.BookingFee,
                ["guests"] = bk.Guests,
                ["occasion"] = bk.Occasion,
                ["staffName"] = bk.StaffName,
                ["status"] = bk.Status,
                ["createdAtMs"] = bk.CreatedAtMs
            });
        }
        root["bookings"] = bkArr;

        var exArr = new JsonArray();
        foreach (var ex in db.Expenses)
        {
            exArr.Add(new JsonObject
            {
                ["id"] = ex.Id,
                ["dateIso"] = ex.DateIso,
                ["category"] = ex.Category,
                ["title"] = ex.Title,
                ["amount"] = (double)ex.Amount,
                ["paymentMode"] = ex.PaymentMode,
                ["note"] = ex.Note,
                ["staffName"] = ex.StaffName,
                ["deviceName"] = ex.DeviceName,
                ["createdAtMs"] = ex.CreatedAtMs
            });
        }
        root["expenses"] = exArr;

        var stArr = new JsonArray();
        foreach (var st in db.Staff)
        {
            stArr.Add(new JsonObject
            {
                ["id"] = st.Id,
                ["name"] = st.Name,
                ["role"] = st.Role,
                ["monthlySalary"] = (double)st.MonthlySalary,
                ["phone"] = st.Phone,
                ["email"] = st.Email,
                ["active"] = st.Active,
                ["createdAtMs"] = st.CreatedAtMs
            });
        }
        root["staff"] = stArr;

        var attObj = new JsonObject();
        foreach (var kv in db.Attendance) attObj[kv.Key] = kv.Value;
        root["attendance"] = attObj;

        var attTsObj = new JsonObject();
        foreach (var kv in db.AttendanceUpdatedAt) attTsObj[kv.Key] = kv.Value;
        root["attendanceUpdatedAt"] = attTsObj;

        var advArr = new JsonArray();
        foreach (var ad in db.StaffAdvances)
        {
            advArr.Add(new JsonObject
            {
                ["id"] = ad.Id,
                ["staffId"] = ad.StaffId,
                ["staffName"] = ad.StaffName,
                ["dateIso"] = ad.DateIso,
                ["type"] = ad.Type,
                ["amount"] = (double)ad.Amount,
                ["paymentMode"] = ad.PaymentMode,
                ["note"] = ad.Note,
                ["linkedExpenseId"] = ad.LinkedExpenseId,
                ["recordedBy"] = ad.RecordedBy,
                ["deviceName"] = ad.DeviceName,
                ["createdAtMs"] = ad.CreatedAtMs
            });
        }
        root["staffAdvances"] = advArr;

        var delObj = new JsonObject();
        foreach (var kv in db.DeletedOrderIds) delObj[kv.Key] = kv.Value;
        root["deletedOrderIds"] = delObj;

        var ldArr = new JsonArray();
        foreach (var dv in db.LoggedDevices)
        {
            ldArr.Add(new JsonObject
            {
                ["deviceKey"] = dv.DeviceKey,
                ["deviceName"] = dv.DeviceName,
                ["staffName"] = dv.StaffName,
                ["platform"] = dv.Platform,
                ["appVersion"] = dv.AppVersion,
                ["lastSeenMs"] = dv.LastSeenMs
            });
        }
        root["loggedDevices"] = ldArr;

        return root.ToJsonString(new JsonSerializerOptions { WriteIndented = indented });
    }

    private static string Str(JsonObject o, string key, string fallback = "") =>
        o.TryGetPropertyValue(key, out var n) && n is not null ? n.ToString() : fallback;
    private static int IntVal(JsonObject o, string key, int fallback = 0) =>
        o.TryGetPropertyValue(key, out var n) && n is not null && int.TryParse(n.ToString(), out var v) ? v : fallback;
    private static long LongVal(JsonObject o, string key, long fallback = 0) =>
        o.TryGetPropertyValue(key, out var n) && n is not null && long.TryParse(n.ToString(), out var v) ? v : fallback;
    private static decimal DecVal(JsonObject o, string key, decimal fallback = 0m) =>
        o.TryGetPropertyValue(key, out var n) && n is not null && decimal.TryParse(n.ToString(), System.Globalization.NumberStyles.Any, System.Globalization.CultureInfo.InvariantCulture, out var v) ? v : fallback;
    private static bool BoolVal(JsonObject o, string key, bool fallback = false) =>
        o.TryGetPropertyValue(key, out var n) && n is not null && bool.TryParse(n.ToString(), out var v) ? v : fallback;

    private static long ParseMsOrIso(JsonObject o, string msKey, string isoKey)
    {
        var ms = LongVal(o, msKey, 0);
        if (ms > 0) return ms;
        var iso = Str(o, isoKey);
        if (!string.IsNullOrWhiteSpace(iso) && DateTimeOffset.TryParse(iso, out var dto))
            return dto.ToUnixTimeMilliseconds();
        return DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    }

    private static RestaurantDb ParseAndroidDbObject(JsonObject root)
    {
        var db = new RestaurantDb
        {
            NextBillNumber = IntVal(root, "nextBillNumber", 1001),
            NextOrderToken = IntVal(root, "nextOrderToken", 1),
            NextKotNumber = IntVal(root, "nextKotNumber", 1),
            LastResetDate = Str(root, "lastResetDate", EscPosPrinter.ToIst(DateTime.UtcNow).ToString("yyyy-MM-dd")),
            CatalogUpdatedAt = LongVal(root, "catalogUpdatedAt", 0),
            UpiUpdatedAt = LongVal(root, "upiUpdatedAt", 0)
        };

        if (root.TryGetPropertyValue("settings", out var sNode) && sNode is JsonObject so)
        {
            db.Settings.Name = Str(so, "name", "My Restaurant");
            db.Settings.HindiName = Str(so, "hindiName", "");
            db.Settings.Tagline = Str(so, "tagline", "Fresh Food & Fast Service");
            db.Settings.Address = Str(so, "address", "123 Main Street, Your City");
            db.Settings.PlusCode = Str(so, "plusCode", "");
            db.Settings.Phone = Str(so, "phone", "+91 00000 00000");
            db.Settings.Fssai = Str(so, "fssai", "");
            db.Settings.Gstin = Str(so, "gstin", "");
            db.Settings.GstEnabledByDefault = BoolVal(so, "gstEnabledByDefault", false);
            db.Settings.CgstPercent = DecVal(so, "cgstPercent", 2.5m);
            db.Settings.SgstPercent = DecVal(so, "sgstPercent", 2.5m);
            db.Settings.AutoRoundOff = BoolVal(so, "autoRoundOff", true);
            db.Settings.UpiId = Str(so, "upiId", "");
            db.Settings.UpiPayeeName = Str(so, "upiPayeeName", "My Restaurant");
            db.Settings.ReceiptFooter = Str(so, "receiptFooter", "Thank you for dining at My Restaurant!\nVisit us again");
            db.Settings.ReceiptSubFooter = Str(so, "receiptSubFooter", "");
            db.Settings.CabinHourlyRate = DecVal(so, "cabinHourlyRate", 300m);
            db.Settings.SyncPort = IntVal(so, "syncPort", 8080);
            db.Settings.SyncIntervalSeconds = Math.Clamp(IntVal(so, "syncIntervalSeconds", 15), 5, 300);
            db.Settings.PreferredWifiSsid = Str(so, "preferredWifiSsid", "YourWiFi");
            db.Settings.GuestWifiSsid = Str(so, "guestWifiSsid", "YourGuestWiFi");
            db.Settings.GuestWifiPassword = Str(so, "guestWifiPassword", "");
            db.Settings.QrOrderBaseUrl = Str(so, "qrOrderBaseUrl", "http://192.168.1.100:8080");
            db.Settings.AutoStartMobileTunnel = BoolVal(so, "autoStartMobileTunnel", false);
            db.Settings.AdminPasswordHash = Str(so, "adminPasswordHash", "");

            if (so.TryGetPropertyValue("ecosystem", out var ecoNode) && ecoNode is JsonObject ecoO)
            {
                db.Settings.Ecosystem = new EcosystemSettings
                {
                    Mode = Str(ecoO, "mode", "offline"),
                    PublicDomain = Str(ecoO, "publicDomain", ""),
                    AllowedDomains = Str(ecoO, "allowedDomains", ""),
                    AllowPublicQrOrders = BoolVal(ecoO, "allowPublicQrOrders", false),
                    RequireSyncApiKeyOnline = BoolVal(ecoO, "requireSyncApiKeyOnline", true),
                    SyncApiKey = Str(ecoO, "syncApiKey", "")
                };
            }
            if (so.TryGetPropertyValue("paymentGateway", out var pgNode) && pgNode is JsonObject pgO)
            {
                db.Settings.PaymentGateway = new PaymentGatewaySettings
                {
                    Enabled = BoolVal(pgO, "enabled", false),
                    Provider = Str(pgO, "provider", "none"),
                    Currency = Str(pgO, "currency", "INR"),
                    KeyId = Str(pgO, "keyId", ""),
                    KeySecret = Str(pgO, "keySecret", ""),
                    WebhookSecret = Str(pgO, "webhookSecret", ""),
                    RequirePrepayForQr = BoolVal(pgO, "requirePrepayForQr", false)
                };
            }
            if (so.TryGetPropertyValue("otp", out var otpNode) && otpNode is JsonObject otpO)
            {
                db.Settings.Otp = new OtpSettings
                {
                    Enabled = BoolVal(otpO, "enabled", false),
                    Provider = Str(otpO, "provider", "none"),
                    RequireOtpOnAdminLogin = BoolVal(otpO, "requireOtpOnAdminLogin", false),
                    RequireOtpOnStaffLogin = BoolVal(otpO, "requireOtpOnStaffLogin", false),
                    RequireOtpOnQrOrder = BoolVal(otpO, "requireOtpOnQrOrder", false),
                    RequireOtpOnDomainAccess = BoolVal(otpO, "requireOtpOnDomainAccess", false),
                    FirstMasterLoginCompleted = BoolVal(otpO, "firstMasterLoginCompleted", false),
                    AdminOtpMobile = Str(otpO, "adminOtpMobile", ""),
                    AdminOtpEmail = Str(otpO, "adminOtpEmail", ""),
                    AdminOtpChannel = Str(otpO, "adminOtpChannel", "auto"),
                    ApiKey = Str(otpO, "apiKey", ""),
                    SenderId = Str(otpO, "senderId", ""),
                    WebhookUrl = Str(otpO, "webhookUrl", ""),
                    TotpSecret = Str(otpO, "totpSecret", ""),
                    SmtpHost = Str(otpO, "smtpHost", ""),
                    SmtpPort = IntVal(otpO, "smtpPort", 587),
                    SmtpUser = Str(otpO, "smtpUser", ""),
                    SmtpPassword = Str(otpO, "smtpPassword", ""),
                    SmtpFromEmail = Str(otpO, "smtpFromEmail", ""),
                    SmtpUseSsl = BoolVal(otpO, "smtpUseSsl", true),
                    OtpTtlSeconds = Math.Clamp(IntVal(otpO, "otpTtlSeconds", 300), 60, 900)
                };
            }

            if (so.TryGetPropertyValue("printer", out var pNode) && pNode is JsonObject po)
            {
                db.Settings.Printer = new PrinterSettings
                {
                    Mode = Str(po, "mode", "usb-raw"),
                    PrinterName = Str(po, "printerName", ""),
                    ComPort = Str(po, "comPort", "COM1"),
                    BaudRate = IntVal(po, "baudRate", 9600),
                    NetworkHost = Str(po, "networkHost", ""),
                    NetworkPort = IntVal(po, "networkPort", 9100),
                    LineWidth = IntVal(po, "lineWidth", 32),
                    FeedLinesAfter = IntVal(po, "feedLinesAfter", 4),
                    AutoCut = BoolVal(po, "autoCut", false),
                    OpenCashDrawer = BoolVal(po, "openCashDrawer", false),
                    AutoPrintBillOnSettle = BoolVal(po, "autoPrintBillOnSettle", false),
                    Copies = IntVal(po, "copies", 1)
                };
            }
            else
            {
                db.Settings.Printer.LineWidth = IntVal(so, "lineWidth", 32);
                db.Settings.Printer.FeedLinesAfter = IntVal(so, "feedLinesAfter", 4);
                db.Settings.Printer.AutoCut = BoolVal(so, "autoCut", false);
                db.Settings.Printer.AutoPrintBillOnSettle = BoolVal(so, "autoPrintOnSettle", false);
            }
        }

        if (root.TryGetPropertyValue("counterBalances", out var cbNode) && cbNode is JsonObject cbo)
        {
            foreach (var kv in cbo)
            {
                if (kv.Value is not JsonObject o) continue;
                db.CounterBalances[kv.Key] = new CounterBalanceRecord
                {
                    DateIso = Str(o, "dateIso", kv.Key),
                    ClosingBalance = DecVal(o, "closingBalance", 0m),
                    Note = Str(o, "note", ""),
                    StaffName = Str(o, "staffName", ""),
                    DeviceName = Str(o, "deviceName", ""),
                    UpdatedAtMs = LongVal(o, "updatedAtMs", 0)
                };
            }
        }

        if (root.TryGetPropertyValue("tableModes", out var tmNode) && tmNode is JsonObject tmo)
        {
            foreach (var kv in tmo)
                if (kv.Value is not null) db.TableModes[kv.Key] = kv.Value.ToString();
        }
        if (root.TryGetPropertyValue("tableModeUpdatedAt", out var tmTsNode) && tmTsNode is JsonObject tmtso)
        {
            foreach (var kv in tmtso)
                if (kv.Value is not null && long.TryParse(kv.Value.ToString(), out var ts)) db.TableModeUpdatedAt[kv.Key] = ts;
        }

        if (root.TryGetPropertyValue("spaces", out var spNode) && spNode is JsonArray spa)
        {
            int idx = 0;
            foreach (var n in spa)
            {
                if (n is not JsonObject o) continue;
                db.Spaces.Add(new DiningSpace
                {
                    Id = Str(o, "id"),
                    Code = Str(o, "code"),
                    Name = Str(o, "name"),
                    Type = Str(o, "type", "table"),
                    Capacity = IntVal(o, "capacity", 4),
                    Description = Str(o, "description", ""),
                    CabinCharge = DecVal(o, "cabinCharge", 0m),
                    SortOrder = IntVal(o, "sortOrder", idx++)
                });
            }
        }

        if (root.TryGetPropertyValue("categories", out var cNode) && cNode is JsonArray ca)
        {
            int idx = 0;
            foreach (var n in ca)
            {
                if (n is not JsonObject o) continue;
                db.Categories.Add(new MenuCategory
                {
                    Id = Str(o, "id"),
                    Name = Str(o, "name"),
                    Group = Str(o, "group", "Mains"),
                    SortOrder = IntVal(o, "sortOrder", idx++)
                });
            }
        }

        if (root.TryGetPropertyValue("menuItems", out var mNode) && mNode is JsonArray ma)
        {
            int idx = 0;
            foreach (var n in ma)
            {
                if (n is not JsonObject o) continue;
                var vars = new List<MenuVariant>();
                if (o.TryGetPropertyValue("variants", out var vNode) && vNode is JsonArray va)
                {
                    foreach (var vn in va)
                    {
                        if (vn is not JsonObject vo) continue;
                        vars.Add(new MenuVariant { Id = Str(vo, "id"), Label = Str(vo, "label", "Regular"), Price = DecVal(vo, "price") });
                    }
                }
                db.MenuItems.Add(new MenuItem
                {
                    Id = Str(o, "id"),
                    CategoryId = Str(o, "categoryId"),
                    SubCategory = Str(o, "subCategory", ""),
                    Name = Str(o, "name"),
                    TranslatedName = Str(o, "translatedName", ""),
                    Description = Str(o, "description", ""),
                    Diet = Str(o, "diet", "veg"),
                    Available = BoolVal(o, "available", true),
                    Variants = vars,
                    SortOrder = IntVal(o, "sortOrder", idx++)
                });
            }
        }

        static List<OrderLineItem> ParseLines(JsonObject o)
        {
            var list = new List<OrderLineItem>();
            if (o.TryGetPropertyValue("items", out var ln) && ln is JsonArray la)
            {
                foreach (var x in la)
                {
                    if (x is not JsonObject lo) continue;
                    list.Add(new OrderLineItem
                    {
                        LineId = Str(lo, "lineId", Guid.NewGuid().ToString("N")[..10]),
                        MenuItemId = Str(lo, "menuItemId"),
                        Name = Str(lo, "name"),
                        VariantLabel = Str(lo, "variantLabel", "Regular"),
                        Diet = Str(lo, "diet", "veg"),
                        UnitPrice = DecVal(lo, "unitPrice"),
                        Quantity = IntVal(lo, "quantity", 1),
                        Note = Str(lo, "note", ""),
                        SentToKitchenQty = IntVal(lo, "sentToKitchenQty", 0)
                    });
                }
            }
            return list;
        }

        if (root.TryGetPropertyValue("pendingQrOrders", out var qrNode) && qrNode is JsonArray qra)
        {
            foreach (var n in qra)
            {
                if (n is not JsonObject o) continue;
                db.PendingQrOrders.Add(new PendingQrOrder
                {
                    Id = Str(o, "id", $"qr-{Guid.NewGuid():N}"[..10]),
                    SpaceId = Str(o, "spaceId"),
                    SpaceName = Str(o, "spaceName"),
                    CustomerName = Str(o, "customerName"),
                    CustomerPhone = Str(o, "customerPhone"),
                    Note = Str(o, "note"),
                    Items = ParseLines(o),
                    EstimatedTotal = DecVal(o, "estimatedTotal"),
                    Status = Str(o, "status", "pending"),
                    PaymentProvider = Str(o, "paymentProvider", "none"),
                    PaymentStatus = Str(o, "paymentStatus", "pay_at_counter"),
                    PaymentOrderId = Str(o, "paymentOrderId", ""),
                    PaymentId = Str(o, "paymentId", ""),
                    OtpVerified = BoolVal(o, "otpVerified", false),
                    HandledBy = Str(o, "handledBy"),
                    ClientIp = Str(o, "clientIp"),
                    CreatedAtMs = LongVal(o, "createdAtMs"),
                    UpdatedAtMs = LongVal(o, "updatedAtMs")
                });
            }
        }

        if (root.TryGetPropertyValue("activeOrders", out var oNode) && oNode is JsonArray oa)
        {
            foreach (var n in oa)
            {
                if (n is not JsonObject o) continue;
                var linked = new List<string>();
                if (o.TryGetPropertyValue("linkedSpaceIds", out var lk) && lk is JsonArray lka)
                    foreach (var sid in lka) if (sid is not null) linked.Add(sid.ToString());
                db.ActiveOrders.Add(new OrderRecord
                {
                    Id = Str(o, "id", Guid.NewGuid().ToString("N")[..10]),
                    TokenNumber = IntVal(o, "tokenNumber"),
                    SpaceId = Str(o, "spaceId"),
                    SpaceName = Str(o, "spaceName"),
                    OrderType = Str(o, "orderType", "dine-in"),
                    SeatSlot = IntVal(o, "seatSlot", 0),
                    SeatLabel = Str(o, "seatLabel", ""),
                    LinkedSpaceIds = linked,
                    Status = Str(o, "status", "open"),
                    PaymentStatus = Str(o, "paymentStatus", ""),
                    CustomerName = Str(o, "customerName", ""),
                    CustomerPhone = Str(o, "customerPhone", ""),
                    Guests = IntVal(o, "guests", 2),
                    DiscountValue = DecVal(o, "discountValue"),
                    DiscountType = Str(o, "discountType", "flat"),
                    ApplyGst = BoolVal(o, "applyGst", true),
                    Notes = Str(o, "notes", ""),
                    StaffName = Str(o, "staffName", ""),
                    DeviceName = Str(o, "deviceName", ""),
                    CreatedAtMs = ParseMsOrIso(o, "createdAtMs", "createdAt"),
                    UpdatedAtMs = ParseMsOrIso(o, "updatedAtMs", "updatedAt"),
                    Items = ParseLines(o)
                });
            }
        }

        if (root.TryGetPropertyValue("bills", out var bNode) && bNode is JsonArray ba)
        {
            foreach (var n in ba)
            {
                if (n is not JsonObject o) continue;
                db.Bills.Add(new BillRecord
                {
                    Id = Str(o, "id", Guid.NewGuid().ToString("N")[..10]),
                    BillNumber = IntVal(o, "billNumber"),
                    InvoiceNo = Str(o, "invoiceNo"),
                    TokenNumber = IntVal(o, "tokenNumber"),
                    SpaceId = Str(o, "spaceId"),
                    SpaceName = Str(o, "spaceName"),
                    SpaceType = Str(o, "spaceType", "table"),
                    OrderType = Str(o, "orderType", "dine-in"),
                    CustomerName = Str(o, "customerName", ""),
                    CustomerPhone = Str(o, "customerPhone", ""),
                    Guests = IntVal(o, "guests", 1),
                    Items = ParseLines(o),
                    Subtotal = DecVal(o, "subtotal"),
                    DiscountAmount = DecVal(o, "discountAmount"),
                    DiscountType = Str(o, "discountType", "flat"),
                    DiscountValue = DecVal(o, "discountValue"),
                    GstApplied = BoolVal(o, "gstApplied", true),
                    CgstPercent = DecVal(o, "cgstPercent", 2.5m),
                    SgstPercent = DecVal(o, "sgstPercent", 2.5m),
                    CgstAmount = DecVal(o, "cgstAmount"),
                    SgstAmount = DecVal(o, "sgstAmount"),
                    RoundOff = DecVal(o, "roundOff"),
                    GrandTotal = DecVal(o, "grandTotal"),
                    PaymentMode = Str(o, "paymentMode", "Cash"),
                    CashPaid = DecVal(o, "cashPaid"),
                    UpiPaid = DecVal(o, "upiPaid"),
                    CardPaid = DecVal(o, "cardPaid"),
                    CashTendered = DecVal(o, "cashTendered"),
                    ChangeReturned = DecVal(o, "changeReturned"),
                    StaffName = Str(o, "staffName", ""),
                    DeviceName = Str(o, "deviceName", ""),
                    Status = Str(o, "status", "paid"),
                    CancelReason = Str(o, "cancelReason", ""),
                    TokenStatus = Str(o, "tokenStatus", ""),
                    TokenStatusUpdatedAtMs = LongVal(o, "tokenStatusUpdatedAtMs", 0),
                    SettledAtMs = ParseMsOrIso(o, "settledAtMs", "settledAt")
                });
            }
        }

        if (root.TryGetPropertyValue("bookings", out var bkNode) && bkNode is JsonArray bka)
        {
            foreach (var n in bka)
            {
                if (n is not JsonObject o) continue;
                db.Bookings.Add(new BookingRecord
                {
                    Id = Str(o, "id"),
                    SpaceId = Str(o, "spaceId"),
                    SpaceName = Str(o, "spaceName"),
                    CustomerName = Str(o, "customerName"),
                    CustomerPhone = Str(o, "customerPhone"),
                    Date = Str(o, "date"),
                    TimeSlot = Str(o, "timeSlot"),
                    DurationMinutes = IntVal(o, "durationMinutes", 60),
                    HourlyRate = DecVal(o, "hourlyRate", 300m),
                    BookingFee = DecVal(o, "bookingFee", 300m),
                    Guests = IntVal(o, "guests", 2),
                    Occasion = Str(o, "occasion", ""),
                    StaffName = Str(o, "staffName", ""),
                    Status = Str(o, "status", "confirmed"),
                    CreatedAtMs = ParseMsOrIso(o, "createdAtMs", "createdAt")
                });
            }
        }

        if (root.TryGetPropertyValue("expenses", out var exNode) && exNode is JsonArray exa)
        {
            foreach (var n in exa)
            {
                if (n is not JsonObject o) continue;
                var ms = ParseMsOrIso(o, "createdAtMs", "createdAt");
                db.Expenses.Add(new ExpenseRecord
                {
                    Id = Str(o, "id", Guid.NewGuid().ToString("N")[..10]),
                    DateIso = Str(o, "dateIso", EscPosPrinter.ToIst(DateTimeOffset.FromUnixTimeMilliseconds(ms).UtcDateTime).ToString("yyyy-MM-dd")),
                    Category = Str(o, "category", "Other"),
                    Title = Str(o, "title", "Expense"),
                    Amount = DecVal(o, "amount"),
                    PaymentMode = Str(o, "paymentMode", "Cash"),
                    Note = Str(o, "note", ""),
                    StaffName = Str(o, "staffName", ""),
                    DeviceName = Str(o, "deviceName", ""),
                    CreatedAtMs = ms
                });
            }
        }

        if (root.TryGetPropertyValue("staff", out var stNode) && stNode is JsonArray sta)
        {
            foreach (var n in sta)
            {
                if (n is not JsonObject o) continue;
                db.Staff.Add(new StaffMember
                {
                    Id = Str(o, "id", $"st-{Guid.NewGuid():N}"[..10]),
                    Name = Str(o, "name"),
                    Role = Str(o, "role", "Staff"),
                    MonthlySalary = DecVal(o, "monthlySalary"),
                    Phone = Str(o, "phone", ""),
                    Email = Str(o, "email", ""),
                    Active = BoolVal(o, "active", true),
                    CreatedAtMs = ParseMsOrIso(o, "createdAtMs", "createdAt")
                });
            }
        }

        if (root.TryGetPropertyValue("attendance", out var attNode) && attNode is JsonObject atto)
        {
            foreach (var kv in atto)
                if (kv.Value is not null) db.Attendance[kv.Key] = kv.Value.ToString();
        }
        if (root.TryGetPropertyValue("attendanceUpdatedAt", out var attTsNode) && attTsNode is JsonObject atttso)
        {
            foreach (var kv in atttso)
                if (kv.Value is not null && long.TryParse(kv.Value.ToString(), out var ts)) db.AttendanceUpdatedAt[kv.Key] = ts;
        }

        if (root.TryGetPropertyValue("staffAdvances", out var advNode) && advNode is JsonArray adva)
        {
            foreach (var n in adva)
            {
                if (n is not JsonObject o) continue;
                var ms = ParseMsOrIso(o, "createdAtMs", "createdAt");
                db.StaffAdvances.Add(new StaffAdvanceRecord
                {
                    Id = Str(o, "id", $"sa-{Guid.NewGuid():N}"[..10]),
                    StaffId = Str(o, "staffId"),
                    StaffName = Str(o, "staffName"),
                    DateIso = Str(o, "dateIso", EscPosPrinter.ToIst(DateTimeOffset.FromUnixTimeMilliseconds(ms).UtcDateTime).ToString("yyyy-MM-dd")),
                    Type = Str(o, "type", "Advance"),
                    Amount = DecVal(o, "amount"),
                    PaymentMode = Str(o, "paymentMode", "Cash"),
                    Note = Str(o, "note", ""),
                    LinkedExpenseId = Str(o, "linkedExpenseId", ""),
                    RecordedBy = Str(o, "recordedBy", ""),
                    DeviceName = Str(o, "deviceName", ""),
                    CreatedAtMs = ms
                });
            }
        }

        if (root.TryGetPropertyValue("deletedOrderIds", out var delNode) && delNode is JsonObject delo)
        {
            foreach (var kv in delo)
            {
                if (kv.Value is not null && long.TryParse(kv.Value.ToString(), out var ts))
                    db.DeletedOrderIds[kv.Key] = ts;
            }
        }

        if (root.TryGetPropertyValue("loggedDevices", out var ldNode) && ldNode is JsonArray lda)
        {
            foreach (var n in lda)
            {
                if (n is not JsonObject o) continue;
                var dn = Str(o, "deviceName", "");
                var sn = Str(o, "staffName", "");
                db.LoggedDevices.Add(new LoggedDeviceRecord
                {
                    DeviceKey = Str(o, "deviceKey", $"{dn}|{sn}"),
                    DeviceName = dn,
                    StaffName = sn,
                    Platform = Str(o, "platform", "Android"),
                    AppVersion = Str(o, "appVersion", ""),
                    LastSeenMs = ParseMsOrIso(o, "lastSeenMs", "lastSeen")
                });
            }
        }

        return db;
    }

    private static RestaurantDb BuildFreshDb() => new()
    {
        Settings = new RestaurantSettings(),
        Spaces = DefaultSpaces(300m),
        LastResetDate = EscPosPrinter.ToIst(DateTime.UtcNow).ToString("yyyy-MM-dd")
    };
}
