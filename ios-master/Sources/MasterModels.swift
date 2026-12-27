import Foundation

struct EcosystemConfig: Codable {
    var mode: String = "offline" // "offline" | "online"
    var publicDomain: String = ""
    var allowedDomains: String = ""
    var allowPublicQrOrders: Bool = false
    var requireSyncApiKeyOnline: Bool = true
    var syncApiKey: String = ""
}

struct PaymentGatewayConfig: Codable {
    var enabled: Bool = false
    var provider: String = "none" // "none" | "razorpay" | "cashfree" | "phonepe" | "stripe" | "upi"
    var currency: String = "INR"
    var keyId: String = ""
    var keySecret: String = ""
    var webhookSecret: String = ""
    var requirePrepayForQr: Bool = false
}

struct OtpConfig: Codable {
    var enabled: Bool = false
    var provider: String = "none" // "none" | "totp" | "smtp" | "msg91" | "twilio" | "fast2sms" | "webhook"
    var requireOtpOnAdminLogin: Bool = false
    var requireOtpOnStaffLogin: Bool = false
    var requireOtpOnQrOrder: Bool = false
    var requireOtpOnDomainAccess: Bool = false
    var firstMasterLoginCompleted: Bool = false
    var adminOtpMobile: String = ""
    var adminOtpEmail: String = ""
    var adminOtpChannel: String = "auto"
    var apiKey: String = ""
    var senderId: String = ""
    var webhookUrl: String = ""
    var totpSecret: String = ""
    var smtpHost: String = ""
    var smtpPort: Int = 587
    var smtpUser: String = ""
    var smtpPassword: String = ""
    var smtpFromEmail: String = ""
    var otpTtlSeconds: Int = 300
}

struct PrinterConfig: Codable {
    var networkHost: String = ""
    var networkPort: Int = 9100
    var lineWidth: Int = 32 // 58mm=32, 76mm=40, 80mm=48
    var autoCut: Bool = false
    var openCashDrawer: Bool = false
}

struct MasterConfig: Codable {
    var restaurantName: String = "My Restaurant"
    var tagline: String = "Fresh Food & Fast Service"
    var address: String = "123 Main Street, Your City"
    var phone: String = "+91 00000 00000"
    var upiId: String = ""
    var syncPort: Int = 8080
    var ecosystem: EcosystemConfig = EcosystemConfig()
    var paymentGateway: PaymentGatewayConfig = PaymentGatewayConfig()
    var otp: OtpConfig = OtpConfig()
    var printer: PrinterConfig = PrinterConfig()
}

struct ConnectedPhone: Identifiable {
    var id: String { deviceKey }
    var deviceKey: String
    var deviceName: String
    var remoteIp: String
    var staffName: String
    var hits: Int
    var lastSync: Date
}

struct SimpleMenuItem: Identifiable, Codable {
    var id: String
    var categoryName: String
    var name: String
    var price: Double
    var diet: String = "veg"
    var available: Bool = true
}

struct SimpleSpace: Identifiable, Codable {
    var id: String
    var name: String
    var type: String
}

struct MasterQrOrder: Identifiable {
    var id: String
    var spaceId: String
    var spaceName: String
    var customerName: String
    var customerPhone: String
    var itemsSummary: String
    var estimatedTotal: Double
    var paymentStatus: String = "pay_at_counter"
    var otpVerified: Bool = false
    var status: String = "pending"
}
