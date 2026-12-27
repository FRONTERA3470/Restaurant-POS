package com.universalpos.pos

import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToLong

enum class PosTab(val label: String, val inBottomBar: Boolean = false) {
    FLOOR("Floor & Tables", true),
    BILLING("Current Bill", true),
    CABINS("Cabins", false),
    EXPENSES("Expenses", false),
    STAFF("Staff", false),
    LEDGER("Ledger", false),
    SETTINGS("Settings", false)
}

enum class SyncState { IDLE, SYNCING, OK, ERROR }

// Shared open-table seating configurations
enum class TableGroupMode(val id: String, val shortLabel: String, val slots: List<Pair<Int, String>>) {
    GROUP_4("group-4", "1 Group of 4", listOf(1 to "Group (4)")),
    TWO_OF_TWO("2x2", "2 Groups of 2", listOf(1 to "Group A (2)", 2 to "Group B (2)")),
    ONE_PLUS_THREE("1+3", "1 Solo + 3", listOf(1 to "Solo (1)", 2 to "Group (3)")),
    FOUR_SEPARATE("4-sep", "4 Separate", listOf(1 to "Guest 1", 2 to "Guest 2", 3 to "Guest 3", 4 to "Guest 4"));

    companion object {
        fun fromId(id: String?): TableGroupMode = entries.firstOrNull { it.id == id } ?: FOUR_SEPARATE
    }
}

data class RestaurantSettings(
    val name: String = "My Restaurant",
    val hindiName: String = "",
    val tagline: String = "Fresh Food & Fast Service",
    val address: String = "123 Main Street, Your City",
    val plusCode: String = "",
    val phone: String = "+91 00000 00000",
    val fssai: String = "",
    val gstin: String = "",
    val gstEnabledByDefault: Boolean = false,
    val cgstPercent: Double = 2.5,
    val sgstPercent: Double = 2.5,
    val autoRoundOff: Boolean = true,
    val upiId: String = "",
    val upiPayeeName: String = "My Restaurant",
    val receiptFooter: String = "Thank you for dining at My Restaurant!\nVisit us again",
    val receiptSubFooter: String = "",
    val printerMac: String = "",
    val printerName: String = "",
    val printerMode: String = "bluetooth", // "bluetooth" | "tcp-9100"
    val printerNetworkHost: String = "",
    val printerNetworkPort: Int = 9100,
    val lineWidth: Int = 32,
    val feedLinesAfter: Int = 4,
    val autoCut: Boolean = false,
    val autoPrintOnSettle: Boolean = false, // safer default: user can pick Settle & Print or Settle No Print
    val cabinHourlyRate: Double = 300.0,
    // Multi-phone Sync (same Wi-Fi PC Master OR remote HTTPS URL over mobile data)
    val syncHostEnabled: Boolean = false,
    val syncPort: Int = 8080,
    val syncRemoteUrl: String = "http://192.168.1.100:8080",
    val syncCloudflareUrl: String = "",
    val syncPeerUrl: String = "",
    val syncApiKey: String = "",
    val syncAutoEnabled: Boolean = true,
    val syncIntervalSeconds: Int = 15
)

data class DiningSpace(
    val id: String,
    val code: String,
    val name: String,
    val type: String, // "cabin" | "table" | "outdoor" | "parcel"
    val capacity: Int,
    val cabinCharge: Double = 0.0,
    val description: String = ""
) {
    fun isGroupableTable(): Boolean = type == "table" // Indoor Tables 1-4 only; Outdoor 1-5 are direct single-bill tables!
}

data class MenuCategory(
    val id: String,
    val name: String,
    val group: String = "Mains",
    val sortOrder: Int = 0
)

data class MenuVariant(
    val id: String,
    val label: String,
    val price: Double
)

data class MenuItem(
    val id: String,
    val categoryId: String,
    val name: String,
    val description: String = "",
    val diet: String = "veg",
    val available: Boolean = true,
    val variants: List<MenuVariant> = emptyList(),
    val subCategory: String = ""
)

data class OrderLineItem(
    val lineId: String,
    val menuItemId: String,
    val name: String,
    val variantLabel: String,
    val diet: String,
    val unitPrice: Double,
    val quantity: Int,
    val note: String = "",
    val sentToKitchenQty: Int = 0
)

data class OrderRecord(
    val id: String,
    val tokenNumber: Int,
    val spaceId: String,
    val spaceName: String,
    val orderType: String, // "dine-in" | "parcel" | "token"
    val seatSlot: Int = 0, // 1..4 for shared open tables
    val seatLabel: String = "", // e.g. "Solo (1)", "Group A (2)", "Group (4)"
    val linkedSpaceIds: List<String> = emptyList(), // for Big Group spanning 2+ tables!
    val status: String = "open", // "open" | "billed" | "running"
    val paymentStatus: String = "", // "" | "paid" | "cod" (for parcel orders)
    val customerName: String = "",
    val customerPhone: String = "",
    val guests: Int = 2,
    val discountValue: Double = 0.0,
    val discountType: String = "flat",
    val applyGst: Boolean = true,
    val notes: String = "",
    val staffName: String = "",
    val deviceName: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val items: List<OrderLineItem> = emptyList()
)

data class BillRecord(
    val id: String,
    val billNumber: Int,
    val invoiceNo: String,
    val tokenNumber: Int,
    val spaceId: String,
    val spaceName: String,
    val spaceType: String,
    val orderType: String,
    val customerName: String,
    val customerPhone: String,
    val guests: Int,
    val items: List<OrderLineItem>,
    val subtotal: Double,
    val discountAmount: Double,
    val discountType: String,
    val discountValue: Double,
    val gstApplied: Boolean,
    val cgstPercent: Double,
    val sgstPercent: Double,
    val cgstAmount: Double,
    val sgstAmount: Double,
    val roundOff: Double,
    val grandTotal: Double,
    val paymentMode: String,
    val cashPaid: Double,
    val upiPaid: Double,
    val cardPaid: Double,
    val cashTendered: Double,
    val changeReturned: Double,
    val staffName: String = "",
    val deviceName: String = "",
    val status: String = "paid",
    val cancelReason: String = "",
    val tokenStatus: String = "",
    val tokenStatusUpdatedAtMs: Long = 0L,
    val settledAtMs: Long = System.currentTimeMillis()
)

data class BookingRecord(
    val id: String,
    val spaceId: String,
    val spaceName: String,
    val customerName: String,
    val customerPhone: String,
    val date: String,
    val timeSlot: String,
    val durationMinutes: Int = 60,
    val hourlyRate: Double = 300.0,
    val bookingFee: Double = 300.0,
    val guests: Int = 2,
    val occasion: String = "",
    val staffName: String = "",
    val status: String = "confirmed",
    val createdAtMs: Long = System.currentTimeMillis()
)

data class ExpenseRecord(
    val id: String,
    val dateIso: String,
    val category: String,
    val title: String,
    val amount: Double,
    val paymentMode: String = "Cash", // Cash | UPI | Card
    val note: String = "",
    val staffName: String = "",
    val deviceName: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
)

data class CounterBalanceRecord(
    val dateIso: String,
    val closingBalance: Double,
    val note: String = "",
    val staffName: String = "",
    val deviceName: String = "",
    val updatedAtMs: Long = System.currentTimeMillis()
)

data class PendingQrOrder(
    val id: String,
    val spaceId: String,
    val spaceName: String,
    val customerName: String = "",
    val customerPhone: String = "",
    val note: String = "",
    val items: List<OrderLineItem> = emptyList(),
    val estimatedTotal: Double = 0.0,
    val status: String = "pending", // "pending" | "accepted" | "rejected"
    val handledBy: String = "",
    val clientIp: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis()
)

data class StaffMember(
    val id: String,
    val name: String,
    val role: String = "Staff",
    val monthlySalary: Double = 0.0,
    val phone: String = "",
    val active: Boolean = true,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class StaffAdvanceRecord(
    val id: String,
    val staffId: String,
    val staffName: String,
    val dateIso: String,
    val type: String = "Advance", // "Advance" | "Expense" | "Bonus"
    val amount: Double,
    val paymentMode: String = "Cash",
    val note: String = "",
    val linkedExpenseId: String = "",
    val recordedBy: String = "",
    val deviceName: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
)

data class LoggedDeviceRecord(
    val deviceKey: String,
    val deviceName: String,
    val staffName: String,
    val platform: String = "Android",
    val appVersion: String = "1.5.2",
    val lastSeenMs: Long = System.currentTimeMillis()
)

data class CalculatedTotals(
    val subtotal: Double,
    val discountAmount: Double,
    val taxableAmount: Double,
    val cgstAmount: Double,
    val sgstAmount: Double,
    val rawTotal: Double,
    val roundOff: Double,
    val grandTotal: Double
)

data class DaySummary(
    val date: String,
    val label: String,
    val weekday: String,
    val totalBills: Int,
    val paidCount: Int,
    val cancelledCount: Int,
    val firstBill: String,
    val lastBill: String,
    val cash: Double,
    val upi: Double,
    val card: Double,
    val gst: Double,
    val netTotal: Double
)

data class LedgerRow(
    val bill: BillRecord,
    val dateIso: String,
    val dateDisplay: String,
    val timeDisplay: String,
    val gst: Double,
    val itemsCount: Int,
    val cashAmt: Double,
    val upiAmt: Double,
    val cardAmt: Double,
    val runningTotal: Double
)

data class PairedPrinter(val name: String, val mac: String)

data class ReceiptPreviewData(
    val title: String,
    val previewText: String,
    val rawBytes: ByteArray,
    val jobName: String = "RestaurantPOS-Print",
    val statusMessage: String = ""
)

object BillingCalc {
    private fun round2(v: Double): Double = (v * 100.0).roundToLong() / 100.0

    fun compute(
        items: List<OrderLineItem>,
        discountValue: Double,
        discountType: String,
        applyGst: Boolean,
        settings: RestaurantSettings
    ): CalculatedTotals {
        val subtotal = round2(items.sumOf { it.unitPrice * it.quantity.coerceAtLeast(0) })
        val dVal = discountValue.coerceAtLeast(0.0)
        val disc = if (discountType.equals("percent", true)) {
            round2(subtotal * min(100.0, dVal) / 100.0)
        } else {
            min(subtotal, round2(dVal))
        }
        val taxable = (subtotal - disc).coerceAtLeast(0.0)
        val cgst = if (applyGst) round2(taxable * settings.cgstPercent / 100.0) else 0.0
        val sgst = if (applyGst) round2(taxable * settings.sgstPercent / 100.0) else 0.0
        val raw = taxable + cgst + sgst
        val grand = if (settings.autoRoundOff) kotlin.math.floor(raw + 0.5) else round2(raw)
        val roundOff = round2(grand - raw)
        return CalculatedTotals(subtotal, disc, taxable, cgst, sgst, raw, roundOff, grand)
    }

    private val inrFmt = NumberFormat.getNumberInstance(Locale.Builder().setLanguage("en").setRegion("IN").build()).apply {
        maximumFractionDigits = 2
    }

    fun inr(amount: Double, forceDecimals: Boolean = false): String {
        val formatted = if (forceDecimals) {
            String.format(Locale.US, "%.2f", amount)
        } else if (abs(amount % 1.0) < 0.005) {
            inrFmt.format(amount.roundToLong())
        } else {
            String.format(Locale.US, "%.2f", amount)
        }
        return "₹$formatted"
    }

    fun cleanDigits(s: String): String = s.filter { it.isDigit() }
}

object IstTime {
    private val tz: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")
    private val locale = Locale.ENGLISH

    private fun fmt(pattern: String): SimpleDateFormat =
        SimpleDateFormat(pattern, locale).apply { timeZone = tz }

    fun todayIso(): String = fmt("yyyy-MM-dd").format(Date())
    fun dateIso(ms: Long): String = fmt("yyyy-MM-dd").format(Date(ms))
    fun dateShort(ms: Long): String = fmt("dd MMM yy").format(Date(ms))
    fun dateSlip(ms: Long): String = fmt("dd-MM-yy").format(Date(ms))
    fun timeShort(ms: Long): String = fmt("hh:mm a").format(Date(ms))
    fun time24(ms: Long): String = fmt("HH:mm").format(Date(ms))

    fun nowMinutes(): Int {
        val cal = Calendar.getInstance(tz)
        return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
    }

    fun currentYm(): String = fmt("yyyy-MM").format(Date())

    fun shiftYm(ym: String, deltaMonths: Int): String {
        val parts = ym.split("-")
        val y = parts.getOrNull(0)?.toIntOrNull() ?: Calendar.getInstance(tz).get(Calendar.YEAR)
        val m = (parts.getOrNull(1)?.toIntOrNull() ?: (Calendar.getInstance(tz).get(Calendar.MONTH) + 1)) - 1
        val cal = Calendar.getInstance(tz).apply {
            set(Calendar.YEAR, y)
            set(Calendar.MONTH, m)
            set(Calendar.DAY_OF_MONTH, 1)
            add(Calendar.MONTH, deltaMonths)
        }
        return fmt("yyyy-MM").format(cal.time)
    }

    fun ymLabel(ym: String): String {
        val parts = ym.split("-")
        val y = parts.getOrNull(0)?.toIntOrNull() ?: return ym
        val m = (parts.getOrNull(1)?.toIntOrNull() ?: 1) - 1
        val cal = Calendar.getInstance(tz).apply {
            set(Calendar.YEAR, y)
            set(Calendar.MONTH, m)
            set(Calendar.DAY_OF_MONTH, 1)
        }
        return fmt("MMMM yyyy").format(cal.time)
    }

    /** Returns every day in the exact calendar month (e.g. Jan=31, Feb=28/29, Apr=30). */
    fun daysInMonthIso(ym: String): List<Triple<String, String, String>> {
        val parts = ym.split("-")
        val y = parts.getOrNull(0)?.toIntOrNull() ?: Calendar.getInstance(tz).get(Calendar.YEAR)
        val m = (parts.getOrNull(1)?.toIntOrNull() ?: (Calendar.getInstance(tz).get(Calendar.MONTH) + 1)) - 1
        val today = todayIso()
        val cal = Calendar.getInstance(tz).apply {
            set(Calendar.YEAR, y)
            set(Calendar.MONTH, m)
            set(Calendar.DAY_OF_MONTH, 1)
        }
        val maxDays = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        val out = mutableListOf<Triple<String, String, String>>()
        for (d in 1..maxDays) {
            cal.set(Calendar.DAY_OF_MONTH, d)
            val iso = fmt("yyyy-MM-dd").format(cal.time)
            val label = if (iso == today) "Today" else fmt("dd MMM").format(cal.time)
            val wd = fmt("EEE").format(cal.time)
            out.add(Triple(iso, label, wd))
        }
        return out
    }

    fun lastDaysIso(days: Int): List<Triple<String, String, String>> {
        val cal = Calendar.getInstance(tz)
        val out = mutableListOf<Triple<String, String, String>>()
        for (i in 0 until days) {
            val iso = fmt("yyyy-MM-dd").format(cal.time)
            val label = when (i) {
                0 -> "Today"
                1 -> "Yesterday"
                else -> fmt("dd MMM").format(cal.time)
            }
            val wd = fmt("EEE").format(cal.time)
            out.add(Triple(iso, label, wd))
            cal.add(Calendar.DAY_OF_YEAR, -1)
        }
        return out
    }

    fun elapsed(ms: Long): String {
        val mins = ((System.currentTimeMillis() - ms) / 60000L).coerceAtLeast(0L)
        return when {
            mins < 1 -> "Just now"
            mins < 60 -> "${mins}m"
            else -> "${mins / 60}h ${mins % 60}m"
        }
    }

    fun slotToMinutes(slot: String): Int {
        val parts = slot.split(":")
        if (parts.size != 2) return -1
        val h = parts[0].toIntOrNull() ?: return -1
        val m = parts[1].toIntOrNull() ?: return -1
        return h * 60 + m
    }

    fun minutesToSlot(total: Int): String {
        val h = ((total / 60) % 24)
        val m = total % 60
        return String.format(Locale.US, "%02d:%02d", h, m)
    }

    fun fmtSlot12(slot: String): String {
        val mins = slotToMinutes(slot)
        if (mins < 0) return slot
        val h24 = (mins / 60) % 24
        val m = mins % 60
        val ap = if (h24 >= 12) "PM" else "AM"
        val h12 = ((h24 + 11) % 12) + 1
        return String.format(Locale.US, "%d:%02d %s", h12, m, ap)
    }

    fun allHalfHourSlots(): List<String> {
        val list = mutableListOf<String>()
        var m = 10 * 60 + 30
        while (m <= 23 * 60) {
            list.add(minutesToSlot(m))
            m += 30
        }
        return list
    }
}
