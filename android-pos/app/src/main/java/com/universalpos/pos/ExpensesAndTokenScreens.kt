package com.universalpos.pos

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog

private val EXPENSE_CATEGORIES = listOf(
    "Sabzi / Groceries",
    "Meat / Dairy",
    "Cold Drinks / Water",
    "Gas / Fuel",
    "Staff / Advance",
    "Electricity / Rent",
    "Cleaning / Supplies",
    "Other"
)

// ==================== DAILY EXPENSES SCREEN (SEPARATED TO SIDE PANEL) ====================
@Composable
fun ExpensesScreen(vm: PosViewModel) {
    Column(Modifier.fillMaxSize().background(BmColors.BgDeep)) {
        DailyExpensesPane(vm)
    }
}

// ==================== STAFF ATTENDANCE & CASH SCREEN (SEPARATED TO SIDE PANEL) ====================
@Composable
fun StaffAttendanceScreen(vm: PosViewModel) {
    Column(Modifier.fillMaxSize().background(BmColors.BgDeep)) {
        StaffAttendancePane(vm)
    }
}

@Composable
private fun StaffAttendancePane(vm: PosViewModel) {
    val db by vm.db.collectAsState()
    val staffList = db.staff
    val today = remember { IstTime.todayIso() }
    var ym by remember { mutableStateOf(today.take(7)) }
    var useFixed30 by remember { mutableStateOf(false) }
    var filterStaff by remember { mutableStateOf("all") }
    var showCashDlg by remember { mutableStateOf(false) }

    val y = ym.substringBefore("-").toIntOrNull() ?: 2026
    val m = ym.substringAfter("-").toIntOrNull()?.coerceIn(1, 12) ?: 12
    val daysInMonth = remember(y, m) {
        java.util.Calendar.getInstance().apply { set(y, m - 1, 1) }.getActualMaximum(java.util.Calendar.DAY_OF_MONTH)
    }
    val monthLabel = remember(y, m) {
        java.text.SimpleDateFormat("MMM yyyy", java.util.Locale.ENGLISH).format(
            java.util.Calendar.getInstance().apply { set(y, m - 1, 1) }.time
        )
    }
    val basisDays = if (useFixed30) 30.0 else daysInMonth.toDouble()
    val cycle = listOf("", "P", "H", "A", "L")

    fun shiftMonth(delta: Int) {
        val cal = java.util.Calendar.getInstance().apply { set(y, m - 1, 1); add(java.util.Calendar.MONTH, delta) }
        ym = String.format(java.util.Locale.US, "%04d-%02d", cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH) + 1)
    }

    data class StaffCalc(val st: StaffMember, val p: Int, val h: Int, val a: Int, val l: Int, val paidDays: Double, val earned: Double, val bonus: Double, val drawn: Double, val net: Double)

    val calcs = staffList.map { st ->
        var p = 0; var h = 0; var a = 0; var l = 0
        for (d in 1..daysInMonth) {
            val code = db.attendance["${st.id}|$ym-${String.format(java.util.Locale.US, "%02d", d)}"] ?: ""
            when (code) { "P" -> p++; "H" -> h++; "A" -> a++; "L" -> l++ }
        }
        val paidDays = p + l + h * 0.5
        val earned = kotlin.math.round((st.monthlySalary / basisDays) * paidDays)
        val mAdv = db.staffAdvances.filter { it.staffId == st.id && it.dateIso.startsWith(ym) }
        val drawn = mAdv.filter { it.type != "Bonus" }.sumOf { it.amount }
        val bonus = mAdv.filter { it.type == "Bonus" }.sumOf { it.amount }
        StaffCalc(st, p, h, a, l, paidDays, earned, bonus, drawn, earned + bonus - drawn)
    }

    val totalEarned = calcs.sumOf { it.earned + it.bonus }
    val totalDrawn = calcs.sumOf { it.drawn }
    val totalNet = totalEarned - totalDrawn
    val presentToday = staffList.count { db.attendance["${it.id}|$today"] in listOf("P", "H") }
    val advList = db.staffAdvances.filter { it.dateIso.startsWith(ym) && (filterStaff == "all" || it.staffId == filterStaff) }
        .sortedWith(compareByDescending<StaffAdvanceRecord> { it.dateIso }.thenByDescending { it.createdAtMs })

    LazyColumn(
        Modifier.fillMaxSize().background(BmColors.BgDeep),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.GoldBorderStrong), shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Staff Attendance", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 20.sp)
                            Text("Add/edit staff salaries on PC Master Admin", color = BmColors.TextMuted, fontSize = 10.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Surface(color = BmColors.BgDeep, border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(6.dp), modifier = Modifier.clickable { shiftMonth(-1) }) {
                                Text("‹", color = BmColors.Gold, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                            }
                            Text(monthLabel, color = BmColors.GoldBright, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 4.dp))
                            Surface(color = BmColors.BgDeep, border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(6.dp), modifier = Modifier.clickable { shiftMonth(1) }) {
                                Text("›", color = BmColors.Gold, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                            }
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ExpenseKpi("Staff", "${staffList.size}", "$presentToday today", BmColors.TextPrimary, Modifier.weight(1f))
                        ExpenseKpi("Earned", BillingCalc.inr(totalEarned), "${basisDays.toInt()}d basis", BmColors.Ok, Modifier.weight(1f))
                        ExpenseKpi("Taken", BillingCalc.inr(totalDrawn), "Advances", BmColors.Warn, Modifier.weight(1f))
                        ExpenseKpi("Net", BillingCalc.inr(totalNet), "Payable", BmColors.GoldBright, Modifier.weight(1f))
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = { useFixed30 = !useFixed30 },
                            border = BorderStroke(1.dp, BmColors.GoldBorder),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.weight(1f)
                        ) { Text(if (useFixed30) "Basis: 30d" else "Basis: ${daysInMonth}d", color = BmColors.TextSecondary, fontSize = 10.5.sp, maxLines = 1) }
                        OutlinedButton(
                            onClick = { vm.markAllPresentToday(today) },
                            enabled = staffList.isNotEmpty(),
                            border = BorderStroke(1.dp, BmColors.Ok),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.weight(1f)
                        ) { Text("All Present", color = BmColors.Ok, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
                        Button(
                            onClick = { showCashDlg = true },
                            enabled = staffList.isNotEmpty(),
                            colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.weight(1.1f)
                        ) { Text("+ Cash/Exp", fontSize = 10.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1) }
                    }
                }
            }
        }

        if (staffList.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.GoldBorder)) {
                    Column(Modifier.padding(22.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("No staff members synced yet.", color = BmColors.TextSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text("Add staff members on PC Master Admin → Staff tab, then tap Sync Now.", color = BmColors.TextMuted, fontSize = 11.sp, textAlign = TextAlign.Center)
                    }
                }
            }
        } else {
            // Scrollable Monthly P/H/A/L Sheet
            item {
                Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(12.dp)) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Tap any day cell to cycle: P → H → A → L → blank", color = BmColors.TextMuted, fontSize = 10.sp)
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Staff", color = BmColors.Gold, fontSize = 10.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(105.dp).padding(4.dp))
                                    for (d in 1..daysInMonth) {
                                        val isToday = "$ym-${String.format(java.util.Locale.US, "%02d", d)}" == today
                                        Text(
                                            "$d",
                                            color = if (isToday) BmColors.GoldBright else BmColors.TextMuted,
                                            fontSize = 10.sp, fontWeight = if (isToday) FontWeight.ExtraBold else FontWeight.Normal,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.width(28.dp).padding(vertical = 3.dp)
                                        )
                                    }
                                    Text("P/H/A", color = BmColors.Gold, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.End, modifier = Modifier.width(56.dp).padding(end = 4.dp))
                                }
                                HorizontalDivider(color = BmColors.GoldBorder)
                                calcs.forEach { c ->
                                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                                        Column(Modifier.width(105.dp).padding(horizontal = 4.dp)) {
                                            Text(c.st.name, color = BmColors.TextPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(BillingCalc.inr(c.st.monthlySalary), color = BmColors.TextMuted, fontSize = 9.sp)
                                        }
                                        for (d in 1..daysInMonth) {
                                            val dt = "$ym-${String.format(java.util.Locale.US, "%02d", d)}"
                                            val code = db.attendance["${c.st.id}|$dt"] ?: ""
                                            val bg = when (code) {
                                                "P" -> BmColors.Ok; "H" -> BmColors.Warn; "A" -> BmColors.Danger; "L" -> BmColors.Info; else -> BmColors.BgDeep
                                            }
                                            val fg = if (code == "A") Color.White else if (code.isNotEmpty()) Color(0xFF0E0D0C) else BmColors.TextMuted
                                            Box(
                                                Modifier.padding(horizontal = 2.dp).size(24.dp)
                                                    .background(bg, RoundedCornerShape(4.dp))
                                                    .clickable {
                                                        val next = cycle[(cycle.indexOf(code) + 1) % cycle.size]
                                                        vm.markAttendance(c.st.id, dt, next)
                                                    },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(code.ifBlank { "·" }, color = fg, fontSize = 10.sp, fontWeight = FontWeight.ExtraBold)
                                            }
                                        }
                                        Text("${c.p}/${c.h}/${c.a}", color = BmColors.TextSecondary, fontSize = 10.sp, textAlign = TextAlign.End, modifier = Modifier.width(56.dp).padding(end = 4.dp))
                                    }
                                    HorizontalDivider(color = BmColors.GoldBorder.copy(alpha = 0.25f))
                                }
                            }
                        }
                    }
                }
            }

            // Settlement Summary
            item {
                Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(12.dp)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Settlement Summary ($monthLabel)", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 16.sp)
                        calcs.forEach { c ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(c.st.name, color = BmColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
                                    Text("${c.paidDays}d · Earned ${BillingCalc.inr(c.earned)} · Taken −${BillingCalc.inr(c.drawn)}", color = BmColors.TextSecondary, fontSize = 10.sp)
                                }
                                Text(BillingCalc.inr(c.net), color = if (c.net >= 0) BmColors.GoldBright else BmColors.Danger, fontFamily = FontFamily.Serif, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            }
                            HorizontalDivider(color = BmColors.GoldBorder.copy(alpha = 0.25f))
                        }
                    }
                }
            }

            // Staff Cash / Expenses Ledger
            item {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = filterStaff == "all", onClick = { filterStaff = "all" }, label = { Text("All", fontSize = 11.sp) })
                    staffList.forEach { st ->
                        FilterChip(selected = filterStaff == st.id, onClick = { filterStaff = st.id }, label = { Text(st.name.substringBefore(" "), fontSize = 11.sp) })
                    }
                }
            }
            if (advList.isEmpty()) {
                item { Text("No cash advances or expenses for this month.", color = BmColors.TextMuted, fontSize = 12.sp, modifier = Modifier.padding(12.dp)) }
            } else {
                items(advList, key = { it.id }) { ad ->
                    Surface(color = BmColors.BgCard, border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(8.dp)) {
                        Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("${ad.staffName} · ${ad.type}", color = BmColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
                                Text("${ad.dateIso} · ${ad.paymentMode}" + if (ad.note.isNotBlank()) " · ${ad.note}" else "", color = BmColors.TextSecondary, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Text(
                                (if (ad.type == "Bonus") "+" else "−") + BillingCalc.inr(ad.amount),
                                color = if (ad.type == "Bonus") BmColors.Ok else BmColors.Warn,
                                fontWeight = FontWeight.ExtraBold, fontSize = 13.5.sp
                            )
                        }
                    }
                }
            }
        }
    }

    if (showCashDlg && staffList.isNotEmpty()) {
        var selId by remember { mutableStateOf(staffList.first().id) }
        var type by remember { mutableStateOf("Advance") }
        var amt by remember { mutableStateOf("") }
        var mode by remember { mutableStateOf("Cash") }
        var note by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCashDlg = false },
            containerColor = BmColors.BgCard,
            title = { Text("Staff Cash / Expense", color = BmColors.Gold, fontFamily = FontFamily.Serif) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        staffList.forEach { st ->
                            FilterChip(selected = selId == st.id, onClick = { selId = st.id }, label = { Text(st.name.substringBefore(" "), fontSize = 11.sp) })
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        listOf("Advance", "Expense", "Bonus").forEach { t ->
                            FilterChip(selected = type == t, onClick = { type = t }, label = { Text(t, fontSize = 11.sp) })
                        }
                    }
                    OutlinedTextField(amt, { amt = it }, label = { Text("Amount (₹) *") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, colors = bmFieldColors())
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("Cash", "UPI").forEach { pm ->
                            FilterChip(selected = mode == pm, onClick = { mode = pm }, label = { Text(pm, fontSize = 11.sp) })
                        }
                    }
                    OutlinedTextField(note, { note = it }, label = { Text("Note (optional)") }, singleLine = true, colors = bmFieldColors())
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (vm.addStaffAdvance(selId, type, amt.toDoubleOrNull() ?: 0.0, mode, today, note)) {
                            showCashDlg = false
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark)
                ) { Text("Save", fontWeight = FontWeight.Bold) }
            },
            dismissButton = { TextButton(onClick = { showCashDlg = false }) { Text("Cancel", color = BmColors.Gold) } }
        )
    }
}

@Composable
private fun DailyExpensesPane(vm: PosViewModel) {
    val db by vm.db.collectAsState()
    val today = remember { IstTime.todayIso() }
    var monthYm by remember { mutableStateOf(IstTime.currentYm()) }
    var selectedDate by remember { mutableStateOf("") }
    var showAddDlg by remember { mutableStateOf(false) }

    val dayMeta = remember(monthYm) { IstTime.daysInMonthIso(monthYm) }
    val validDates = remember(dayMeta) { dayMeta.map { it.first }.toSet() }
    val monthLabel = remember(monthYm) { IstTime.ymLabel(monthYm) }
    val monthDays = dayMeta.size

    val expensesInWindow = db.expenses.filter { it.dateIso in validDates }
    val filteredExpenses = expensesInWindow.filter { selectedDate.isBlank() || it.dateIso == selectedDate }
        .sortedByDescending { it.createdAtMs }

    val todayExpTotal = db.expenses.filter { it.dateIso == today }.sumOf { it.amount }
    val windowExpTotal = expensesInWindow.sumOf { it.amount }
    val windowSalesTotal = db.bills.filter { it.status == "paid" && IstTime.dateIso(it.settledAtMs) in validDates }
        .sumOf { it.grandTotal }
    val netProfit = windowSalesTotal - windowExpTotal

    val selectedSales = if (selectedDate.isBlank()) windowSalesTotal else {
        db.bills.filter { it.status == "paid" && IstTime.dateIso(it.settledAtMs) == selectedDate }.sumOf { it.grandTotal }
    }
    val selectedExp = filteredExpenses.sumOf { it.amount }
    val selectedProfit = selectedSales - selectedExp

    // Counter Opening / Closing Cash Balance (previous day closing balance -> next day expense cash!)
    val activeDay = selectedDate.ifBlank { today }
    val prevKey = db.counterBalances.keys.filter { it < activeDay }.maxOrNull()
    val openingRec = prevKey?.let { db.counterBalances[it] }
    val openingAmt = openingRec?.closingBalance ?: 0.0
    val cashExpDay = db.expenses.filter { it.dateIso == activeDay && it.paymentMode.equals("Cash", true) }.sumOf { it.amount }
    val remainingForExp = openingAmt - cashExpDay
    val closingRec = db.counterBalances[activeDay]
    var closingInput by remember(activeDay, closingRec?.updatedAtMs) {
        mutableStateOf(closingRec?.closingBalance?.let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() } ?: "")
    }
    var closingNote by remember(activeDay, closingRec?.updatedAtMs) { mutableStateOf(closingRec?.note ?: "") }

    LazyColumn(
        Modifier.fillMaxSize().background(BmColors.BgDeep),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Counter Cash Opening / End-of-Day Balance Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
                border = BorderStroke(1.dp, BmColors.Ok.copy(0.75f)),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Counter Cash Balance · $activeDay",
                        color = BmColors.Ok,
                        fontFamily = FontFamily.Serif,
                        fontSize = 18.sp
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ExpenseKpi(
                            "Opening",
                            BillingCalc.inr(openingAmt),
                            if (prevKey != null) "From $prevKey" else "Not set",
                            BmColors.Ok,
                            Modifier.weight(1f)
                        )
                        ExpenseKpi(
                            "Cash Exp",
                            BillingCalc.inr(cashExpDay),
                            activeDay,
                            BmColors.Warn,
                            Modifier.weight(1f)
                        )
                        ExpenseKpi(
                            "Left Cash",
                            BillingCalc.inr(remainingForExp),
                            "Open − Exp",
                            if (remainingForExp >= 0) BmColors.GoldBright else BmColors.Danger,
                            Modifier.weight(1f)
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = closingInput,
                            onValueChange = { closingInput = it },
                            label = { Text("End-of-Day Left (₹)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            colors = bmFieldColors()
                        )
                        Button(
                            onClick = {
                                val amt = closingInput.toDoubleOrNull()
                                if (amt == null || amt < 0.0) {
                                    vm.showToast("Enter a valid balance amount")
                                } else {
                                    vm.saveCounterBalance(activeDay, amt, closingNote)
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = BmColors.Ok, contentColor = BmColors.TextDark),
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            modifier = Modifier.height(48.dp)
                        ) { Text("Save", fontWeight = FontWeight.ExtraBold, fontSize = 12.sp, maxLines = 1, softWrap = false) }
                    }
                    OutlinedTextField(
                        value = closingNote,
                        onValueChange = { closingNote = it },
                        label = { Text("Note (Optional — e.g. Left for sabzi & milk)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = bmFieldColors()
                    )
                    if (closingRec != null) {
                        Text(
                            "Saved closing balance for $activeDay: ${BillingCalc.inr(closingRec.closingBalance)} (carries over to next day) · By ${closingRec.staffName.ifBlank { "Staff" }}",
                            color = BmColors.TextSecondary, fontSize = 10.5.sp
                        )
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
                border = BorderStroke(1.dp, BmColors.GoldBorderStrong),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Monthly Expenses", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 21.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("$monthLabel ($monthDays days) · cash out & profit", color = BmColors.TextSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(
                                onClick = { vm.shareExpensesCsv(monthYm, selectedDate) },
                                border = BorderStroke(1.dp, BmColors.GoldBorder),
                                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                                modifier = Modifier.height(38.dp)
                            ) { Text("CSV", color = BmColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                            Button(
                                onClick = { showAddDlg = true },
                                colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(38.dp)
                            ) { Text("+ Add", fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, softWrap = false) }
                        }
                    }

                    // Exact calendar month switcher (Jan=31, Feb=28/29, Apr=30, etc.)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = { monthYm = IstTime.shiftYm(monthYm, -1); selectedDate = "" },
                            border = BorderStroke(1.dp, BmColors.GoldBorder),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier.height(36.dp)
                        ) { Text("‹ Prev", color = BmColors.Gold, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                        Text(
                            "$monthLabel ($monthDays d)",
                            color = BmColors.GoldBright,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            softWrap = false
                        )
                        OutlinedButton(
                            onClick = { monthYm = IstTime.shiftYm(monthYm, 1); selectedDate = "" },
                            border = BorderStroke(1.dp, BmColors.GoldBorder),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier.height(36.dp)
                        ) { Text("Next ›", color = BmColors.Gold, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ExpenseKpi("Today Exp", BillingCalc.inr(todayExpTotal), "Cash / UPI out", BmColors.Warn, Modifier.weight(1f))
                        ExpenseKpi("Month Exp", BillingCalc.inr(windowExpTotal), "${expensesInWindow.size} entries", BmColors.Danger, Modifier.weight(1f))
                        ExpenseKpi(
                            "Month Profit",
                            BillingCalc.inr(netProfit),
                            "Sales − Exp",
                            if (netProfit >= 0) BmColors.Ok else BmColors.Danger,
                            Modifier.weight(1f)
                        )
                    }

                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ExpDayChip("All $monthDays Days", "${expensesInWindow.size} entries", BillingCalc.inr(windowExpTotal), selectedDate == "") { selectedDate = "" }
                        dayMeta.forEach { (iso, lbl, wd) ->
                            val dList = expensesInWindow.filter { it.dateIso == iso }
                            ExpDayChip(lbl, wd, BillingCalc.inr(dList.sumOf { it.amount }), selectedDate == iso) { selectedDate = iso }
                        }
                    }

                    Surface(
                        color = BmColors.BgDeep,
                        border = BorderStroke(1.dp, BmColors.GoldBorder),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Sales: ${BillingCalc.inr(selectedSales)}", color = BmColors.TextSecondary, fontSize = 11.5.sp)
                            Text("Exp: ${BillingCalc.inr(selectedExp)}", color = BmColors.Warn, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "Net: ${BillingCalc.inr(selectedProfit)}",
                                color = if (selectedProfit >= 0) BmColors.Ok else BmColors.Danger,
                                fontSize = 11.5.sp, fontWeight = FontWeight.ExtraBold
                            )
                        }
                    }
                }
            }
        }

        if (filteredExpenses.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.GoldBorder)) {
                    Column(Modifier.padding(24.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("No expenses recorded for this day.", color = BmColors.TextMuted, fontSize = 13.sp)
                        Button(
                            onClick = { showAddDlg = true },
                            colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark)
                        ) { Text("+ Record First Expense", fontWeight = FontWeight.Bold) }
                    }
                }
            }
        } else {
            items(filteredExpenses, key = { it.id }) { ex ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
                    border = BorderStroke(1.dp, BmColors.GoldBorder),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Surface(color = BmColors.GoldSoft, shape = RoundedCornerShape(4.dp)) {
                                    Text(ex.category, color = BmColors.Gold, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                                }
                                Text(ex.paymentMode, color = BmColors.TextMuted, fontSize = 10.sp)
                            }
                            Text(ex.title, color = BmColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            if (ex.note.isNotBlank()) Text(ex.note, color = BmColors.TextSecondary, fontSize = 11.5.sp)
                            Text(
                                "${ex.dateIso} ${IstTime.timeShort(ex.createdAtMs)}" +
                                    (if (ex.staffName.isNotBlank()) " · By ${ex.staffName}" else "") +
                                    (if (ex.deviceName.isNotBlank()) " (${ex.deviceName})" else ""),
                                color = BmColors.TextMuted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                        }
                        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(BillingCalc.inr(ex.amount), color = BmColors.GoldBright, fontFamily = FontFamily.Serif, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "Delete",
                                color = BmColors.Danger, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.clickable { vm.deleteExpense(ex.id) }.padding(horizontal = 4.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAddDlg) {
        AddExpenseDialog(
            defaultDate = selectedDate.ifBlank { today },
            onDismiss = { showAddDlg = false },
            onSave = { cat, title, amt, mode, note, date ->
                if (vm.addExpense(cat, title, amt, mode, note, date)) {
                    showAddDlg = false
                }
            }
        )
    }
}

@Composable
private fun ExpenseKpi(label: String, value: String, sub: String, accent: Color, modifier: Modifier) {
    Surface(color = BmColors.BgDeep, border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(8.dp), modifier = modifier) {
        Column(Modifier.padding(8.dp)) {
            Text(label.uppercase(), color = BmColors.TextMuted, fontSize = 8.5.sp, letterSpacing = 0.7.sp)
            Text(value, color = accent, fontFamily = FontFamily.Serif, fontSize = 15.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, color = BmColors.TextSecondary, fontSize = 9.sp, maxLines = 1)
        }
    }
}

@Composable
private fun ExpDayChip(title: String, sub: String, amount: String, active: Boolean, onClick: () -> Unit) {
    Surface(
        color = if (active) BmColors.GoldSoft else BmColors.BgDeep,
        border = BorderStroke(if (active) 1.5.dp else 1.dp, if (active) BmColors.Gold else BmColors.GoldBorder),
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.widthIn(min = 90.dp).clickable(onClick = onClick)
    ) {
        Column(Modifier.padding(8.dp)) {
            Text(title, color = if (active) BmColors.Gold else BmColors.TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            Text(amount, color = BmColors.GoldBright, fontFamily = FontFamily.Serif, fontSize = 15.sp)
            Text(sub, color = BmColors.TextMuted, fontSize = 9.5.sp)
        }
    }
}

@Composable
private fun AddExpenseDialog(
    defaultDate: String,
    onDismiss: () -> Unit,
    onSave: (category: String, title: String, amount: Double, mode: String, note: String, dateIso: String) -> Unit
) {
    var category by remember { mutableStateOf(EXPENSE_CATEGORIES.first()) }
    var title by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("Cash") }
    var note by remember { mutableStateOf("") }

    Dialog(onDismissRequest = onDismiss) {
        Card(
            colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
            border = BorderStroke(1.2.dp, BmColors.GoldBorderStrong),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("Add Daily Expense", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 20.sp)
                Text("Date: $defaultDate", color = BmColors.TextSecondary, fontSize = 11.sp)

                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    EXPENSE_CATEGORIES.forEach { cat ->
                        val sel = category == cat
                        Surface(
                            color = if (sel) BmColors.Gold else BmColors.BgDeep,
                            border = BorderStroke(1.dp, if (sel) BmColors.Gold else BmColors.GoldBorder),
                            shape = RoundedCornerShape(50),
                            modifier = Modifier.clickable { category = cat }
                        ) {
                            Text(cat, color = if (sel) BmColors.TextDark else BmColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                        }
                    }
                }

                OutlinedTextField(title, { title = it }, label = { Text("Item / Expense Title") }, placeholder = { Text("e.g. Paneer 2kg, Gas Cylinder, Water Case") }, singleLine = true, modifier = Modifier.fillMaxWidth(), colors = bmFieldColors())
                OutlinedTextField(amount, { amount = it }, label = { Text("Amount (₹) *") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth(), colors = bmFieldColors())

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("Cash", "UPI", "Card").forEach { m ->
                        val sel = mode == m
                        Surface(
                            color = if (sel) BmColors.Gold else BmColors.BgDeep,
                            border = BorderStroke(1.dp, if (sel) BmColors.Gold else BmColors.GoldBorder),
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier.weight(1f).clickable { mode = m }
                        ) {
                            Text(m, color = if (sel) BmColors.TextDark else BmColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 8.dp))
                        }
                    }
                }

                OutlinedTextField(note, { note = it }, label = { Text("Note / Vendor (Optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth(), colors = bmFieldColors())

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f).height(46.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        border = BorderStroke(1.dp, BmColors.GoldBorder)
                    ) {
                        Text("Cancel", color = BmColors.TextSecondary, fontSize = 12.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    Button(
                        onClick = { onSave(category, title, amount.toDoubleOrNull() ?: 0.0, mode, note, defaultDate) },
                        modifier = Modifier.weight(1.2f).height(46.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark)
                    ) { Text("Save", fontWeight = FontWeight.Bold, fontSize = 12.5.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
    }
}

// ==================== CUSTOM BEVERAGE QUICK-ADD DIALOG ====================
@Composable
fun CustomBeverageDialog(
    onDismiss: () -> Unit,
    onAdd: (name: String, price: Double, qty: Int, saveToMenu: Boolean) -> Unit
) {
    val presets = listOf("Cold Drink", "Mineral Water", "Soda", "Masala Cold Drink", "Lassi", "Chai", "Coffee", "Energy Drink", "Juice")
    var drinkName by remember { mutableStateOf("Cold Drink") }
    var price by remember { mutableStateOf("") }
    var qty by remember { mutableStateOf(1) }
    var saveToMenu by remember { mutableStateOf(false) }

    Dialog(onDismissRequest = onDismiss) {
        Card(
            colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
            border = BorderStroke(1.2.dp, BmColors.GoldBorderStrong),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("Add Beverage / Custom Drink", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 20.sp)
                Text("Cold drinks, water & custom-priced beverages.", color = BmColors.TextSecondary, fontSize = 11.5.sp)

                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    presets.forEach { p ->
                        val sel = drinkName == p
                        Surface(
                            color = if (sel) BmColors.Gold else BmColors.BgDeep,
                            border = BorderStroke(1.dp, if (sel) BmColors.Gold else BmColors.GoldBorder),
                            shape = RoundedCornerShape(50),
                            modifier = Modifier.clickable { drinkName = p }
                        ) {
                            Text(p, color = if (sel) BmColors.TextDark else BmColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp))
                        }
                    }
                }

                OutlinedTextField(drinkName, { drinkName = it }, label = { Text("Drink Name *") }, singleLine = true, modifier = Modifier.fillMaxWidth(), colors = bmFieldColors())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(price, { price = it }, label = { Text("Price (₹) *") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.weight(1f), colors = bmFieldColors())
                    OutlinedTextField(qty.toString(), { qty = (it.toIntOrNull() ?: 1).coerceIn(1, 50) }, label = { Text("Qty") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.width(80.dp), colors = bmFieldColors())
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(10, 20, 25, 30, 40, 45, 50, 60, 80, 100).forEach { p ->
                        Surface(
                            color = BmColors.GoldSoft,
                            border = BorderStroke(1.dp, BmColors.GoldBorder),
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier.clickable { price = p.toString() }
                        ) { Text("₹$p", color = BmColors.GoldBright, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)) }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { saveToMenu = !saveToMenu }) {
                    Checkbox(checked = saveToMenu, onCheckedChange = { saveToMenu = it }, colors = CheckboxDefaults.colors(checkedColor = BmColors.Gold, checkmarkColor = BmColors.TextDark))
                    Text("Also save to Beverages menu", color = BmColors.TextSecondary, fontSize = 12.sp)
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f), border = BorderStroke(1.dp, BmColors.GoldBorder)) {
                        Text("Cancel", color = BmColors.TextSecondary)
                    }
                    Button(
                        onClick = { onAdd(drinkName, price.toDoubleOrNull() ?: 0.0, qty, saveToMenu) },
                        modifier = Modifier.weight(1.3f),
                        colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark)
                    ) { Text("Add to Bill", fontWeight = FontWeight.Bold) }
                }
            }
        }
    }
}

// ==================== FLOOR-ONLY PREPAID TOKEN COMPOSER ====================
@Composable
fun TokenComposerDialog(vm: PosViewModel, onDismiss: () -> Unit) {
    val db by vm.db.collectAsState()
    var search by remember { mutableStateOf("") }
    var items by remember { mutableStateOf<List<OrderLineItem>>(emptyList()) }
    var custPhone by remember { mutableStateOf("") }
    var custName by remember { mutableStateOf("") }
    var paymentMode by remember { mutableStateOf("Cash") }
    var applyGst by remember { mutableStateOf(false) }
    var showCustomDrink by remember { mutableStateOf(false) }
    var manualQtyTarget by remember { mutableStateOf<Triple<String, Int, (Int) -> Unit>?>(null) }

    val totals = BillingCalc.compute(items, 0.0, "flat", applyGst, db.settings)
    val selectedTokIds = remember(items) {
        items.asSequence().filter { it.quantity > 0 }.map { it.menuItemId }.toSet()
    }
    val filteredMenu = remember(db.menuItems, search, selectedTokIds) {
        val q = search.trim().lowercase()
        db.menuItems
            .filter { it.available && (q.isEmpty() || it.name.lowercase().contains(q)) }
            .sortedByDescending { it.id in selectedTokIds }
            .take(30)
    }

    val upiBmp = remember(db.settings.upiId, totals.grandTotal, paymentMode) {
        if (paymentMode == "UPI" && totals.grandTotal > 0) {
            EscPosFormatter.buildUpiUri(db.settings, totals.grandTotal, "Prepaid Token")?.let {
                try { QrEncoder.toBitmap(it, 6) } catch (_: Exception) { null }
            }
        } else null
    }

    fun bump(m: MenuItem, v: MenuVariant, delta: Int) {
        val cur = items.toMutableList()
        val idx = cur.indexOfFirst { it.menuItemId == m.id && it.variantLabel == v.label && it.unitPrice == v.price }
        if (idx >= 0) {
            val q = cur[idx].quantity + delta
            if (q <= 0) cur.removeAt(idx) else cur[idx] = cur[idx].copy(quantity = q)
        } else if (delta > 0) {
            cur.add(OrderLineItem(PosRepository.shortId(), m.id, m.name, v.label, m.diet, v.price, delta))
        }
        items = cur
    }

    fun setExact(m: MenuItem, v: MenuVariant, exactQty: Int) {
        val clamped = exactQty.coerceIn(0, 999)
        val cur = items.toMutableList()
        val idx = cur.indexOfFirst { it.menuItemId == m.id && it.variantLabel == v.label && it.unitPrice == v.price }
        if (idx >= 0) {
            if (clamped <= 0) cur.removeAt(idx) else cur[idx] = cur[idx].copy(quantity = clamped)
        } else if (clamped > 0) {
            cur.add(OrderLineItem(PosRepository.shortId(), m.id, m.name, v.label, m.diet, v.price, clamped))
        }
        items = cur
    }

    Dialog(onDismissRequest = onDismiss) {
        Card(
            colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
            border = BorderStroke(1.3.dp, BmColors.Warn),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().heightIn(max = 680.dp)
        ) {
            Column(Modifier.padding(14.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("New Prepaid Token", color = BmColors.Warn, fontFamily = FontFamily.Serif, fontSize = 21.sp)
                Text("Check/uncheck items, tap any qty to type manually. Prints restaurant name, Token # (PREPAID), dish, time & phone/name.", color = BmColors.TextSecondary, fontSize = 10.5.sp)

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = search,
                        onValueChange = { search = it },
                        placeholder = { Text("Search dish…", color = BmColors.TextMuted, fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        colors = bmFieldColors()
                    )
                    OutlinedButton(
                        onClick = { showCustomDrink = true },
                        border = BorderStroke(1.dp, BmColors.Gold),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                    ) { Text("+ Drink", color = BmColors.Gold, fontSize = 11.5.sp, fontWeight = FontWeight.Bold) }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = {
                            val cur = items.toMutableList()
                            filteredMenu.forEach { m ->
                                if (cur.none { it.menuItemId == m.id } && m.variants.isNotEmpty()) {
                                    val v = m.variants.first()
                                    cur.add(OrderLineItem(PosRepository.shortId(), m.id, m.name, v.label, m.diet, v.price, 1))
                                }
                            }
                            items = cur
                        },
                        modifier = Modifier.weight(1f).height(34.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        border = BorderStroke(1.dp, BmColors.GoldBorder)
                    ) { Text("Select All (${filteredMenu.size})", color = BmColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                    OutlinedButton(
                        onClick = { items = emptyList() },
                        modifier = Modifier.weight(0.8f).height(34.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        border = BorderStroke(1.dp, BmColors.Danger.copy(0.6f))
                    ) { Text("Clear All", color = BmColors.Danger, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                }

                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    filteredMenu.forEach { m ->
                        val isChecked = items.any { it.menuItemId == m.id && it.quantity > 0 }
                        Surface(
                            color = if (isChecked) BmColors.BgCardSelected else BmColors.BgDeep,
                            border = BorderStroke(if (isChecked) 1.3.dp else 1.dp, if (isChecked) BmColors.Warn else BmColors.GoldBorder),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(start = 2.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    Modifier.weight(1f).clickable {
                                        if (isChecked) {
                                            items = items.filterNot { it.menuItemId == m.id }
                                        } else if (m.variants.isNotEmpty()) {
                                            bump(m, m.variants.first(), +1)
                                        }
                                    },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Checkbox(
                                        checked = isChecked,
                                        onCheckedChange = { on ->
                                            if (on) {
                                                if (!isChecked && m.variants.isNotEmpty()) bump(m, m.variants.first(), +1)
                                            } else {
                                                items = items.filterNot { it.menuItemId == m.id }
                                            }
                                        },
                                        colors = CheckboxDefaults.colors(checkedColor = BmColors.Warn, checkmarkColor = BmColors.TextDark),
                                        modifier = Modifier.size(34.dp)
                                    )
                                    DietDot(m.diet)
                                    Text(m.name, color = BmColors.TextPrimary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    m.variants.take(2).forEach { v ->
                                        val qty = items.firstOrNull { it.menuItemId == m.id && it.variantLabel == v.label && it.unitPrice == v.price }?.quantity ?: 0
                                        Surface(
                                            color = if (qty > 0) BmColors.Gold else BmColors.GoldSoft,
                                            shape = RoundedCornerShape(5.dp),
                                            modifier = Modifier.clickable {
                                                if (qty > 0) {
                                                    manualQtyTarget = Triple(m.name, qty) { newQ -> setExact(m, v, newQ) }
                                                } else {
                                                    bump(m, v, +1)
                                                }
                                            }
                                        ) {
                                            Text(
                                                (if (qty > 0) "${qty}× " else "") + (if (v.label == "Regular") "₹${v.price.toInt()}" else "${v.label} ₹${v.price.toInt()}"),
                                                color = if (qty > 0) BmColors.TextDark else BmColors.GoldBright,
                                                fontSize = 10.sp, fontWeight = FontWeight.Bold,
                                                maxLines = 1, softWrap = false,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (items.isNotEmpty()) {
                    HorizontalDivider(color = BmColors.GoldBorder)
                    items.forEach { l ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Surface(
                                    color = BmColors.GoldSoft,
                                    border = BorderStroke(1.dp, BmColors.GoldBorderStrong),
                                    shape = RoundedCornerShape(5.dp),
                                    modifier = Modifier.clickable {
                                        manualQtyTarget = Triple(l.name, l.quantity) { newQ ->
                                            val cur = items.toMutableList()
                                            val i = cur.indexOfFirst { it.lineId == l.lineId }
                                            if (i >= 0) {
                                                if (newQ <= 0) cur.removeAt(i) else cur[i] = cur[i].copy(quantity = newQ.coerceAtMost(999))
                                                items = cur
                                            }
                                        }
                                    }
                                ) {
                                    Text("${l.quantity}×", color = BmColors.Warn, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                                }
                                Text(l.name + if (l.variantLabel != "Regular" && l.variantLabel != "Beverage") " (${l.variantLabel})" else "", color = BmColors.TextPrimary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(BillingCalc.inr(l.unitPrice * l.quantity), color = BmColors.GoldBright, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    "✕",
                                    color = BmColors.Danger, fontSize = 14.sp, fontWeight = FontWeight.ExtraBold,
                                    modifier = Modifier.clickable {
                                        items = items.filterNot { it.lineId == l.lineId }
                                    }.padding(horizontal = 4.dp)
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = BmColors.GoldBorder)

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(custName, { custName = it }, label = { Text("Customer Name (Opt)") }, singleLine = true, modifier = Modifier.weight(1f), colors = bmFieldColors())
                    OutlinedTextField(custPhone, { custPhone = it }, label = { Text("Mobile No. (Opt)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), singleLine = true, modifier = Modifier.weight(1f), colors = bmFieldColors())
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { applyGst = !applyGst }) {
                        Checkbox(checked = applyGst, onCheckedChange = { applyGst = it }, colors = CheckboxDefaults.colors(checkedColor = BmColors.Gold, checkmarkColor = BmColors.TextDark))
                        Text("GST (${if (applyGst) "ON" else "OFF"})", color = BmColors.TextSecondary, fontSize = 11.5.sp)
                    }
                    Text("Total: ${BillingCalc.inr(totals.grandTotal)}", color = BmColors.GoldBright, fontFamily = FontFamily.Serif, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("Cash", "UPI", "Card").forEach { m ->
                        val sel = paymentMode == m
                        Surface(
                            color = if (sel) BmColors.Gold else BmColors.BgDeep,
                            border = BorderStroke(1.dp, if (sel) BmColors.Gold else BmColors.GoldBorder),
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier.weight(1f).clickable { paymentMode = m }
                        ) {
                            Text(m, color = if (sel) BmColors.TextDark else BmColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 8.dp))
                        }
                    }
                }

                if (upiBmp != null) {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        Image(upiBmp.asImageBitmap(), "Token UPI QR", Modifier.size(160.dp).background(Color.White, RoundedCornerShape(8.dp)).padding(6.dp))
                        Text("${db.settings.upiId} · Scan to pay ${BillingCalc.inr(totals.grandTotal)}", color = BmColors.TextSecondary, fontSize = 10.5.sp)
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(0.9f).height(44.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                        border = BorderStroke(1.dp, BmColors.GoldBorder)
                    ) {
                        Text("Close", color = BmColors.TextSecondary, fontSize = 11.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = { vm.issuePrepaidToken(items, custPhone, custName, paymentMode, applyGst, shouldPrint = false) },
                        modifier = Modifier.weight(1f).height(44.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                        border = BorderStroke(1.dp, BmColors.Ok)
                    ) { Text("Save Only", color = BmColors.Ok, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                    Button(
                        onClick = { vm.issuePrepaidToken(items, custPhone, custName, paymentMode, applyGst, shouldPrint = true) },
                        modifier = Modifier.weight(1.2f).height(44.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = BmColors.Warn, contentColor = BmColors.TextDark)
                    ) { Text("Print Token", fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
    }

    if (showCustomDrink) {
        CustomBeverageDialog(
            onDismiss = { showCustomDrink = false },
            onAdd = { dName, dPrice, dQty, _ ->
                if (dName.isNotBlank() && dPrice > 0) {
                    val cur = items.toMutableList()
                    cur.add(OrderLineItem(PosRepository.shortId(), "custom-bev-${PosRepository.shortId()}", dName, "Beverage", "veg", dPrice, dQty))
                    items = cur
                    showCustomDrink = false
                }
            }
        )
    }

    manualQtyTarget?.let { (label, curQty, onSet) ->
        ManualQtyDialog(
            itemName = label,
            currentQty = curQty,
            onDismiss = { manualQtyTarget = null },
            onConfirm = { newQ ->
                onSet(newQ)
                manualQtyTarget = null
            }
        )
    }
}
