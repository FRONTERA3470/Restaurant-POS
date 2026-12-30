package com.universalpos.pos

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

// ==================== CABINS BOOKING SCREEN (₹300/hr, 30-min Slots) ====================
@Composable
fun CabinsScreen(vm: PosViewModel) {
    val db by vm.db.collectAsState()
    val cabins = db.spaces.filter { it.type == "cabin" }
    val allSlots = remember { IstTime.allHalfHourSlots() }

    val dateChoices = remember {
        val tz = TimeZone.getTimeZone("Asia/Kolkata")
        val isoFmt = SimpleDateFormat("yyyy-MM-dd", Locale.ENGLISH).apply { timeZone = tz }
        val lblFmt = SimpleDateFormat("dd MMM", Locale.ENGLISH).apply { timeZone = tz }
        val cal = Calendar.getInstance(tz)
        List(7) { i ->
            val iso = isoFmt.format(cal.time)
            val lbl = if (i == 0) "Today" else if (i == 1) "Tomorrow" else lblFmt.format(cal.time)
            cal.add(Calendar.DAY_OF_YEAR, 1)
            iso to lbl
        }
    }

    var selectedCabin by remember { mutableStateOf("C1") }
    var selectedDate by remember { mutableStateOf(dateChoices.first().first) }
    var durationMin by remember { mutableStateOf(60) }
    var selectedSlot by remember { mutableStateOf("") }
    var guestName by remember { mutableStateOf("") }
    var guestPhone by remember { mutableStateOf("") }
    var guests by remember { mutableStateOf(2) }
    var occasion by remember { mutableStateOf("") }

    val activeBookings = db.bookings.filter {
        it.spaceId == selectedCabin && it.date == selectedDate && it.status in listOf("confirmed", "seated")
    }
    val bookedHalfHours = remember(activeBookings) {
        val set = mutableSetOf<String>()
        activeBookings.forEach { b ->
            val s = IstTime.slotToMinutes(b.timeSlot)
            val e = s + b.durationMinutes
            var t = s
            while (t < e) {
                set.add(IstTime.minutesToSlot(t))
                t += 30
            }
        }
        set
    }
    fun overlaps(startMin: Int): Boolean {
        val endMin = startMin + durationMin
        return activeBookings.any { b ->
            val bs = IstTime.slotToMinutes(b.timeSlot)
            val be = bs + b.durationMinutes
            bs >= 0 && startMin < be && endMin > bs
        }
    }

    val rate = db.settings.cabinHourlyRate
    val fee = kotlin.math.round(rate * (durationMin / 60.0))
    val isToday = selectedDate == IstTime.todayIso()
    val nowMin = IstTime.nowMinutes()

    LazyColumn(
        Modifier.fillMaxSize().background(BmColors.BgDeep),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
                border = BorderStroke(1.dp, BmColors.GoldBorderStrong),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Private Cabin Booking (₹${rate.toInt()}/hr)", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 21.sp)
                    Text("Normal tables (Table 1–4) are free walk-in seating and are not on the booking list.", color = BmColors.TextSecondary, fontSize = 12.sp)

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        cabins.forEach { c ->
                            val sel = selectedCabin == c.id
                            Surface(
                                color = if (sel) BmColors.GoldSoft else BmColors.BgDeep,
                                border = BorderStroke(if (sel) 1.5.dp else 1.dp, if (sel) BmColors.Gold else BmColors.GoldBorder),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.weight(1f).clickable { selectedCabin = c.id; selectedSlot = "" }
                            ) {
                                Column(Modifier.padding(10.dp)) {
                                    Text(c.name, color = BmColors.GoldBright, fontFamily = FontFamily.Serif, fontSize = 18.sp)
                                    Text("₹${rate.toInt()}/hr · Max 6", color = BmColors.TextSecondary, fontSize = 11.sp)
                                }
                            }
                        }
                    }

                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        dateChoices.forEach { (iso, lbl) ->
                            val sel = selectedDate == iso
                            Surface(
                                color = if (sel) BmColors.Gold else BmColors.BgDeep,
                                border = BorderStroke(1.dp, if (sel) BmColors.Gold else BmColors.GoldBorder),
                                shape = RoundedCornerShape(50),
                                modifier = Modifier.clickable { selectedDate = iso; selectedSlot = "" }
                            ) {
                                Text(lbl, color = if (sel) BmColors.TextDark else BmColors.TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                            }
                        }
                    }

                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(30 to "30m", 60 to "1 hr", 90 to "1.5 hrs", 120 to "2 hrs", 180 to "3 hrs", 240 to "4 hrs").forEach { (m, lbl) ->
                            val sel = durationMin == m
                            Surface(
                                color = if (sel) BmColors.Gold else BmColors.BgDeep,
                                border = BorderStroke(1.dp, if (sel) BmColors.Gold else BmColors.GoldBorder),
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier.clickable {
                                    durationMin = m
                                    if (selectedSlot.isNotEmpty() && overlaps(IstTime.slotToMinutes(selectedSlot))) selectedSlot = ""
                                }
                            ) {
                                Text("$lbl · ₹${(rate * m / 60).toInt()}", color = if (sel) BmColors.TextDark else BmColors.TextPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp))
                            }
                        }
                    }

                    Text("Half-Hour Slots (Grey = Booked / Overlap)", color = BmColors.TextSecondary, fontSize = 11.sp)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        allSlots.chunked(3).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                row.forEach { slot ->
                                    val sm = IstTime.slotToMinutes(slot)
                                    val past = isToday && sm <= nowMin
                                    val booked = bookedHalfHours.contains(slot)
                                    val ovl = !booked && !past && overlaps(sm)
                                    val disabled = past || booked || ovl
                                    val sel = selectedSlot == slot && !disabled

                                    Surface(
                                        color = when {
                                            sel -> BmColors.Gold
                                            booked || past -> Color(0xFF232220)
                                            ovl -> Color(0xFF1A1917)
                                            else -> BmColors.BgDeep
                                        },
                                        border = BorderStroke(1.dp, if (sel) BmColors.Gold else if (disabled) Color(0x22FFFFFF) else BmColors.GoldBorder),
                                        shape = RoundedCornerShape(6.dp),
                                        modifier = Modifier.weight(1f).height(44.dp).clickable(enabled = !disabled) { selectedSlot = slot }
                                    ) {
                                        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                            Text(
                                                IstTime.fmtSlot12(slot),
                                                color = if (sel) BmColors.TextDark else if (disabled) Color(0xFF6B6862) else BmColors.TextPrimary,
                                                fontSize = 12.sp, fontWeight = FontWeight.Bold,
                                                textDecoration = if (booked) TextDecoration.LineThrough else TextDecoration.None
                                            )
                                            if (booked || past || ovl) {
                                                Text(
                                                    when { booked -> "BOOKED"; past -> "PASSED"; else -> "OVERLAP" },
                                                    color = Color(0xFF706C65), fontSize = 8.5.sp, fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                    }
                                }
                                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(guestName, { guestName = it }, label = { Text("Guest Name *") }, singleLine = true, modifier = Modifier.weight(1f), colors = bmFieldColors())
                        OutlinedTextField(guestPhone, { guestPhone = it }, label = { Text("Mobile (Opt)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), singleLine = true, modifier = Modifier.weight(1f), colors = bmFieldColors())
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(occasion, { occasion = it }, label = { Text("Occasion") }, singleLine = true, modifier = Modifier.weight(1.3f), colors = bmFieldColors())
                        OutlinedTextField(guests.toString(), { guests = (it.toIntOrNull() ?: 2).coerceIn(1, 6) }, label = { Text("Pax") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.weight(0.5f), colors = bmFieldColors())
                    }

                    Button(
                        onClick = {
                            if (selectedSlot.isEmpty()) { vm.showToast("Pick a free half-hour slot first."); return@Button }
                            val ok = vm.createCabinBooking(selectedCabin, selectedDate, selectedSlot, durationMin, guestName, guestPhone, guests, occasion)
                            if (ok) { selectedSlot = ""; guestName = ""; guestPhone = ""; occasion = "" }
                        },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark)
                    ) { Text("CONFIRM CABIN BOOKING · ${BillingCalc.inr(fee)}", fontWeight = FontWeight.ExtraBold) }
                }
            }
        }

        item {
            Text("ALL CABIN RESERVATIONS (${db.bookings.size})", color = BmColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
        }
        items(db.bookings, key = { it.id }) { b ->
            Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(10.dp)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("${b.spaceName} · ${b.id}", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 17.sp)
                        StatusPill(b.status)
                    }
                    Text("${b.date} · ${IstTime.fmtSlot12(b.timeSlot)} (${b.durationMinutes} min) · ${BillingCalc.inr(b.bookingFee)}", color = BmColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        "${b.customerName} (${b.customerPhone.ifBlank { "—" }}) · ${b.guests} guests" +
                            (if (b.occasion.isNotBlank()) " · ${b.occasion}" else "") +
                            (if (b.staffName.isNotBlank()) " · By ${b.staffName}" else ""),
                        color = BmColors.TextSecondary, fontSize = 11.5.sp
                    )
                    if (b.status == "confirmed") {
                        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { vm.seatBooking(b.id) },
                                colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) { Text("Seat Now (+Fee)", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                            OutlinedButton(
                                onClick = { vm.cancelBooking(b.id) },
                                border = BorderStroke(1.dp, BmColors.Danger.copy(alpha = 0.6f)),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) { Text("Cancel", color = BmColors.Danger, fontSize = 12.sp) }
                        }
                    }
                }
            }
        }
    }
}

// ==================== CALENDAR-MONTH NUMBERWISE BILL LEDGER (WITH STAFF / DEVICE) ====================
@Composable
fun LedgerScreen(vm: PosViewModel) {
    val db by vm.db.collectAsState()
    var scope by remember { mutableStateOf("month") } // "all" | "month" | "date"
    var monthYm by remember { mutableStateOf(IstTime.currentYm()) }
    var selectedDate by remember { mutableStateOf("") }
    var showMonthPicker by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("all") }
    var staffFilter by remember { mutableStateOf("all") }
    var sortAsc by remember { mutableStateOf(true) }
    var cancelTarget by remember { mutableStateOf<BillRecord?>(null) }
    var cancelReason by remember { mutableStateOf("") }

    val monthLabel = remember(monthYm) { IstTime.ymLabel(monthYm) }
    val monthDayCount = remember(monthYm) { IstTime.daysInMonthIso(monthYm).size }
    val last5Days = remember { IstTime.lastDaysIso(5) }
    val staffList = remember(db.bills) {
        db.bills.map { it.staffName }.filter { it.isNotBlank() }.distinct().sorted()
    }
    val allBillsCount = db.bills.size
    val allBillsNet = remember(db.bills) { db.bills.filter { it.status == "paid" }.sumOf { it.grandTotal } }
    val monthBills = remember(db.bills, monthYm) { db.bills.filter { IstTime.dateIso(it.settledAtMs).startsWith("$monthYm-") } }
    val monthBillsNet = remember(monthBills) { monthBills.filter { it.status == "paid" }.sumOf { it.grandTotal } }
    val (_, rows, closingTotal) = remember(db.bills, scope, monthYm, selectedDate, search, mode, staffFilter, sortAsc) {
        vm.buildLedger(
            monthYm = if (scope == "all") "ALL" else monthYm,
            selectedDate = if (scope == "date") selectedDate else "",
            mode = mode,
            staffFilter = staffFilter,
            query = search,
            asc = sortAsc
        )
    }
    val paidRows = rows.filter { it.bill.status == "paid" }
    val cashTotal = paidRows.sumOf { it.cashAmt }
    val upiTotal = paidRows.sumOf { it.upiAmt }

    LazyColumn(
        Modifier.fillMaxSize().background(BmColors.BgDeep),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.GoldBorderStrong), shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Bill Ledger", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 21.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                when (scope) {
                                    "all" -> "All Time · $allBillsCount bills"
                                    "date" -> "$selectedDate · bill #, staff & phone"
                                    else -> "$monthLabel ($monthDayCount days) · bill #, staff & phone"
                                },
                                color = BmColors.TextSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                        }
                        Button(
                            onClick = { vm.shareLedgerCsv(if (scope == "all") IstTime.currentYm() else monthYm, if (scope == "date") selectedDate else "") },
                            colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.height(38.dp)
                        ) { Text("Share CSV", fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                    }

                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        DayChip("ALL", "$allBillsCount bills", BillingCalc.inr(allBillsNet), scope == "all") {
                            scope = "all"
                            selectedDate = ""
                        }
                        DayChip("$monthLabel ▾", "${monthBills.size} bills", BillingCalc.inr(monthBillsNet), scope == "month") {
                            showMonthPicker = true
                        }
                        last5Days.forEach { (iso, lbl, wd) ->
                            val dbills = db.bills.filter { IstTime.dateIso(it.settledAtMs) == iso }
                            val dNet = dbills.filter { it.status == "paid" }.sumOf { it.grandTotal }
                            val sub = if (dbills.isNotEmpty()) "${dbills.size} bills · $wd" else wd
                            DayChip(lbl, sub, BillingCalc.inr(dNet), scope == "date" && selectedDate == iso) {
                                scope = "date"
                                selectedDate = iso
                            }
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MiniKpi("Net Total", BillingCalc.inr(closingTotal), "${paidRows.size} paid", Modifier.weight(1f))
                        MiniKpi("Cash", BillingCalc.inr(cashTotal), "In hand", Modifier.weight(1f))
                        MiniKpi("UPI", BillingCalc.inr(upiTotal), "Online", Modifier.weight(1f))
                    }

                    OutlinedTextField(
                        value = search, onValueChange = { search = it },
                        placeholder = { Text("Search bill #, staff, device, mobile, table…", color = BmColors.TextMuted, fontSize = 12.sp) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(), colors = bmFieldColors()
                    )

                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("all" to "All Modes", "Cash" to "Cash", "UPI" to "UPI", "Card" to "Card", "Split" to "Split").forEach { (k, lbl) ->
                            val sel = mode == k
                            Surface(
                                color = if (sel) BmColors.Gold else BmColors.BgDeep,
                                border = BorderStroke(1.dp, if (sel) BmColors.Gold else BmColors.GoldBorder),
                                shape = RoundedCornerShape(50),
                                modifier = Modifier.clickable { mode = k }
                            ) { Text(lbl, color = if (sel) BmColors.TextDark else BmColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) }
                        }
                        Surface(
                            color = BmColors.BgDeep, border = BorderStroke(1.dp, BmColors.GoldBorderStrong), shape = RoundedCornerShape(50),
                            modifier = Modifier.clickable { sortAsc = !sortAsc }
                        ) { Text(if (sortAsc) "Bill # ↑" else "Bill # ↓", color = BmColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) }
                    }

                    if (staffList.isNotEmpty()) {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            val allSel = staffFilter == "all"
                            Surface(
                                color = if (allSel) BmColors.Info else BmColors.BgDeep,
                                border = BorderStroke(1.dp, if (allSel) BmColors.Info else BmColors.GoldBorder),
                                shape = RoundedCornerShape(50),
                                modifier = Modifier.clickable { staffFilter = "all" }
                            ) { Text("All Staff", color = if (allSel) Color.White else BmColors.TextSecondary, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) }
                            staffList.forEach { st ->
                                val sel = staffFilter == st
                                Surface(
                                    color = if (sel) BmColors.Info else BmColors.BgDeep,
                                    border = BorderStroke(1.dp, if (sel) BmColors.Info else BmColors.GoldBorder),
                                    shape = RoundedCornerShape(50),
                                    modifier = Modifier.clickable { staffFilter = st }
                                ) { Text(st, color = if (sel) Color.White else BmColors.TextSecondary, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) }
                            }
                        }
                    }
                }
            }
        }

        if (rows.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.GoldBorder)) {
                    Text("No bills in this period yet.", color = BmColors.TextMuted, modifier = Modifier.padding(24.dp))
                }
            }
        } else {
            items(rows, key = { it.bill.id }) { r ->
                val b = r.bill
                val cancelled = b.status == "cancelled"
                Card(
                    colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
                    border = BorderStroke(1.dp, if (cancelled) BmColors.Danger.copy(0.45f) else BmColors.GoldBorder),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${b.invoiceNo} · ${b.spaceName}",
                                color = if (cancelled) BmColors.TextMuted else BmColors.Gold,
                                fontWeight = FontWeight.Bold, fontSize = 14.sp,
                                textDecoration = if (cancelled) TextDecoration.LineThrough else TextDecoration.None
                            )
                            StatusPill(b.status)
                        }
                        Text("${r.dateDisplay} ${r.timeDisplay} · ${b.paymentMode}${if (b.orderType == "token") " (PREPAID TOKEN)" else ""} · ${r.itemsCount} item(s)", color = BmColors.TextSecondary, fontSize = 11.5.sp)
                        if (b.staffName.isNotBlank() || b.deviceName.isNotBlank()) {
                            Surface(color = Color(0x2050A5F1), shape = RoundedCornerShape(4.dp)) {
                                Text(
                                    "By: ${b.staffName.ifBlank { "Staff" }}" + (if (b.deviceName.isNotBlank()) " (${b.deviceName})" else ""),
                                    color = BmColors.Info, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Text("Mobile: ${b.customerPhone.ifBlank { "—" }}${if (b.customerName.isNotBlank()) " · ${b.customerName}" else ""}", color = BmColors.TextPrimary, fontSize = 12.sp)
                        Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Bill: ${BillingCalc.inr(b.grandTotal, true)}  (GST ${BillingCalc.inr(r.gst, true)})", color = BmColors.GoldBright, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                            Text("Run: ${BillingCalc.inr(r.runningTotal, true)}", color = BmColors.Gold, fontSize = 12.5.sp, fontWeight = FontWeight.ExtraBold)
                        }
                        Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { vm.previewPastBill(b) },
                                border = BorderStroke(1.dp, BmColors.GoldBorder),
                                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 3.dp),
                                modifier = Modifier.height(34.dp)
                            ) { Text("Print Bill", color = BmColors.Gold, fontSize = 11.sp, maxLines = 1, softWrap = false) }
                            if (b.orderType == "token") {
                                OutlinedButton(
                                    onClick = { vm.previewPastToken(b) },
                                    border = BorderStroke(1.dp, BmColors.Warn.copy(0.65f)),
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 3.dp),
                                    modifier = Modifier.height(34.dp)
                                ) { Text("Token", color = BmColors.Warn, fontSize = 11.sp, maxLines = 1, softWrap = false) }
                            }
                            if (!cancelled) {
                                OutlinedButton(
                                    onClick = { cancelTarget = b; cancelReason = "" },
                                    border = BorderStroke(1.dp, BmColors.Danger.copy(0.55f)),
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 3.dp),
                                    modifier = Modifier.height(34.dp)
                                ) { Text("Cancel", color = BmColors.Danger, fontSize = 11.sp, maxLines = 1, softWrap = false) }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showMonthPicker) {
        val monthNames = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        var pickYear by remember(monthYm) { mutableStateOf(monthYm.take(4).toIntOrNull() ?: 2026) }
        var pickMonth by remember(monthYm) { mutableStateOf(monthYm.drop(5).take(2).toIntOrNull() ?: 1) }

        AlertDialog(
            onDismissRequest = { showMonthPicker = false },
            containerColor = BmColors.BgCard,
            title = { Text("Select Month & Year", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 20.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(
                            onClick = { pickYear -= 1 },
                            border = BorderStroke(1.dp, BmColors.GoldBorder),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            modifier = Modifier.height(34.dp)
                        ) { Text("‹ ${pickYear - 1}", color = BmColors.Gold, fontSize = 11.5.sp, fontWeight = FontWeight.Bold) }
                        Text(pickYear.toString(), color = BmColors.GoldBright, fontFamily = FontFamily.Serif, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                        OutlinedButton(
                            onClick = { pickYear += 1 },
                            border = BorderStroke(1.dp, BmColors.GoldBorder),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            modifier = Modifier.height(34.dp)
                        ) { Text("${pickYear + 1} ›", color = BmColors.Gold, fontSize = 11.5.sp, fontWeight = FontWeight.Bold) }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        monthNames.chunked(3).forEachIndexed { rowIdx, rowMonths ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                rowMonths.forEachIndexed { colIdx, mn ->
                                    val mNum = rowIdx * 3 + colIdx + 1
                                    val sel = mNum == pickMonth
                                    Surface(
                                        color = if (sel) BmColors.Gold else BmColors.BgDeep,
                                        border = BorderStroke(1.dp, if (sel) BmColors.Gold else BmColors.GoldBorder),
                                        shape = RoundedCornerShape(7.dp),
                                        modifier = Modifier.weight(1f).clickable { pickMonth = mNum }
                                    ) {
                                        Text(
                                            mn,
                                            color = if (sel) BmColors.TextDark else BmColors.TextPrimary,
                                            fontSize = 12.sp, fontWeight = FontWeight.Bold,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.padding(vertical = 8.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            monthYm = IstTime.currentYm()
                            selectedDate = ""
                            scope = "month"
                            showMonthPicker = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                        border = BorderStroke(1.dp, BmColors.Info)
                    ) { Text("Current Month", color = BmColors.Info, fontSize = 11.5.sp, fontWeight = FontWeight.Bold) }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        monthYm = String.format(java.util.Locale.US, "%04d-%02d", pickYear, pickMonth)
                        selectedDate = ""
                        scope = "month"
                        showMonthPicker = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark)
                ) { Text("Show ${monthNames[pickMonth - 1]} $pickYear", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showMonthPicker = false }) { Text("Cancel", color = BmColors.TextSecondary) }
            }
        )
    }

    cancelTarget?.let { b ->
        AlertDialog(
            onDismissRequest = { cancelTarget = null },
            containerColor = BmColors.BgCard,
            title = { Text("Cancel ${b.invoiceNo}?", color = BmColors.Danger, fontFamily = FontFamily.Serif) },
            text = { OutlinedTextField(cancelReason, { cancelReason = it }, label = { Text("Reason") }, singleLine = true, colors = bmFieldColors()) },
            confirmButton = {
                Button(onClick = { vm.cancelBill(b.id, cancelReason); cancelTarget = null }, colors = ButtonDefaults.buttonColors(containerColor = BmColors.Danger, contentColor = Color.White)) { Text("Cancel Bill") }
            },
            dismissButton = { TextButton(onClick = { cancelTarget = null }) { Text("Back", color = BmColors.Gold) } }
        )
    }
}

@Composable
private fun DayChip(title: String, sub: String, amount: String, active: Boolean, onClick: () -> Unit) {
    Surface(
        color = if (active) BmColors.GoldSoft else BmColors.BgDeep,
        border = BorderStroke(if (active) 1.5.dp else 1.dp, if (active) BmColors.Gold else BmColors.GoldBorder),
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.widthIn(min = 96.dp).clickable(onClick = onClick)
    ) {
        Column(Modifier.padding(8.dp)) {
            Text(title, color = if (active) BmColors.Gold else BmColors.TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            Text(amount, color = BmColors.GoldBright, fontFamily = FontFamily.Serif, fontSize = 16.sp)
            Text(sub, color = BmColors.TextMuted, fontSize = 9.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun MiniKpi(label: String, value: String, sub: String, modifier: Modifier = Modifier) {
    Surface(color = BmColors.BgDeep, border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(8.dp), modifier = modifier) {
        Column(Modifier.padding(8.dp)) {
            Text(label.uppercase(), color = BmColors.TextMuted, fontSize = 9.sp, letterSpacing = 0.8.sp)
            Text(value, color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 17.sp)
            Text(sub, color = BmColors.TextSecondary, fontSize = 9.5.sp)
        }
    }
}

@Composable
fun StatusPill(status: String) {
    val bg = when (status.lowercase()) {
        "paid", "confirmed", "free" -> Color(0x2834C38F)
        "occupied", "billed" -> Color(0x28F1B44C)
        "seated", "merged" -> Color(0x2850A5F1)
        else -> Color(0x28E05252)
    }
    val fg = when (status.lowercase()) {
        "paid", "confirmed", "free" -> Color(0xFF5DE0B0)
        "occupied", "billed" -> Color(0xFFF6C978)
        "seated", "merged" -> Color(0xFF84C5FF)
        else -> Color(0xFFFF8E8E)
    }
    Surface(color = bg, shape = RoundedCornerShape(4.dp), border = BorderStroke(1.dp, fg.copy(0.45f))) {
        Text(status.uppercase(), color = fg, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
    }
}

// ==================== SETTINGS: STAFF PROFILE, MULTI-PHONE SYNC, BT PRINTER & MENU ====================
@Composable
fun SettingsScreen(vm: PosViewModel, onRequestBluetoothPerm: () -> Unit) {
    val db by vm.db.collectAsState()
    val staffName by vm.staffName.collectAsState()
    val paired by vm.pairedPrinters.collectAsState()
    val connected by vm.printerConnected.collectAsState()
    val status by vm.printerStatus.collectAsState()
    val hostUrl by vm.hostUrl.collectAsState()
    val syncStatus by vm.syncStatus.collectAsState()
    val syncing by vm.syncing.collectAsState()
    val s = db.settings

    var widthCols by remember(s.lineWidth) { mutableStateOf(s.lineWidth) }
    var remoteUrl by remember(s.syncRemoteUrl) { mutableStateOf(s.syncRemoteUrl) }
    var cfUrl by remember(s.syncCloudflareUrl) { mutableStateOf(s.syncCloudflareUrl) }
    var apiKey by remember(s.syncApiKey) { mutableStateOf(s.syncApiKey) }
    var netHost by remember(s.printerNetworkHost) { mutableStateOf(s.printerNetworkHost) }
    var netPort by remember(s.printerNetworkPort) { mutableStateOf(s.printerNetworkPort.toString()) }
    var peerUrl by remember(s.syncPeerUrl) { mutableStateOf(s.syncPeerUrl) }
    var syncAuto by remember(s.syncAutoEnabled) { mutableStateOf(s.syncAutoEnabled) }
    val clipboard = LocalClipboardManager.current

    LazyColumn(
        Modifier.fillMaxSize().background(BmColors.BgDeep),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Staff Profile & Device Info
        item {
            Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.GoldBorderStrong), shape = RoundedCornerShape(14.dp)) {
                Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Logged in as: $staffName", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("Device: ${vm.deviceName}", color = BmColors.TextSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(onClick = { vm.logoutStaff() }, border = BorderStroke(1.dp, BmColors.Gold), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
                        Text("Switch Staff", color = BmColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // 1B. Adaptive Variable Text Scaling (ignores runaway phone system font sizes!)
        item {
            val curScale by vm.uiTextScale.collectAsState()
            val sliderVal = if (curScale <= 0f) 0.94f else curScale
            Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Text & UI Scale", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 19.sp)
                        Text(if (curScale <= 0f) "Auto" else "${(curScale * 100).toInt()}%", color = BmColors.GoldBright, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Text("Controls text size inside this app independently of your phone's huge system font setting so buttons never swell or break.", color = BmColors.TextMuted, fontSize = 10.5.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0f to "Auto", 0.85f to "85%", 0.95f to "95%", 1.05f to "105%").forEach { (sc, lbl) ->
                            val on = kotlin.math.abs(curScale - sc) < 0.01f
                            Surface(
                                color = if (on) BmColors.Gold else BmColors.BgDeep,
                                border = BorderStroke(1.dp, if (on) BmColors.Gold else BmColors.GoldBorder),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.weight(1f).clickable { vm.setUiTextScale(sc) }
                            ) {
                                Text(lbl, color = if (on) BmColors.TextDark else BmColors.TextSecondary, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 1, softWrap = false, modifier = Modifier.padding(vertical = 8.dp))
                            }
                        }
                    }
                    Slider(
                        value = sliderVal,
                        onValueChange = { vm.setUiTextScale(it) },
                        valueRange = 0.75f..1.10f,
                        colors = SliderDefaults.colors(thumbColor = BmColors.Gold, activeTrackColor = BmColors.Gold)
                    )
                    Surface(color = BmColors.BgDeep, border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Text("Preview: Table 1 · Group (4) · ₹249 · Save & Print", color = BmColors.TextPrimary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(10.dp))
                    }
                }
            }
        }

        // 2. Multi-Phone Sync (Same Wi-Fi LAN OR Mobile Data Cloudflare HTTPS URL)
        item {
            val isWifiActive = s.syncRemoteUrl.contains("192.168.1.100")
            val isPeerActive = s.syncPeerUrl.isNotBlank() && s.syncRemoteUrl.trim().equals(s.syncPeerUrl.trim(), ignoreCase = true)
            val isCfActive = s.syncRemoteUrl.startsWith("https://", ignoreCase = true) ||
                (s.syncCloudflareUrl.isNotBlank() && s.syncRemoteUrl.trim().equals(s.syncCloudflareUrl.trim(), ignoreCase = true))
            val activeLabel = when {
                hostUrl.isNotBlank() -> "Hosting Backup Wi-Fi"
                isPeerActive -> "Active: Peer Phone"
                isCfActive -> "Active: 4G/5G Cloudflare"
                isWifiActive -> "Active: Hotel Wi-Fi"
                s.syncRemoteUrl.isBlank() -> "Active: Not set"
                else -> "Active: Custom URL"
            }
            Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.Info.copy(0.6f)), shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Multi-Phone Sync", color = BmColors.Info, fontFamily = FontFamily.Serif, fontSize = 20.sp)
                        Surface(
                            color = if (isCfActive) Color(0x2834C38F) else Color(0x2450A5F1),
                            border = BorderStroke(1.dp, if (isCfActive) BmColors.Ok else BmColors.Info),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(activeLabel, color = if (isCfActive) BmColors.Ok else BmColors.Info, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp))
                        }
                    }
                    Text(syncStatus, color = BmColors.GoldBright, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)

                    // Quick Hotel Wi-Fi Preset (IP kept unchanged!)
                    Surface(
                        color = if (isWifiActive) Color(0x2850A5F1) else Color(0x1450A5F1),
                        border = BorderStroke(if (isWifiActive) 1.5.dp else 1.dp, BmColors.Info.copy(if (isWifiActive) 0.9f else 0.5f)),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth().clickable {
                            remoteUrl = "http://192.168.1.100:8080"
                            syncAuto = true
                            vm.updateSettings(s.copy(syncRemoteUrl = remoteUrl, syncCloudflareUrl = cfUrl.trim(), syncAutoEnabled = true))
                            vm.syncNow(silent = false)
                        }
                    ) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 9.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Use Hotel Wi-Fi (YourWiFi) PC Master", color = BmColors.Info, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text("192.168.1.100:8080", color = BmColors.GoldBright, fontFamily = FontFamily.Monospace, fontSize = 10.sp, maxLines = 1, softWrap = false)
                        }
                    }

                    // Dedicated 4G/5G Cloudflare Link (Mobile Data)
                    OutlinedTextField(
                        value = cfUrl,
                        onValueChange = { cfUrl = it },
                        label = { Text("4G / 5G Cloudflare Link (Mobile Data)") },
                        placeholder = { Text("https://xxxx.trycloudflare.com") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = bmFieldColors()
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                val pasted = clipboard.getText()?.text?.trim().orEmpty()
                                if (pasted.isNotBlank()) {
                                    cfUrl = pasted
                                    vm.showToast("Pasted link — tap Use 4G/5G Link")
                                } else {
                                    vm.showToast("Clipboard is empty")
                                }
                            },
                            border = BorderStroke(1.dp, BmColors.GoldBorderStrong),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            modifier = Modifier.weight(0.9f).height(44.dp)
                        ) { Text("Paste Link", color = BmColors.Gold, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                        Button(
                            onClick = {
                                val cleaned = cfUrl.trim().trimEnd('/')
                                if (!cleaned.startsWith("https://", true) && !cleaned.startsWith("http://", true)) {
                                    vm.showToast("Paste a valid https:// Cloudflare link first")
                                } else {
                                    cfUrl = cleaned
                                    remoteUrl = cleaned
                                    syncAuto = true
                                    vm.updateSettings(s.copy(syncRemoteUrl = cleaned, syncCloudflareUrl = cleaned, syncAutoEnabled = true))
                                    vm.syncNow(silent = false)
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = BmColors.Ok, contentColor = BmColors.TextDark),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            modifier = Modifier.weight(1.3f).height(44.dp)
                        ) { Text("Use 4G/5G Link", fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                    }

                    // Active Sync URL field (can also be edited manually)
                    OutlinedTextField(
                        value = remoteUrl,
                        onValueChange = { remoteUrl = it },
                        label = { Text("Active Sync URL") },
                        placeholder = { Text("http://192.168.1.100:8080 or https://...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = bmFieldColors()
                    )

                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        label = { Text("Sync API Key (required in Online mode)") },
                        placeholder = { Text("Paste key from Master Server") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = bmFieldColors()
                    )
                    ToggleRow("Auto-sync every ${s.syncIntervalSeconds}s (set by Master)", syncAuto) { syncAuto = it }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                vm.updateSettings(s.copy(syncRemoteUrl = remoteUrl.trim(), syncCloudflareUrl = cfUrl.trim(), syncApiKey = apiKey.trim(), syncAutoEnabled = syncAuto))
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            modifier = Modifier.weight(1f).height(44.dp)
                        ) { Text("Save Settings", fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                        Button(
                            onClick = {
                                if (remoteUrl.trim() != s.syncRemoteUrl || cfUrl.trim() != s.syncCloudflareUrl || apiKey.trim() != s.syncApiKey) {
                                    vm.updateSettings(s.copy(syncRemoteUrl = remoteUrl.trim(), syncCloudflareUrl = cfUrl.trim(), syncApiKey = apiKey.trim(), syncAutoEnabled = syncAuto))
                                }
                                vm.syncNow(silent = false)
                            },
                            enabled = !syncing,
                            colors = ButtonDefaults.buttonColors(containerColor = BmColors.Info, contentColor = Color.White),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            modifier = Modifier.weight(1f).height(44.dp)
                        ) { Text(if (syncing) "Syncing…" else "Sync Now", fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                    }
                    Text(
                        "Refresh interval (${s.syncIntervalSeconds}s), menu, prices, tables & receipt text update automatically whenever you sync with PC Master.",
                        color = BmColors.TextMuted, fontSize = 10.5.sp
                    )

                    HorizontalDivider(color = BmColors.GoldBorder, modifier = Modifier.padding(vertical = 4.dp))

                    // Backup Phone-to-Phone Wi-Fi Sync (when PC Master server is OFF / power cut)
                    Text("Backup Phone-to-Phone Wi-Fi Sync", color = BmColors.Warn, fontFamily = FontFamily.Serif, fontSize = 17.sp)
                    Text(
                        "Use only when the PC Master is OFF. Turn ON Host on 1 main phone, then paste its IP URL into other phones on the same Wi-Fi / hotspot. Switch back to PC Master when power returns.",
                        color = BmColors.TextMuted, fontSize = 10.5.sp
                    )
                    ToggleRow("Host backup sync server on this phone (:${s.syncPort})", s.syncHostEnabled) { vm.toggleSyncHost(it) }
                    if (hostUrl.isNotBlank()) {
                        Surface(
                            color = Color(0x22F1B44C),
                            border = BorderStroke(1.dp, BmColors.Warn),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Other phones enter this URL:", color = BmColors.TextSecondary, fontSize = 10.sp)
                                    Text(hostUrl, color = BmColors.Warn, fontFamily = FontFamily.Monospace, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                OutlinedButton(
                                    onClick = {
                                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(hostUrl))
                                        vm.showToast("Copied $hostUrl")
                                    },
                                    border = BorderStroke(1.dp, BmColors.Warn),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.height(36.dp)
                                ) { Text("Copy", color = BmColors.Warn, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = peerUrl,
                        onValueChange = { peerUrl = it },
                        label = { Text("Peer Phone URL (Backup Wi-Fi)") },
                        placeholder = { Text("http://192.168.31.xx:8080") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = bmFieldColors()
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                val pasted = clipboard.getText()?.text?.trim().orEmpty()
                                if (pasted.isNotBlank()) {
                                    peerUrl = pasted
                                    vm.showToast("Pasted peer URL — tap Use Peer Phone")
                                } else {
                                    vm.showToast("Clipboard is empty")
                                }
                            },
                            border = BorderStroke(1.dp, BmColors.Warn.copy(0.8f)),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            modifier = Modifier.weight(0.9f).height(44.dp)
                        ) { Text("Paste", color = BmColors.Warn, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                        Button(
                            onClick = {
                                val cleaned = SyncManager.normalizeUrl(peerUrl).orEmpty()
                                if (cleaned.isBlank()) {
                                    vm.showToast("Enter a valid phone IP URL (e.g. http://192.168.31.25:8080)")
                                } else {
                                    peerUrl = cleaned
                                    remoteUrl = cleaned
                                    syncAuto = true
                                    vm.updateSettings(s.copy(syncRemoteUrl = cleaned, syncPeerUrl = cleaned, syncAutoEnabled = true))
                                    vm.syncNow(silent = false)
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = BmColors.Warn, contentColor = BmColors.TextDark),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            modifier = Modifier.weight(1.3f).height(44.dp)
                        ) { Text("Use Peer Phone", fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                    }
                }
            }
        }

        // 3. Universal Thermal Printer (Bluetooth SPP or Network TCP 9100)
        item {
            Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.GoldBorderStrong), shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Thermal Printer (Bluetooth / LAN)", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 21.sp)
                    Text(status, color = if (connected) BmColors.Ok else BmColors.Warn, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                    Text("Supports any 58mm / 80mm ESC/POS Bluetooth or Wi-Fi/LAN (TCP 9100) printer", color = BmColors.TextMuted, fontSize = 11.sp)

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val isTcp = s.printerMode.equals("tcp-9100", true)
                        OutlinedButton(
                            onClick = { vm.updateSettings(s.copy(printerMode = "bluetooth")) },
                            border = BorderStroke(1.dp, if (!isTcp) BmColors.Gold else BmColors.GoldBorder),
                            modifier = Modifier.weight(1f)
                        ) { Text("Bluetooth", color = if (!isTcp) BmColors.Gold else BmColors.TextSecondary, fontSize = 12.sp, maxLines = 1, softWrap = false) }
                        OutlinedButton(
                            onClick = { vm.updateSettings(s.copy(printerMode = "tcp-9100")) },
                            border = BorderStroke(1.dp, if (isTcp) BmColors.Gold else BmColors.GoldBorder),
                            modifier = Modifier.weight(1f)
                        ) { Text("LAN / Wi-Fi 9100", color = if (isTcp) BmColors.Gold else BmColors.TextSecondary, fontSize = 12.sp, maxLines = 1, softWrap = false) }
                    }
                    if (s.printerMode.equals("tcp-9100", true)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = netHost,
                                onValueChange = { netHost = it },
                                label = { Text("Printer IP") },
                                placeholder = { Text("192.168.1.50") },
                                singleLine = true,
                                modifier = Modifier.weight(2f),
                                colors = bmFieldColors()
                            )
                            OutlinedTextField(
                                value = netPort,
                                onValueChange = { netPort = it.filter(Char::isDigit).take(5) },
                                label = { Text("Port") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                                colors = bmFieldColors()
                            )
                        }
                        Button(
                            onClick = {
                                vm.updateSettings(s.copy(
                                    printerMode = "tcp-9100",
                                    printerNetworkHost = netHost.trim(),
                                    printerNetworkPort = netPort.toIntOrNull()?.coerceIn(1, 65535) ?: 9100
                                ))
                                vm.showToast("Saved Network Printer ${netHost.trim()}:${netPort.ifBlank { "9100" }}")
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Save Network Printer", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { onRequestBluetoothPerm(); vm.refreshPairedPrinters() },
                            colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            modifier = Modifier.weight(1f).height(44.dp)
                        ) { Text("Scan Paired", fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                        OutlinedButton(
                            onClick = { if (connected) vm.disconnectPrinter() else vm.connectSelectedPrinter() },
                            border = BorderStroke(1.dp, BmColors.Gold),
                            modifier = Modifier.weight(1f)
                        ) { Text(if (connected) "Disconnect" else "Connect", color = BmColors.Gold, fontSize = 12.sp) }
                    }

                    if (paired.isNotEmpty()) {
                        paired.forEach { p ->
                            val isSel = p.mac.equals(s.printerMac, true)
                            Surface(
                                color = if (isSel) BmColors.GoldSoft else BmColors.BgDeep,
                                border = BorderStroke(1.dp, if (isSel) BmColors.Gold else BmColors.GoldBorder),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth().clickable { vm.selectPrinter(p) }
                            ) {
                                Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Column {
                                        Text(p.name, color = BmColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                        Text(p.mac, color = BmColors.TextMuted, fontSize = 11.sp)
                                    }
                                    Text(if (isSel) "SELECTED" else "USE", color = BmColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    } else {
                        Text("Tip: Pair your Bluetooth thermal printer in phone Bluetooth settings (PIN 0000 / 1234), then tap 'Scan Paired'.", color = BmColors.TextSecondary, fontSize = 11.5.sp)
                    }

                    OutlinedButton(
                        onClick = {
                            val next = if (widthCols == 32) 48 else 32
                            widthCols = next
                            vm.updateSettings(s.copy(lineWidth = next))
                        },
                        border = BorderStroke(1.dp, BmColors.GoldBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (widthCols == 32) "Paper Width: 58mm (32 col)" else "Paper Width: 80mm (48 col)", color = BmColors.TextPrimary, fontSize = 11.5.sp)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.previewTestSlip() }, border = BorderStroke(1.dp, BmColors.GoldBorder), contentPadding = PaddingValues(horizontal = 8.dp), modifier = Modifier.weight(1f).height(44.dp)) {
                            Text("Preview Test", color = BmColors.TextSecondary, fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                        }
                        Button(onClick = { vm.printTestSlipNow() }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF22986D), contentColor = Color.White), contentPadding = PaddingValues(horizontal = 8.dp), modifier = Modifier.weight(1f).height(44.dp)) {
                            Text("Print Test Slip", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }

        // 3B. GST Settings (enable/disable default GST, GSTIN, CGST %, SGST %)
        item {
            var gstDefault by remember(s.gstEnabledByDefault) { mutableStateOf(s.gstEnabledByDefault) }
            var gstinText by remember(s.gstin) { mutableStateOf(s.gstin) }
            var cgstText by remember(s.cgstPercent) { mutableStateOf(if (s.cgstPercent % 1.0 == 0.0) s.cgstPercent.toInt().toString() else s.cgstPercent.toString()) }
            var sgstText by remember(s.sgstPercent) { mutableStateOf(if (s.sgstPercent % 1.0 == 0.0) s.sgstPercent.toInt().toString() else s.sgstPercent.toString()) }
            val totalPct = (cgstText.toDoubleOrNull() ?: 0.0) + (sgstText.toDoubleOrNull() ?: 0.0)
            val pctLbl = if (totalPct % 1.0 == 0.0) totalPct.toInt().toString() else String.format(Locale.US, "%.1f", totalPct)

            Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("GST Billing Settings", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 20.sp)
                    ToggleRow("Add GST ($pctLbl%) by default on new bills", gstDefault) { gstDefault = it }
                    OutlinedTextField(
                        value = gstinText,
                        onValueChange = { gstinText = it },
                        label = { Text("GSTIN (hidden when GST is OFF)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = bmFieldColors()
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = cgstText,
                            onValueChange = { cgstText = it },
                            label = { Text("CGST %") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            colors = bmFieldColors()
                        )
                        OutlinedTextField(
                            value = sgstText,
                            onValueChange = { sgstText = it },
                            label = { Text("SGST %") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            colors = bmFieldColors()
                        )
                    }
                    Button(
                        onClick = {
                            val cg = (cgstText.toDoubleOrNull() ?: s.cgstPercent).coerceIn(0.0, 28.0)
                            val sg = (sgstText.toDoubleOrNull() ?: s.sgstPercent).coerceIn(0.0, 28.0)
                            vm.updateSettings(
                                s.copy(
                                    gstEnabledByDefault = gstDefault,
                                    gstin = gstinText.trim(),
                                    cgstPercent = cg,
                                    sgstPercent = sg
                                )
                            )
                            vm.setApplyGst(gstDefault)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark),
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        modifier = Modifier.fillMaxWidth().height(44.dp)
                    ) { Text("Save GST Settings", fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                    Text(
                        "When GST is OFF, GSTIN, CGST & SGST are completely removed from receipts. For all phones to share the same GST default, set it in PC Master Settings too.",
                        color = BmColors.TextMuted, fontSize = 10.5.sp
                    )
                }
            }
        }

        // 4. Logged-In Devices Registry (synced across phones & PC Master!)
        item {
            Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Logged-In Devices (${db.loggedDevices.size})", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 20.sp)
                        OutlinedButton(onClick = { vm.shareJsonBackup() }, border = BorderStroke(1.dp, BmColors.GoldBorder)) {
                            Text("Backup", color = BmColors.Gold, fontSize = 11.sp)
                        }
                    }
                    Text("Restaurant name, UPI ID & Menu Stock edits are reserved for PC Master Admin only.", color = BmColors.TextMuted, fontSize = 10.5.sp)
                    if (db.loggedDevices.isEmpty()) {
                        Text("No devices recorded yet.", color = BmColors.TextSecondary, fontSize = 12.sp)
                    } else {
                        db.loggedDevices.sortedByDescending { it.lastSeenMs }.forEach { dv ->
                            Surface(color = BmColors.BgDeep, border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(dv.deviceName, color = BmColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text("${dv.staffName} · ${dv.platform} v${dv.appVersion}", color = BmColors.Info, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    Text(IstTime.dateShort(dv.lastSeenMs) + "\n" + IstTime.timeShort(dv.lastSeenMs), color = BmColors.TextMuted, fontSize = 9.5.sp, textAlign = TextAlign.End)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = BmColors.TextPrimary, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, colors = SwitchDefaults.colors(checkedThumbColor = BmColors.TextDark, checkedTrackColor = BmColors.Gold))
    }
}
