package com.universalpos.pos

import android.net.Uri
import java.util.Locale
import kotlin.math.abs

/**
 * Universal ESC/POS 58mm (32-col) / 76mm (40-col) / 80mm (48-col) thermal formatter.
 * - QR printing removed (on-screen QR stays available inside the app!).
 * - Explicit normal-height resets (ESC ! 0x00, GS ! 0x00) prevent vertical stretching on MT580P!
 * - Minimal KOT: strictly Order #, Table/Area, items ordered, and time.
 * - Prepaid Token: restaurant name, Token # (PREPAID), dishes, time, and phone/name.
 */
object EscPosFormatter {

    fun buildUpiUri(settings: RestaurantSettings, amount: Double, refNote: String): String? {
        val upiId = settings.upiId.trim()
        if (upiId.isEmpty() || !upiId.contains("@") || amount <= 0.0) return null
        val payee = sanitize(settings.upiPayeeName.ifBlank { settings.name }).ifBlank { "My Restaurant" }
        val note = sanitize(refNote).take(40)
        val amtStr = String.format(Locale.US, "%.2f", amount)
        return "upi://pay?pa=$upiId&pn=${Uri.encode(payee)}&am=$amtStr&cu=INR&tn=${Uri.encode(note)}"
    }

    fun buildWhatsAppBillUrl(
        bill: BillRecord,
        settings: RestaurantSettings,
        phoneOverride: String = ""
    ): String {
        val raw = phoneOverride.ifBlank { bill.customerPhone }
        val digits = raw.filter { it.isDigit() }
        val waNum = when {
            digits.length == 10 -> "91$digits"
            digits.length >= 11 -> digits
            else -> ""
        }
        val lines = buildList {
            add("*${settings.name.uppercase(Locale.US)}*")
            if (settings.address.isNotBlank()) add(settings.address)
            if (settings.phone.isNotBlank()) add("Ph: ${settings.phone}")
            add("--------------------------")
            add("Bill: ${bill.invoiceNo}  |  Area: ${bill.spaceName}")
            if (bill.customerName.isNotBlank()) add("Guest: ${bill.customerName}")
            add("Date: ${IstTime.dateSlip(bill.settledAtMs)} ${IstTime.timeShort(bill.settledAtMs)}")
            add("--------------------------")
            for (i in bill.items) {
                val v = if (i.variantLabel.isNotBlank() && i.variantLabel != "Regular") " (${i.variantLabel})" else ""
                add("${i.quantity}x ${i.name}$v = Rs.${f2(i.unitPrice * i.quantity)}")
            }
            add("--------------------------")
            if (bill.discountAmount > 0.0) add("Discount: -Rs.${f2(bill.discountAmount)}")
            if (bill.gstApplied && (bill.cgstAmount + bill.sgstAmount) > 0.0) {
                add("GST: Rs.${f2(bill.cgstAmount + bill.sgstAmount)}")
            }
            add("*TOTAL: Rs.${f2(bill.grandTotal)}*")
            add("Payment: ${bill.paymentMode} (${if (bill.status == "cancelled") "CANCELLED" else "PAID"})")
            add("--------------------------")
            val footer = settings.receiptFooter.replace('\n', ' ').trim().ifBlank { "Thank you for dining with us!" }
            add(footer)
        }.joinToString("\n")
        val encoded = Uri.encode(lines)
        return if (waNum.isNotEmpty()) "https://wa.me/$waNum?text=$encoded" else "https://wa.me/?text=$encoded"
    }

    fun buildBillSlip(
        bill: BillRecord,
        settings: RestaurantSettings,
        isProforma: Boolean = false,
        includeQr: Boolean = false
    ): ReceiptPreviewData {
        val width = settings.lineWidth.coerceIn(28, 48)
        val b = Builder(width)

        b.init()
        b.alignCenter().bold(true)
        b.line(settings.name.uppercase(Locale.US))
        b.bold(false)
        if (settings.tagline.isNotBlank()) b.line(sanitize(settings.tagline))
        if (settings.address.isNotBlank()) b.line(sanitize(settings.address))
        if (settings.phone.isNotBlank()) b.line("Ph: ${sanitize(settings.phone)}")
        if (bill.gstApplied && settings.gstin.isNotBlank()) b.line("GSTIN: ${sanitize(settings.gstin)}")
        if (settings.fssai.isNotBlank()) b.line("FSSAI: ${sanitize(settings.fssai)}")

        b.rule('=')
        b.bold(true)
        b.line(
            when {
                isProforma -> "*** ESTIMATE BILL ***"
                bill.status == "cancelled" -> "*** CANCELLED BILL ***"
                bill.orderType == "token" -> "*** PREPAID TOKEN BILL ***"
                bill.gstApplied -> "CASH / TAX RECEIPT"
                else -> "CASH / BILL RECEIPT"
            }
        )
        b.bold(false)
        b.rule('-')

        b.alignLeft()
        b.pair("Bill: ${bill.invoiceNo}", "Tkn: #${bill.tokenNumber}")
        b.pair("Date: ${IstTime.dateSlip(bill.settledAtMs)}", IstTime.timeShort(bill.settledAtMs))
        b.pair("Area: ${sanitize(bill.spaceName)}", if (bill.orderType == "parcel") "PARCEL" else if (bill.orderType == "token") "PREPAID" else "")
        if (bill.customerName.isNotBlank() || bill.customerPhone.isNotBlank()) {
            val cust = listOf(bill.customerName, bill.customerPhone).filter { it.isNotBlank() }.joinToString(" ")
            b.line("Guest: ${sanitize(cust)}")
        }
        if (bill.staffName.isNotBlank()) {
            b.line("Billed By: ${sanitize(bill.staffName)}")
        }

        b.rule('-')
        b.bold(true).itemRow("ITEM", "QTY", "AMT").bold(false)
        b.rule('-')

        for (item in bill.items) {
            val title = if (item.variantLabel.isBlank() || item.variantLabel == "Regular") {
                item.name
            } else {
                "${item.name} (${item.variantLabel})"
            }
            val amt = String.format(Locale.US, "%.2f", item.unitPrice * item.quantity)
            b.itemRow(sanitize(title), item.quantity.toString(), amt)
            if (item.quantity > 1) {
                b.line("  @ ${String.format(Locale.US, "%.2f", item.unitPrice)} each")
            }
        }

        b.rule('-')
        if (bill.discountAmount > 0.0) {
            val lbl = if (bill.discountType == "percent") "Discount (${trimNum(bill.discountValue)}%)" else "Discount"
            b.pair(lbl, "-Rs.${f2(bill.discountAmount)}")
        }
        if (bill.gstApplied && (bill.cgstAmount > 0.0 || bill.sgstAmount > 0.0)) {
            b.pair("CGST (${trimNum(bill.cgstPercent)}%)", "Rs.${f2(bill.cgstAmount)}")
            b.pair("SGST (${trimNum(bill.sgstPercent)}%)", "Rs.${f2(bill.sgstAmount)}")
        }
        if (abs(bill.roundOff) >= 0.01) {
            b.pair("Round Off", "${if (bill.roundOff >= 0) "+" else ""}Rs.${f2(bill.roundOff)}")
        }

        b.rule('=')
        b.bold(true)
        b.pair("TOTAL", "Rs.${f2(bill.grandTotal)}")
        b.bold(false)
        b.rule('=')

        if (!isProforma) {
            b.pair("Payment: ${bill.paymentMode}", if (bill.status == "cancelled") "CANCELLED" else "PAID")
            when (bill.paymentMode) {
                "Split" -> {
                    if (bill.cashPaid > 0) b.pair("  Cash", "Rs.${f2(bill.cashPaid)}")
                    if (bill.upiPaid > 0) b.pair("  UPI", "Rs.${f2(bill.upiPaid)}")
                    if (bill.cardPaid > 0) b.pair("  Card", "Rs.${f2(bill.cardPaid)}")
                }
                "Cash" -> if (bill.cashTendered > 0) {
                    b.pair("  Cash Given", "Rs.${f2(bill.cashTendered)}")
                    if (bill.changeReturned > 0) b.pair("  Change", "Rs.${f2(bill.changeReturned)}")
                }
            }
            b.rule('-')
        }

        if (includeQr && bill.grandTotal > 0.0) {
            val upiUri = buildUpiUri(settings, bill.grandTotal, bill.invoiceNo)
            if (!upiUri.isNullOrBlank()) {
                b.rule('-').alignCenter().bold(true)
                b.line("SCAN TO PAY (UPI)")
                b.bold(false)
                b.qrCode(upiUri, "Rs.${f2(bill.grandTotal)}")
                b.line(sanitize(settings.upiId))
            }
        }

        b.alignCenter()
        settings.receiptFooter.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.forEach {
            b.line(sanitize(it))
        }
        if (settings.receiptSubFooter.isNotBlank()) b.line(sanitize(settings.receiptSubFooter))
        if (settings.plusCode.isNotBlank()) b.line("* ${sanitize(settings.plusCode)} *")

        b.feed(settings.feedLinesAfter.coerceIn(2, 10))
        if (settings.autoCut) b.cut()

        val title = if (isProforma) "Estimate Bill" else "Invoice ${bill.invoiceNo}"
        return ReceiptPreviewData(title, b.toPreview(), b.toBytes(), "Bill-${bill.invoiceNo}")
    }

    fun buildProformaFromOrder(
        order: OrderRecord,
        settings: RestaurantSettings,
        includeQr: Boolean = false
    ): ReceiptPreviewData {
        val t = BillingCalc.compute(order.items, order.discountValue, order.discountType, order.applyGst, settings)
        val temp = BillRecord(
            id = order.id, billNumber = order.tokenNumber, invoiceNo = "EST-${order.tokenNumber}",
            tokenNumber = order.tokenNumber, spaceId = order.spaceId, spaceName = order.spaceName,
            spaceType = if (order.orderType == "parcel") "parcel" else "table", orderType = order.orderType,
            customerName = order.customerName, customerPhone = order.customerPhone, guests = order.guests,
            items = order.items, subtotal = t.subtotal, discountAmount = t.discountAmount,
            discountType = order.discountType, discountValue = order.discountValue,
            gstApplied = order.applyGst, cgstPercent = settings.cgstPercent, sgstPercent = settings.sgstPercent,
            cgstAmount = t.cgstAmount, sgstAmount = t.sgstAmount, roundOff = t.roundOff, grandTotal = t.grandTotal,
            paymentMode = "Pending", cashPaid = 0.0, upiPaid = 0.0, cardPaid = 0.0,
            cashTendered = 0.0, changeReturned = 0.0, staffName = order.staffName, deviceName = order.deviceName,
            status = "estimate", settledAtMs = System.currentTimeMillis()
        )
        return buildBillSlip(temp, settings, isProforma = true, includeQr = includeQr)
    }

    /**
     * Prepaid Token with restaurant name header, NO vertical stretch:
     * Restaurant name, Token #, (PREPAID), ordered dishes, time, and phone/name below it.
     */
    fun buildPrepaidTokenSlip(
        tokenNumber: Int,
        items: List<OrderLineItem>,
        customerPhone: String,
        customerName: String,
        orderTimeMs: Long,
        settings: RestaurantSettings
    ): ReceiptPreviewData {
        val width = settings.lineWidth.coerceIn(28, 48)
        val b = Builder(width)

        b.init()
        b.alignCenter().bold(true)
        if (settings.name.isNotBlank()) b.line(sanitize(settings.name).uppercase(Locale.US))
        b.line("TOKEN #$tokenNumber (PREPAID)")
        b.bold(false)
        b.rule('-')
        b.alignLeft()

        for (item in items.filter { it.menuItemId != "cabin-fee" }) {
            val v = if (item.variantLabel.isBlank() || item.variantLabel == "Regular") "" else " [${item.variantLabel}]"
            b.bold(true)
            b.line("${item.quantity}x ${sanitize(item.name)}${sanitize(v)}")
            b.bold(false)
            if (item.note.isNotBlank()) b.line("  * ${sanitize(item.note)}")
        }

        b.rule('-')
        b.alignCenter()
        b.line("Time: ${IstTime.timeShort(orderTimeMs)}")
        val contact = when {
            customerPhone.isNotBlank() && customerName.isNotBlank() -> "$customerPhone | $customerName"
            customerPhone.isNotBlank() -> customerPhone
            customerName.isNotBlank() -> customerName
            else -> ""
        }
        if (contact.isNotBlank()) {
            b.bold(true).line(sanitize(contact)).bold(false)
        }
        b.feed(settings.feedLinesAfter.coerceIn(2, 10))
        if (settings.autoCut) b.cut()

        return ReceiptPreviewData("Prepaid Token #$tokenNumber", b.toPreview(), b.toBytes(), "Token-$tokenNumber")
    }

    /**
     * Minimal KOT — STRICTLY normal 1:1 font height (fixes vertical stretching on MT580P!):
     * Only Order #, Table/Area, Time, and ordered items.
     */
    fun buildKotSlip(order: OrderRecord, items: List<OrderLineItem>, kotNumber: Int, settings: RestaurantSettings): ReceiptPreviewData {
        val width = settings.lineWidth.coerceIn(28, 48)
        val b = Builder(width)
        val now = System.currentTimeMillis()
        b.init()
        b.alignLeft().bold(true)
        b.pair("ORDER #${order.tokenNumber}", IstTime.timeShort(now))
        b.line(sanitize(order.spaceName).uppercase(Locale.US))
        b.bold(false)
        b.rule('-')

        for (item in items) {
            val v = if (item.variantLabel.isBlank() || item.variantLabel == "Regular") "" else " [${item.variantLabel}]"
            b.bold(true).line("${item.quantity}x ${sanitize(item.name)}${sanitize(v)}").bold(false)
            if (item.note.isNotBlank()) b.line("  * ${sanitize(item.note)}")
        }
        b.feed(settings.feedLinesAfter.coerceIn(2, 10))
        if (settings.autoCut) b.cut()

        return ReceiptPreviewData("KOT #${order.tokenNumber}", b.toPreview(), b.toBytes(), "KOT-${order.tokenNumber}")
    }

    fun buildTestSlip(settings: RestaurantSettings): ReceiptPreviewData {
        val width = settings.lineWidth.coerceIn(28, 48)
        val b = Builder(width)
        val now = System.currentTimeMillis()
        b.init().alignCenter().bold(true)
        b.line(settings.name.uppercase(Locale.US))
        b.bold(false)
        b.line("BLUETOOTH TEST SLIP")
        b.rule('=').alignLeft()
        b.pair("Printer", sanitize(settings.printerName.ifBlank { "BT Printer" }))
        b.pair("MAC", settings.printerMac)
        b.pair("Width", "$width chars")
        b.pair("Time", "${IstTime.dateSlip(now)} ${IstTime.timeShort(now)}")
        b.rule('-')
        b.line("01234567890123456789012345678901".take(width))
        b.bold(true).line("Normal height check - Rs.450.00").bold(false)
        b.rule('-').alignCenter()
        b.line("Thermal Printer Ready!")
        b.line("My Restaurant POS v1.2 OK")
        b.feed(settings.feedLinesAfter.coerceIn(2, 10))
        if (settings.autoCut) b.cut()

        return ReceiptPreviewData("Bluetooth Test Slip", b.toPreview(), b.toBytes(), "INV-Test")
    }

    private fun f2(v: Double) = String.format(Locale.US, "%.2f", v)
    private fun trimNum(v: Double) = if (abs(v % 1.0) < 0.001) v.toInt().toString() else String.format(Locale.US, "%.1f", v)

    private fun sanitize(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when {
                ch == '₹' -> sb.append("Rs.")
                ch == '–' || ch == '—' -> sb.append('-')
                ch == '·' || ch == '•' || ch == '★' -> sb.append('*')
                ch == '’' || ch == '‘' -> sb.append('\'')
                ch == '“' || ch == '”' -> sb.append('"')
                ch.code in 32..126 -> sb.append(ch)
                ch == '\t' -> sb.append(' ')
            }
        }
        return sb.toString()
    }

    private class Builder(private val width: Int) {
        private val bytes = ArrayList<Byte>(1024)
        private val preview = StringBuilder()
        private var align = 0

        /**
         * Explicitly resets printer, font A, normal 1x1 scale (GS ! 0x00 & ESC ! 0x00),
         * and normal line spacing (ESC 2) so MT580P never stretches lines vertically!
         */
        fun init() = apply {
            bytes.add(0x1B); bytes.add(0x40)       // ESC @ initialize
            bytes.add(0x1B); bytes.add(0x21); bytes.add(0x00) // ESC ! 0 (normal Font A 1x1)
            bytes.add(0x1D); bytes.add(0x21); bytes.add(0x00) // GS ! 0 (normal width & height)
            bytes.add(0x1B); bytes.add(0x32)       // ESC 2 default line spacing
            bytes.add(0x1B); bytes.add(0x4D); bytes.add(0x00) // ESC M 0 Font A
        }

        fun alignLeft() = apply { align = 0; bytes.add(0x1B); bytes.add(0x61); bytes.add(0x00) }
        fun alignCenter() = apply { align = 1; bytes.add(0x1B); bytes.add(0x61); bytes.add(0x01) }
        fun bold(on: Boolean) = apply { bytes.add(0x1B); bytes.add(0x45); bytes.add(if (on) 1 else 0) }

        fun qrCode(data: String, amountLabel: String) = apply {
            val payload = data.toByteArray(Charsets.UTF_8)
            val storeLen = payload.size + 3
            val pL = (storeLen and 0xFF).toByte()
            val pH = ((storeLen shr 8) and 0xFF).toByte()
            bytes.addAll(listOf<Byte>(0x1D, 0x28, 0x6B, 0x04, 0x00, 0x31, 0x41, 0x32, 0x00))
            bytes.addAll(listOf<Byte>(0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x43, 0x06))
            bytes.addAll(listOf<Byte>(0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x45, 0x31))
            bytes.addAll(listOf<Byte>(0x1D, 0x28, 0x6B, pL, pH, 0x31, 0x50, 0x30))
            bytes.addAll(payload.toList())
            bytes.addAll(listOf<Byte>(0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x51, 0x30))
            bytes.add(0x0A)
            preview.appendLine("       [  UPI QR CODE  ]")
            preview.appendLine("       [  $amountLabel  ]")
        }

        fun rule(ch: Char) = apply {
            val r = ch.toString().repeat(width)
            bytes.addAll(r.toByteArray(Charsets.US_ASCII).toList())
            bytes.add(0x0A)
            preview.appendLine(r)
        }

        fun line(text: String) = apply {
            for (wrapped in wrap(text, width)) {
                bytes.addAll(wrapped.toByteArray(Charsets.US_ASCII).toList())
                bytes.add(0x0A)
                if (align == 1) {
                    val pad = ((width - wrapped.length) / 2).coerceAtLeast(0)
                    preview.appendLine(" ".repeat(pad) + wrapped)
                } else {
                    preview.appendLine(wrapped)
                }
            }
        }

        fun pair(left: String, right: String) = apply {
            val maxL = (width - right.length - 1).coerceAtLeast(4)
            val l = if (left.length > maxL) left.take(maxL) else left
            val sp = (width - l.length - right.length).coerceAtLeast(1)
            val row = l + " ".repeat(sp) + right
            bytes.addAll(row.toByteArray(Charsets.US_ASCII).toList())
            bytes.add(0x0A)
            preview.appendLine(row)
        }

        fun itemRow(item: String, qty: String, amt: String) = apply {
            val qtyW = if (width >= 42) 5 else 4
            val amtW = if (width >= 42) 11 else 9
            val itemW = (width - qtyW - amtW - 2).coerceAtLeast(10)
            val lines = wrap(item, itemW)
            lines.forEachIndexed { idx, s ->
                val row = if (idx == 0) {
                    s.padEnd(itemW) + " " + qty.padStart(qtyW) + " " + amt.padStart(amtW)
                } else s
                bytes.addAll(row.toByteArray(Charsets.US_ASCII).toList())
                bytes.add(0x0A)
                preview.appendLine(row)
            }
        }

        fun feed(count: Int) = apply {
            repeat(count) { bytes.add(0x0A); preview.appendLine() }
        }

        fun cut() = apply { bytes.addAll(listOf<Byte>(0x1D, 0x56, 0x41, 0x03)) }
        fun toBytes(): ByteArray = bytes.toByteArray()
        fun toPreview(): String = preview.toString()

        private fun wrap(text: String, maxWidth: Int): List<String> {
            if (text.isBlank()) return listOf("")
            val out = mutableListOf<String>()
            var cur = ""
            for (raw in text.split(Regex("\\s+")).filter { it.isNotEmpty() }) {
                var w = raw
                while (w.length > maxWidth) {
                    if (cur.isNotEmpty()) { out.add(cur); cur = "" }
                    out.add(w.take(maxWidth))
                    w = w.drop(maxWidth)
                }
                cur = when {
                    cur.isEmpty() -> w
                    cur.length + 1 + w.length <= maxWidth -> "$cur $w"
                    else -> { out.add(cur); w }
                }
            }
            if (cur.isNotEmpty()) out.add(cur)
            return out
        }
    }
}
