package com.universalpos.master

data class EcosystemConfig(
    val mode: String = "offline", // "offline" | "online"
    val publicDomain: String = "",
    val allowedDomains: String = "",
    val allowPublicQrOrders: Boolean = false,
    val requireSyncApiKeyOnline: Boolean = true,
    val syncApiKey: String = ""
)

data class PaymentGatewayConfig(
    val enabled: Boolean = false,
    val provider: String = "none", // "none" | "razorpay" | "cashfree" | "phonepe" | "stripe" | "upi"
    val currency: String = "INR",
    val keyId: String = "",
    val keySecret: String = "",
    val webhookSecret: String = "",
    val requirePrepayForQr: Boolean = false
)

data class OtpConfig(
    val enabled: Boolean = false,
    val provider: String = "none", // "none" | "totp" | "smtp" | "msg91" | "twilio" | "fast2sms" | "webhook"
    val requireOtpOnAdminLogin: Boolean = false,
    val requireOtpOnStaffLogin: Boolean = false,
    val requireOtpOnQrOrder: Boolean = false,
    val requireOtpOnDomainAccess: Boolean = false,
    val firstMasterLoginCompleted: Boolean = false,
    val adminOtpMobile: String = "",
    val adminOtpEmail: String = "",
    val adminOtpChannel: String = "auto", // "auto" | "mobile" | "email" | "totp"
    val apiKey: String = "",
    val senderId: String = "",
    val webhookUrl: String = "",
    val totpSecret: String = "",
    val smtpHost: String = "",
    val smtpPort: Int = 587,
    val smtpUser: String = "",
    val smtpPassword: String = "",
    val smtpFromEmail: String = "",
    val otpTtlSeconds: Int = 300
)

data class PrinterConfig(
    val mode: String = "bluetooth", // "bluetooth" | "usb-otg" | "tcp-9100"
    val btMac: String = "",
    val btName: String = "",
    val networkHost: String = "",
    val networkPort: Int = 9100,
    val lineWidth: Int = 32, // 58mm=32, 76mm=40, 80mm=48
    val autoCut: Boolean = false,
    val openCashDrawer: Boolean = false
)

data class MasterConfig(
    val restaurantName: String = "My Restaurant",
    val tagline: String = "Fresh Food & Fast Service",
    val address: String = "123 Main Street, Your City",
    val phone: String = "+91 00000 00000",
    val upiId: String = "",
    val upiPayeeName: String = "My Restaurant",
    val syncPort: Int = 8080,
    val syncIntervalSeconds: Int = 15,
    val ecosystem: EcosystemConfig = EcosystemConfig(),
    val paymentGateway: PaymentGatewayConfig = PaymentGatewayConfig(),
    val otp: OtpConfig = OtpConfig(),
    val printer: PrinterConfig = PrinterConfig()
)

data class ConnectedPhone(
    val deviceKey: String,
    val deviceName: String,
    val remoteIp: String,
    val staffName: String,
    val lastSyncMs: Long,
    val hits: Int
)

data class SimpleMenuItem(
    val id: String,
    val categoryName: String,
    val name: String,
    val price: Double,
    val diet: String = "veg",
    val available: Boolean = true
)

data class SimpleSpace(
    val id: String,
    val name: String,
    val type: String // "cabin" | "table" | "outdoor" | "parcel"
)

data class MasterQrOrder(
    val id: String,
    val spaceId: String,
    val spaceName: String,
    val customerName: String,
    val customerPhone: String,
    val itemsSummary: String,
    val estimatedTotal: Double,
    val paymentStatus: String = "pay_at_counter",
    val paymentProvider: String = "none",
    val otpVerified: Boolean = false,
    val status: String = "pending", // "pending" | "accepted" | "rejected"
    val createdAtMs: Long = System.currentTimeMillis()
)
