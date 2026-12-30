using System.Text.Json.Serialization;

namespace UniversalPos;

public class RestaurantDb
{
    public RestaurantSettings Settings { get; set; } = new();
    public List<DiningSpace> Spaces { get; set; } = new();
    public List<MenuCategory> Categories { get; set; } = new();
    public List<MenuItem> MenuItems { get; set; } = new();
    public List<OrderRecord> ActiveOrders { get; set; } = new();
    public List<BillRecord> Bills { get; set; } = new();
    public List<BookingRecord> Bookings { get; set; } = new();
    public List<ExpenseRecord> Expenses { get; set; } = new();
    public List<StaffMember> Staff { get; set; } = new();
    public Dictionary<string, string> Attendance { get; set; } = new(); // "staffId|yyyy-MM-dd" -> "P"|"H"|"A"|"L"|""
    public Dictionary<string, long> AttendanceUpdatedAt { get; set; } = new(); // LWW timestamp per key (supports blank clears!)
    public List<StaffAdvanceRecord> StaffAdvances { get; set; } = new();
    public Dictionary<string, long> DeletedOrderIds { get; set; } = new(); // tombstones prevent cleared/cancelled orders from reappearing on sync
    public List<LoggedDeviceRecord> LoggedDevices { get; set; } = new();
    public Dictionary<string, string> TableModes { get; set; } = new();
    public Dictionary<string, long> TableModeUpdatedAt { get; set; } = new();
    public Dictionary<string, CounterBalanceRecord> CounterBalances { get; set; } = new();
    public List<PendingQrOrder> PendingQrOrders { get; set; } = new();
    public List<InventoryItem> Inventory { get; set; } = new();
    public List<RecipeLine> Recipes { get; set; } = new();
    public List<AuditLogEntry> AuditLogs { get; set; } = new();
    public List<BranchSummarySnapshot> BranchSummaries { get; set; } = new();
    public long CatalogUpdatedAt { get; set; } = 0;
    public long WebMenuUpdatedAt { get; set; } = 0;
    public long UpiUpdatedAt { get; set; } = 0;
    public int NextBillNumber { get; set; } = 1001;
    public int NextOrderToken { get; set; } = 1;
    public int NextKotNumber { get; set; } = 1;
    public string LastResetDate { get; set; } = "";
}

public class RestaurantSettings
{
    public string Name { get; set; } = "My Restaurant";
    public string HindiName { get; set; } = "";
    public string Tagline { get; set; } = "Fresh Food & Fast Service";
    public string Address { get; set; } = "123 Main Street, Your City";
    public string PlusCode { get; set; } = "";
    public string Phone { get; set; } = "+91 00000 00000";
    public string Gstin { get; set; } = "";
    public string Fssai { get; set; } = "";
    public bool GstEnabledByDefault { get; set; } = false;
    public decimal CgstPercent { get; set; } = 2.5m;
    public decimal SgstPercent { get; set; } = 2.5m;
    public bool AutoRoundOff { get; set; } = true;
    public string UpiId { get; set; } = "";
    public string UpiPayeeName { get; set; } = "My Restaurant";
    public decimal CabinHourlyRate { get; set; } = 300m;
    public PrinterSettings Printer { get; set; } = new();
    public string ReceiptFooter { get; set; } = "Thank you for dining at My Restaurant!\nVisit us again";
    public string ReceiptSubFooter { get; set; } = "";
    public string CurrencySymbol { get; set; } = "₹";
    public int SyncPort { get; set; } = 8080;
    public int SyncIntervalSeconds { get; set; } = 15;
    public string PreferredWifiSsid { get; set; } = "YourWiFi";
    public string GuestWifiSsid { get; set; } = "YourGuestWiFi";
    public string GuestWifiPassword { get; set; } = "";
    public string QrOrderBaseUrl { get; set; } = "http://192.168.1.100:8080";
    public bool AutoStartMobileTunnel { get; set; } = false;
    public string MasterDeviceName { get; set; } = $"PC Master ({Environment.MachineName})";
    public string AdminPasswordHash { get; set; } = "";
    public EcosystemSettings Ecosystem { get; set; } = new();
    public PaymentGatewaySettings PaymentGateway { get; set; } = new();
    public OtpSettings Otp { get; set; } = new();
    public BranchSettings Branch { get; set; } = new();
    public string Language { get; set; } = "en"; // "en" | "hi" | "bilingual"
    public bool DailyEmailEnabled { get; set; } = false;
    public string DailyEmailRecipient { get; set; } = "";
    public int DailyEmailHourIst { get; set; } = 22;
    public string BackupEncryptionPassphrase { get; set; } = "";
}

public class BranchSettings
{
    public string BranchId { get; set; } = "main";
    public string BranchName { get; set; } = "Main Branch";
    public bool IsCentralHub { get; set; } = false;
    public string CentralHubUrl { get; set; } = "";
    public string HubApiKey { get; set; } = "";
}

public class BranchSummarySnapshot
{
    public string BranchId { get; set; } = "";
    public string BranchName { get; set; } = "";
    public string DateIso { get; set; } = "";
    public decimal Sales { get; set; }
    public decimal Cash { get; set; }
    public decimal Upi { get; set; }
    public decimal Card { get; set; }
    public decimal Expenses { get; set; }
    public decimal NetProfit { get; set; }
    public int BillCount { get; set; }
    public int CancelledCount { get; set; }
    public long ReportedAtMs { get; set; }
}

public class InventoryItem
{
    public string Id { get; set; } = "";
    public string Name { get; set; } = "";
    public string Unit { get; set; } = "kg"; // kg | g | L | ml | pcs
    public decimal StockQty { get; set; }
    public decimal LowThreshold { get; set; }
    public decimal CostPerUnit { get; set; }
    public long UpdatedAtMs { get; set; }
}

public class RecipeLine
{
    public string MenuItemId { get; set; } = "";
    public string InventoryItemId { get; set; } = "";
    public decimal QtyPerUnit { get; set; }
}

public class AuditLogEntry
{
    public long Seq { get; set; }
    public long TimestampMs { get; set; }
    public string Action { get; set; } = "";
    public string Actor { get; set; } = "";
    public string Device { get; set; } = "";
    public string TargetId { get; set; } = "";
    public string Summary { get; set; } = "";
    public string BeforeVal { get; set; } = "";
    public string AfterVal { get; set; } = "";
    public string PrevHash { get; set; } = "";
    public string EntryHash { get; set; } = "";
}

public class EcosystemSettings
{
    // "offline" (local Wi-Fi only — default) | "online" (Cloudflare/custom domain, API keys, OTP, online payment)
    public string Mode { get; set; } = "offline";
    public string PublicDomain { get; set; } = "";
    public string AllowedDomains { get; set; } = ""; // comma-separated hostnames
    public bool AllowPublicQrOrders { get; set; } = false;
    public bool RequireSyncApiKeyOnline { get; set; } = true;
    public string SyncApiKey { get; set; } = "";
}

public class PaymentGatewaySettings
{
    public bool Enabled { get; set; } = false;
    // "none" | "razorpay" | "cashfree" | "phonepe" | "stripe" | "upi"
    public string Provider { get; set; } = "none";
    public string Currency { get; set; } = "INR";
    public string KeyId { get; set; } = "";
    public string KeySecret { get; set; } = "";
    public string WebhookSecret { get; set; } = "";
    public bool RequirePrepayForQr { get; set; } = false;
}

public class OtpSettings
{
    public bool Enabled { get; set; } = false;
    // "none" | "totp" | "msg91" | "twilio" | "fast2sms" | "smtp" | "webhook"
    public string Provider { get; set; } = "none";
    public bool RequireOtpOnAdminLogin { get; set; } = false;
    public bool RequireOtpOnStaffLogin { get; set; } = false;
    public bool RequireOtpOnQrOrder { get; set; } = false;
    public bool RequireOtpOnDomainAccess { get; set; } = false;
    public bool FirstMasterLoginCompleted { get; set; } = false;
    public string AdminOtpMobile { get; set; } = "";
    public string AdminOtpEmail { get; set; } = "";
    public string AdminOtpChannel { get; set; } = "auto"; // "auto" | "mobile" | "email" | "totp"
    public string ApiKey { get; set; } = "";
    public string SenderId { get; set; } = "";
    public string WebhookUrl { get; set; } = "";
    public string TotpSecret { get; set; } = "";
    public string SmtpHost { get; set; } = "";
    public int SmtpPort { get; set; } = 587;
    public string SmtpUser { get; set; } = "";
    public string SmtpPassword { get; set; } = "";
    public string SmtpFromEmail { get; set; } = "";
    public bool SmtpUseSsl { get; set; } = true;
    public int OtpTtlSeconds { get; set; } = 300;
    public List<string> RecoveryCodeHashes { get; set; } = new(); // single-use salted SHA-256 hashes
}

public class PrinterSettings
{
    // Mode: "usb-raw" | "serial-com" | "tcp-9100" | "browser"
    public string Mode { get; set; } = "usb-raw";
    public string PrinterName { get; set; } = "";
    public string ComPort { get; set; } = "COM1";
    public int BaudRate { get; set; } = 9600;
    public string NetworkHost { get; set; } = "";
    public int NetworkPort { get; set; } = 9100;
    public int LineWidth { get; set; } = 32; // 58mm=32, 76mm=40, 80mm=48
    public int FeedLinesAfter { get; set; } = 4;
    public bool AutoCut { get; set; } = false;
    public bool OpenCashDrawer { get; set; } = false;
    public bool AutoPrintBillOnSettle { get; set; } = false;
    public int Copies { get; set; } = 1;
}

public class DiningSpace
{
    public string Id { get; set; } = "";
    public string Code { get; set; } = "";
    public string Name { get; set; } = "";
    public string Type { get; set; } = "table"; // "cabin" | "table" | "outdoor" | "parcel"
    public int Capacity { get; set; } = 4;
    public string Description { get; set; } = "";
    public decimal CabinCharge { get; set; } = 0m;
    public int SortOrder { get; set; } = 0;

    [JsonIgnore]
    public bool IsGroupableTable => Type == "table";
}

public class MenuCategory
{
    public string Id { get; set; } = "";
    public string Name { get; set; } = "";
    public string Group { get; set; } = "Mains";
    public int SortOrder { get; set; } = 0;
}

public class MenuVariant
{
    public string Id { get; set; } = "";
    public string Label { get; set; } = "Regular";
    public decimal Price { get; set; }
}

public class MenuItem
{
    public string Id { get; set; } = "";
    public string CategoryId { get; set; } = "";
    public string SubCategory { get; set; } = "";
    public string Name { get; set; } = "";
    public string TranslatedName { get; set; } = "";
    public string Description { get; set; } = "";
    public string Diet { get; set; } = "veg";
    public bool Available { get; set; } = true;
    public List<MenuVariant> Variants { get; set; } = new();
    public int SortOrder { get; set; } = 0;
}

public class OrderLineItem
{
    public string LineId { get; set; } = Guid.NewGuid().ToString("N")[..10];
    public string MenuItemId { get; set; } = "";
    public string Name { get; set; } = "";
    public string VariantLabel { get; set; } = "Regular";
    public string Diet { get; set; } = "veg";
    public decimal UnitPrice { get; set; }
    public int Quantity { get; set; } = 1;
    public string Note { get; set; } = "";
    public int SentToKitchenQty { get; set; } = 0;
}

public class OrderRecord
{
    public string Id { get; set; } = Guid.NewGuid().ToString("N")[..10];
    public int TokenNumber { get; set; }
    public string SpaceId { get; set; } = "";
    public string SpaceName { get; set; } = "";
    public string OrderType { get; set; } = "dine-in"; // "dine-in" | "parcel" | "token"
    public int SeatSlot { get; set; } = 0; // 1..4 for Indoor & Outdoor tables
    public string SeatLabel { get; set; } = "";
    public List<string> LinkedSpaceIds { get; set; } = new();
    public string Status { get; set; } = "open"; // "open" | "billed" | "running"
    public string KitchenStatus { get; set; } = "preparing"; // "preparing" | "ready" | "served"
    public string PaymentStatus { get; set; } = ""; // "" | "paid" | "cod" (for parcel orders)
    public decimal TipAmount { get; set; } = 0m;
    public string CustomerName { get; set; } = "";
    public string CustomerPhone { get; set; } = "";
    public int Guests { get; set; } = 2;
    public decimal DiscountValue { get; set; } = 0m;
    public string DiscountType { get; set; } = "flat"; // "flat" | "percent"
    public bool ApplyGst { get; set; } = true;
    public string Notes { get; set; } = "";
    public string StaffName { get; set; } = "";
    public string DeviceName { get; set; } = "";
    public long CreatedAtMs { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    public long UpdatedAtMs { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    public List<OrderLineItem> Items { get; set; } = new();
}

public class BillRecord
{
    public string Id { get; set; } = Guid.NewGuid().ToString("N")[..10];
    public int BillNumber { get; set; }
    public string InvoiceNo { get; set; } = "";
    public int TokenNumber { get; set; }
    public string SpaceId { get; set; } = "";
    public string SpaceName { get; set; } = "";
    public string SpaceType { get; set; } = "table";
    public string OrderType { get; set; } = "dine-in";
    public string CustomerName { get; set; } = "";
    public string CustomerPhone { get; set; } = "";
    public int Guests { get; set; } = 1;
    public List<OrderLineItem> Items { get; set; } = new();
    public decimal Subtotal { get; set; }
    public decimal DiscountAmount { get; set; }
    public string DiscountType { get; set; } = "flat";
    public decimal DiscountValue { get; set; }
    public bool GstApplied { get; set; } = true;
    public decimal CgstPercent { get; set; } = 2.5m;
    public decimal SgstPercent { get; set; } = 2.5m;
    public decimal CgstAmount { get; set; }
    public decimal SgstAmount { get; set; }
    public decimal RoundOff { get; set; }
    public decimal TipAmount { get; set; } = 0m;
    public decimal GrandTotal { get; set; }
    public string PaymentMode { get; set; } = "Cash"; // Cash | UPI | Card | Split
    public decimal CashPaid { get; set; }
    public decimal UpiPaid { get; set; }
    public decimal CardPaid { get; set; }
    public decimal CashTendered { get; set; }
    public decimal ChangeReturned { get; set; }
    public string StaffName { get; set; } = "";
    public string DeviceName { get; set; } = "";
    public string Status { get; set; } = "paid"; // paid | cancelled
    public string CancelReason { get; set; } = "";
    public string TokenStatus { get; set; } = ""; // "" | "running" | "delivered" (for prepaid tokens)
    public long TokenStatusUpdatedAtMs { get; set; } = 0;
    public long SettledAtMs { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
}

public class BookingRecord
{
    public string Id { get; set; } = "";
    public string SpaceId { get; set; } = "";
    public string SpaceName { get; set; } = "";
    public string CustomerName { get; set; } = "";
    public string CustomerPhone { get; set; } = "";
    public string Date { get; set; } = "";
    public string TimeSlot { get; set; } = "";
    public int DurationMinutes { get; set; } = 60;
    public decimal HourlyRate { get; set; } = 300m;
    public decimal BookingFee { get; set; } = 300m;
    public int Guests { get; set; } = 2;
    public string Occasion { get; set; } = "";
    public string StaffName { get; set; } = "";
    public string Status { get; set; } = "confirmed"; // confirmed | seated | completed | cancelled
    public long CreatedAtMs { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
}

public class ExpenseRecord
{
    public string Id { get; set; } = "";
    public string DateIso { get; set; } = "";
    public string Category { get; set; } = "Other";
    public string Title { get; set; } = "";
    public decimal Amount { get; set; }
    public string PaymentMode { get; set; } = "Cash"; // Cash | UPI | Card
    public string Note { get; set; } = "";
    public string StaffName { get; set; } = "";
    public string DeviceName { get; set; } = "";
    public long CreatedAtMs { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
}

public class StaffMember
{
    public string Id { get; set; } = "";
    public string Name { get; set; } = "";
    public string Role { get; set; } = "Staff";
    public decimal MonthlySalary { get; set; } = 0m;
    public string Phone { get; set; } = "";
    public string Email { get; set; } = "";
    public bool Active { get; set; } = true;
    public long CreatedAtMs { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
}

public class StaffAdvanceRecord
{
    public string Id { get; set; } = "";
    public string StaffId { get; set; } = "";
    public string StaffName { get; set; } = "";
    public string DateIso { get; set; } = "";
    public string Type { get; set; } = "Advance"; // "Advance" | "Expense" | "Bonus"
    public decimal Amount { get; set; }
    public string PaymentMode { get; set; } = "Cash"; // Cash | UPI | Card
    public string Note { get; set; } = "";
    public string LinkedExpenseId { get; set; } = "";
    public string RecordedBy { get; set; } = "";
    public string DeviceName { get; set; } = "";
    public long CreatedAtMs { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
}

public class CounterBalanceRecord
{
    public string DateIso { get; set; } = "";
    public decimal ClosingBalance { get; set; } = 0m;
    public string Note { get; set; } = "";
    public string StaffName { get; set; } = "";
    public string DeviceName { get; set; } = "";
    public long UpdatedAtMs { get; set; } = 0;
}

public record CounterBalanceUpsertRequest(string DateIso, decimal ClosingBalance, string? Note, string? StaffName);

public class PendingQrOrder
{
    public string Id { get; set; } = "";
    public string SpaceId { get; set; } = "";
    public string SpaceName { get; set; } = "";
    public string CustomerName { get; set; } = "";
    public string CustomerPhone { get; set; } = "";
    public string Note { get; set; } = "";
    public List<OrderLineItem> Items { get; set; } = new();
    public decimal EstimatedTotal { get; set; } = 0m;
    public string Status { get; set; } = "pending"; // "pending" | "accepted" | "rejected"
    public string PaymentProvider { get; set; } = "none";
    public string PaymentStatus { get; set; } = "pay_at_counter"; // "pay_at_counter" | "pending" | "paid" | "failed"
    public string PaymentOrderId { get; set; } = "";
    public string PaymentId { get; set; } = "";
    public bool OtpVerified { get; set; } = false;
    public string HandledBy { get; set; } = "";
    public string ClientIp { get; set; } = "";
    public long CreatedAtMs { get; set; } = 0;
    public long UpdatedAtMs { get; set; } = 0;
}

public record PublicQrOrderItemRequest(string MenuItemId, string? VariantId, int Quantity, string? Note);
public record PublicQrVerifyRequest(string? CustomerName, string? CustomerPhone);
public record PublicQrOrderRequest(
    string SpaceId,
    string? CustomerName,
    string? CustomerPhone,
    string? Note,
    List<PublicQrOrderItemRequest> Items,
    string? PaymentOrderId = null,
    string? PaymentId = null,
    string? PaymentSignature = null,
    string? PaymentMethod = null
);
public record PublicPaymentOrderRequest(string SpaceId, string? CustomerPhone, List<PublicQrOrderItemRequest> Items);
public record QrOrderActionRequest(string? StaffName, bool? PrintKot);
public record TokenStatusRequest(string Status);

public class LoggedDeviceRecord
{
    public string DeviceKey { get; set; } = "";
    public string DeviceName { get; set; } = "";
    public string StaffName { get; set; } = "";
    public string Platform { get; set; } = "Android"; // "Android" | "PC Master"
    public string AppVersion { get; set; } = "";
    public long LastSeenMs { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
}

public class ConnectedDeviceInfo
{
    public string DeviceKey { get; set; } = "";
    public string DeviceName { get; set; } = "";
    public string RemoteIp { get; set; } = "";
    public List<string> StaffNames { get; set; } = new();
    public long LastSyncMs { get; set; }
    public int SyncCount { get; set; }
    public int BillsFromDevice { get; set; }
    public int OpenOrdersFromDevice { get; set; }
    public int ExpensesFromDevice { get; set; }
}

public class CalculatedTotals
{
    public decimal Subtotal { get; set; }
    public decimal DiscountAmount { get; set; }
    public decimal TaxableAmount { get; set; }
    public decimal CgstAmount { get; set; }
    public decimal SgstAmount { get; set; }
    public decimal RawTotal { get; set; }
    public decimal RoundOff { get; set; }
    public decimal TipAmount { get; set; } = 0m;
    public decimal GrandTotal { get; set; }
}

// API DTOs
public record TableModeRequest(string SpaceId, string Mode);

public record OrderSaveRequest(
    string? OrderId,
    string SpaceId,
    int? SeatSlot,
    string? SeatLabel,
    List<string>? LinkedSpaceIds,
    string? OrderType,
    string? CustomerName,
    string? CustomerPhone,
    int? Guests,
    decimal? DiscountValue,
    string? DiscountType,
    bool? ApplyGst,
    string? Notes,
    string? StaffName,
    List<OrderLineItem> Items,
    string? Status = null,
    string? PaymentStatus = null
);
public record OrderPaymentStatusRequest(string PaymentStatus);

public record SettleOrderRequest(
    string OrderId,
    string PaymentMode,
    decimal? CashTendered,
    decimal? CashPaid,
    decimal? UpiPaid,
    decimal? CardPaid,
    decimal? DiscountValue,
    string? DiscountType,
    bool? ApplyGst,
    string? CustomerName,
    string? CustomerPhone,
    string? StaffName,
    bool PrintReceipt
);

public record TokenIssueRequest(
    List<OrderLineItem> Items,
    string? CustomerPhone,
    string? CustomerName,
    string PaymentMode,
    bool ApplyGst,
    bool PrintToken,
    string? StaffName
);

public record TransferOrderRequest(string OrderId, string TargetSpaceId);
public record CancelBillRequest(string Reason);
public record PrintJobRequest(string Kind, string? Id, bool? DryRun, bool? OnlyNew, string? ModeOverride = null, bool? IncludeQr = false);
public record CustomerInfoRequest(string? CustomerName, string? CustomerPhone);
public record BookingCreateRequest(
    string SpaceId,
    string CustomerName,
    string? CustomerPhone,
    string Date,
    string TimeSlot,
    int DurationMinutes,
    int Guests,
    string? Occasion,
    string? StaffName
);
public record ExpenseCreateRequest(
    string? DateIso,
    string Category,
    string Title,
    decimal Amount,
    string PaymentMode,
    string? Note,
    string? StaffName
);
public record StaffUpsertRequest(
    string Name,
    string? Role,
    decimal MonthlySalary,
    string? Phone,
    bool Active = true,
    string? Email = null
);
public record AttendanceMarkRequest(
    string StaffId,
    string DateIso,
    string Status // "P" | "H" | "A" | "L" | ""
);
public record AttendanceMarkAllRequest(
    string DateIso,
    string Status
);
public record StaffAdvanceCreateRequest(
    string StaffId,
    string? DateIso,
    string Type, // "Advance" | "Expense" | "Bonus"
    decimal Amount,
    string PaymentMode,
    string? Note,
    string? StaffName
);
public record MenuToggleRequest(bool Available);
public record MenuAddRequest(string Name, string CategoryId, string Diet, decimal Price, string? Label, List<MenuVariant>? Variants = null, string? SubCategory = null);
public record MenuUpdateRequest(string Name, string CategoryId, string Diet, string? Description, bool Available, List<MenuVariant> Variants, string? SubCategory = null);
public record CategoryCreateRequest(string Name, string? Group);
public record SpaceUpsertRequest(string? Code, string Name, string Type, int Capacity, decimal CabinCharge, string? Description);
public record BillEditRequest(
    string? SpaceName,
    string? CustomerName,
    string? CustomerPhone,
    string? PaymentMode,
    decimal? CashPaid,
    decimal? UpiPaid,
    decimal? CardPaid,
    decimal? DiscountValue,
    string? DiscountType,
    bool? GstApplied,
    string? StaffName,
    List<OrderLineItem>? Items
);
public record AdminLoginRequest(string? Name, string Password, string? OtpCode = null, string? OtpChannel = null, string? RecoveryCode = null);
public record KitchenStatusRequest(string Status);
public record InventoryUpsertRequest(string Name, string? Unit, decimal StockQty, decimal LowThreshold, decimal CostPerUnit);
public record InventoryAdjustRequest(decimal Delta, string? Reason);
public record RecipeSetRequest(string MenuItemId, List<RecipeLine> Lines);
public record SplitSettleRequest(string OrderId, List<string> LineIds, string PaymentMode, decimal? TipAmount, string? StaffName);
public record EncryptedBackupRequest(string Passphrase);
public record DailyEmailRequest(string? DateIso, bool IncludeEncryptedBackup = false);
public record BranchPushRequest(BranchSummarySnapshot Summary);
public record OtpSendRequest(string? Target = null, string? Purpose = null, string? Channel = null, string? Name = null);
public record OtpVerifyRequest(string Target, string Code, string? Purpose = null, string? Channel = null);
public record PaymentCreateRequest(string OrderId);
public record PaymentVerifyRequest(string OrderId, string ProviderOrderId, string PaymentId, string Signature);
public record UserLoginRequest(string Name, string? Target = null, string? OtpCode = null, string? OtpChannel = null);
public record ChangePasswordRequest(string CurrentPassword, string NewPassword);
public record SettingsUpdateRequest(
    string? Name,
    string? Tagline,
    string? Address,
    string? Phone,
    string? Gstin,
    string? Fssai,
    bool? GstEnabledByDefault,
    decimal? CgstPercent,
    decimal? SgstPercent,
    bool? AutoRoundOff,
    string? UpiId,
    string? UpiPayeeName,
    decimal? CabinHourlyRate,
    string? ReceiptFooter,
    string? ReceiptSubFooter,
    PrinterSettings? Printer,
    string? PreferredWifiSsid = null,
    bool? AutoStartMobileTunnel = null,
    string? PlusCode = null,
    int? SyncIntervalSeconds = null,
    string? GuestWifiSsid = null,
    string? GuestWifiPassword = null,
    string? QrOrderBaseUrl = null,
    EcosystemSettings? Ecosystem = null,
    PaymentGatewaySettings? PaymentGateway = null,
    OtpSettings? Otp = null,
    BranchSettings? Branch = null,
    string? Language = null,
    bool? DailyEmailEnabled = null,
    string? DailyEmailRecipient = null,
    int? DailyEmailHourIst = null,
    string? BackupEncryptionPassphrase = null
);

public static class BillingCalculator
{
    public static CalculatedTotals Compute(
        IEnumerable<OrderLineItem> items,
        decimal discountValue,
        string discountType,
        bool applyGst,
        RestaurantSettings settings)
    {
        var subtotal = Math.Round(items.Sum(i => i.UnitPrice * Math.Max(0, i.Quantity)), 2);
        var dVal = Math.Max(0m, discountValue);
        decimal disc = string.Equals(discountType, "percent", StringComparison.OrdinalIgnoreCase)
            ? Math.Round(subtotal * Math.Min(100m, dVal) / 100m, 2)
            : Math.Min(subtotal, Math.Round(dVal, 2));

        var taxable = Math.Max(0m, subtotal - disc);
        var cgst = applyGst ? Math.Round(taxable * settings.CgstPercent / 100m, 2) : 0m;
        var sgst = applyGst ? Math.Round(taxable * settings.SgstPercent / 100m, 2) : 0m;
        var raw = taxable + cgst + sgst;
        var grand = settings.AutoRoundOff ? Math.Round(raw, 0, MidpointRounding.AwayFromZero) : Math.Round(raw, 2);
        var roundOff = Math.Round(grand - raw, 2);

        return new CalculatedTotals
        {
            Subtotal = subtotal,
            DiscountAmount = disc,
            TaxableAmount = taxable,
            CgstAmount = cgst,
            SgstAmount = sgst,
            RawTotal = raw,
            RoundOff = roundOff,
            GrandTotal = grand
        };
    }
}

public static class AdminAuth
{
    public const string DefaultPassword = "admin123";

    public static string HashPassword(string password)
    {
        var salt = System.Security.Cryptography.RandomNumberGenerator.GetBytes(16);
        var hash = System.Security.Cryptography.Rfc2898DeriveBytes.Pbkdf2(
            password, salt, 100_000, System.Security.Cryptography.HashAlgorithmName.SHA256, 32);
        return $"{Convert.ToHexString(salt)}:{Convert.ToHexString(hash)}";
    }

    public static bool VerifyPassword(string stored, string provided)
    {
        if (string.IsNullOrWhiteSpace(stored) || string.IsNullOrEmpty(provided)) return false;
        var parts = stored.Split(':');
        if (parts.Length != 2) return false;
        try
        {
            var salt = Convert.FromHexString(parts[0]);
            var expected = Convert.FromHexString(parts[1]);
            var actual = System.Security.Cryptography.Rfc2898DeriveBytes.Pbkdf2(
                provided, salt, 100_000, System.Security.Cryptography.HashAlgorithmName.SHA256, 32);
            return System.Security.Cryptography.CryptographicOperations.FixedTimeEquals(expected, actual);
        }
        catch { return false; }
    }
}
