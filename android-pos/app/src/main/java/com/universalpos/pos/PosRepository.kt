package com.universalpos.pos

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

data class LocalDb(
    var settings: RestaurantSettings = RestaurantSettings(),
    var spaces: List<DiningSpace> = emptyList(),
    var categories: List<MenuCategory> = emptyList(),
    var menuItems: MutableList<MenuItem> = mutableListOf(),
    var activeOrders: MutableList<OrderRecord> = mutableListOf(),
    var bills: MutableList<BillRecord> = mutableListOf(),
    var bookings: MutableList<BookingRecord> = mutableListOf(),
    var expenses: MutableList<ExpenseRecord> = mutableListOf(),
    var staff: MutableList<StaffMember> = mutableListOf(),
    var attendance: MutableMap<String, String> = mutableMapOf(),
    var attendanceUpdatedAt: MutableMap<String, Long> = mutableMapOf(),
    var staffAdvances: MutableList<StaffAdvanceRecord> = mutableListOf(),
    var deletedOrderIds: MutableMap<String, Long> = mutableMapOf(), // tombstone map prevents cleared/cancelled orders from coming back!
    var loggedDevices: MutableList<LoggedDeviceRecord> = mutableListOf(),
    var tableModes: MutableMap<String, String> = mutableMapOf(),
    var tableModeUpdatedAt: MutableMap<String, Long> = mutableMapOf(),
    var counterBalances: MutableMap<String, CounterBalanceRecord> = mutableMapOf(),
    var pendingQrOrders: MutableList<PendingQrOrder> = mutableListOf(),
    var catalogUpdatedAt: Long = 0L,
    var upiUpdatedAt: Long = 0L,
    var nextBillNumber: Int = 1001,
    var nextOrderToken: Int = 1,
    var nextKotNumber: Int = 1,
    var lastResetDate: String = IstTime.todayIso()
)

class PosRepository(private val context: Context) {
    private val dbFile = File(context.filesDir, "restaurant_pos_db.json")
    private val backupDir = File(context.filesDir, "backups").apply { mkdirs() }

    @Synchronized
    fun load(): LocalDb {
        if (dbFile.exists()) {
            try {
                val parsed = parseDb(dbFile.readText(Charsets.UTF_8))
                if (parsed.spaces.isNotEmpty() && parsed.menuItems.isNotEmpty()) {
                    ensureDefaultsAndMigrations(parsed)
                    ensureDailyTokenReset(parsed)
                    return parsed
                }
            } catch (_: Exception) {
                dbFile.copyTo(File(backupDir, "corrupt-${System.currentTimeMillis()}.json"), overwrite = true)
            }
        }
        val seeded = seedFromAssets()
        ensureDefaultsAndMigrations(seeded)
        save(seeded)
        return seeded
    }

    @Synchronized
    fun save(db: LocalDb) {
        ensureDefaultsAndMigrations(db)
        ensureDailyTokenReset(db)
        val json = serializeDb(db).toString(2)
        val tmp = File(context.filesDir, "restaurant_pos_db.json.tmp")
        tmp.writeText(json, Charsets.UTF_8)
        tmp.renameTo(dbFile)
        val dailyBackup = File(backupDir, "db-${IstTime.todayIso()}.json")
        if (!dailyBackup.exists()) dailyBackup.writeText(json, Charsets.UTF_8)
    }

    @Synchronized
    fun serializeDbString(db: LocalDb, includeCatalog: Boolean = true): String = serializeDb(db, includeCatalog).toString()

    fun parseDbString(raw: String): LocalDb {
        val parsed = parseDb(raw)
        ensureDefaultsAndMigrations(parsed)
        return parsed
    }

    /**
     * Conflict-free merge for multi-phone Wi-Fi / HTTPS sync.
     * - Bills: union by id (never drops settled bills!).
     * - Active orders: latest updatedAtMs wins; drops any order whose id is already settled.
     * - Bookings: union by id; prefers terminal status (cancelled/completed) or seated > confirmed.
     * - Expenses: union by id.
     * - Menu items & categories: union by id (local edits kept if same id).
     * - Table group modes: merges map keys.
     * - Counters: max across both devices.
     */
    @Synchronized
    fun mergeDatabases(local: LocalDb, remote: LocalDb): LocalDb {
        val mergedBillsMap = LinkedHashMap<String, BillRecord>()
        local.bills.forEach { mergedBillsMap[it.id] = it }
        remote.bills.forEach { rb ->
            val lb = mergedBillsMap[rb.id]
            if (lb == null) {
                mergedBillsMap[rb.id] = rb
            } else if (lb.status != "cancelled" && rb.status == "cancelled") {
                mergedBillsMap[rb.id] = rb
            } else {
                var updated = lb
                // Adopt server-reassigned unique BillNumber / TokenNumber (always strictly higher)
                if (rb.billNumber > updated.billNumber || rb.tokenNumber > updated.tokenNumber) {
                    val newBillNo = maxOf(updated.billNumber, rb.billNumber)
                    val newTokNo = maxOf(updated.tokenNumber, rb.tokenNumber)
                    updated = updated.copy(
                        billNumber = newBillNo,
                        invoiceNo = if (rb.billNumber > updated.billNumber) rb.invoiceNo else updated.invoiceNo,
                        tokenNumber = newTokNo,
                        spaceName = if (rb.tokenNumber > updated.tokenNumber) rb.spaceName else updated.spaceName
                    )
                }
                if (rb.tokenStatusUpdatedAtMs > updated.tokenStatusUpdatedAtMs) {
                    updated = updated.copy(
                        tokenStatus = rb.tokenStatus,
                        tokenStatusUpdatedAtMs = rb.tokenStatusUpdatedAtMs
                    )
                }
                mergedBillsMap[rb.id] = updated
            }
        }
        val mergedBills = mergedBillsMap.values.sortedByDescending { it.settledAtMs }.toMutableList()
        val settledOrderIds = mergedBills.map { it.id }.toSet()

        // Tombstones: union cleared/cancelled order IDs (max timestamp; prune older than 7 days)
        val pruneBefore = System.currentTimeMillis() - 7L * 86_400_000L
        val mergedDeleted = LinkedHashMap<String, Long>()
        (local.deletedOrderIds.entries + remote.deletedOrderIds.entries).forEach { (id, ts) ->
            if (ts < pruneBefore) return@forEach
            val prev = mergedDeleted[id]
            if (prev == null || ts > prev) mergedDeleted[id] = ts
        }

        val mergedOrdersMap = LinkedHashMap<String, OrderRecord>()
        (local.activeOrders + remote.activeOrders).forEach { ord ->
            if (ord.id in settledOrderIds) return@forEach
            val delTs = mergedDeleted[ord.id]
            if (delTs != null && ord.updatedAtMs <= delTs) return@forEach
            val prev = mergedOrdersMap[ord.id]
            if (prev == null || ord.updatedAtMs > prev.updatedAtMs) {
                mergedOrdersMap[ord.id] = ord
            }
        }
        val mergedOrders = mergedOrdersMap.values.sortedBy { it.createdAtMs }.toMutableList()

        fun bookingRank(status: String) = when (status.lowercase()) {
            "cancelled" -> 4
            "completed" -> 3
            "seated" -> 2
            else -> 1
        }
        val mergedBookingsMap = LinkedHashMap<String, BookingRecord>()
        (local.bookings + remote.bookings).forEach { bk ->
            val prev = mergedBookingsMap[bk.id]
            if (prev == null || bookingRank(bk.status) > bookingRank(prev.status)) {
                mergedBookingsMap[bk.id] = bk
            }
        }
        val mergedBookings = mergedBookingsMap.values.sortedByDescending { it.createdAtMs }.toMutableList()

        val mergedExpensesMap = LinkedHashMap<String, ExpenseRecord>()
        (local.expenses + remote.expenses).forEach { ex ->
            mergedExpensesMap[ex.id] = ex
        }
        val mergedExpenses = mergedExpensesMap.values.sortedByDescending { it.createdAtMs }.toMutableList()

        // Staff, Attendance & Staff Advances
        val mergedStaffMap = LinkedHashMap<String, StaffMember>()
        local.staff.forEach { mergedStaffMap[it.id] = it }
        remote.staff.forEach { st -> mergedStaffMap.putIfAbsent(st.id, st) }
        val mergedStaff = mergedStaffMap.values.sortedBy { it.createdAtMs }.toMutableList()

        // Attendance: Last-Write-Wins per key using attendanceUpdatedAt (supports cycling & blank clears!)
        val mergedAttendance = LinkedHashMap<String, String>()
        val mergedAttTs = LinkedHashMap<String, Long>()
        mergedAttendance.putAll(local.attendance)
        mergedAttTs.putAll(local.attendanceUpdatedAt)
        val allAttKeys = LinkedHashSet<String>()
        allAttKeys.addAll(local.attendance.keys)
        allAttKeys.addAll(remote.attendance.keys)
        allAttKeys.addAll(remote.attendanceUpdatedAt.keys)
        for (k in allAttKeys) {
            val rHasTs = remote.attendanceUpdatedAt.containsKey(k)
            val lHasTs = mergedAttTs.containsKey(k)
            val rTs = remote.attendanceUpdatedAt[k] ?: 0L
            val lTs = mergedAttTs[k] ?: -1L
            val rVal = remote.attendance[k].orEmpty()
            val lVal = mergedAttendance[k].orEmpty()

            if (rHasTs && (!lHasTs || rTs > lTs)) {
                if (rVal.isBlank()) mergedAttendance.remove(k) else mergedAttendance[k] = rVal
                mergedAttTs[k] = rTs
            } else if (!lHasTs && lVal.isBlank() && rVal.isNotBlank()) {
                mergedAttendance[k] = rVal
            }
        }

        val mergedAdvMap = LinkedHashMap<String, StaffAdvanceRecord>()
        (local.staffAdvances + remote.staffAdvances).forEach { ad -> mergedAdvMap[ad.id] = ad }
        val mergedAdv = mergedAdvMap.values.sortedByDescending { it.createdAtMs }.toMutableList()

        // Logged-In Devices: latest lastSeenMs wins per deviceKey
        val mergedDevMap = LinkedHashMap<String, LoggedDeviceRecord>()
        (local.loggedDevices + remote.loggedDevices).forEach { d ->
            val key = d.deviceKey.ifBlank { "${d.deviceName}|${d.staffName}" }
            val prev = mergedDevMap[key]
            if (prev == null || d.lastSeenMs > prev.lastSeenMs) mergedDevMap[key] = d.copy(deviceKey = key)
        }
        val mergedDevices = mergedDevMap.values.sortedByDescending { it.lastSeenMs }.toMutableList()

        // Authoritative Menu, Prices, Categories & Tables (Spaces) sync via catalogUpdatedAt (Last-Write-Wins)
        val useRemoteCatalog = remote.catalogUpdatedAt > local.catalogUpdatedAt &&
            remote.menuItems.isNotEmpty()
        val mergedCats: List<MenuCategory>
        val mergedMenu: MutableList<MenuItem>
        val mergedSpaces: List<DiningSpace>
        val mergedCatalogTs: Long
        if (useRemoteCatalog) {
            mergedCats = remote.categories.sortedBy { it.sortOrder }
            mergedMenu = remote.menuItems.toMutableList()
            mergedSpaces = if (remote.spaces.isNotEmpty()) remote.spaces else local.spaces
            mergedCatalogTs = remote.catalogUpdatedAt
        } else {
            val mergedCatsMap = LinkedHashMap<String, MenuCategory>()
            local.categories.forEach { mergedCatsMap[it.id] = it }
            remote.categories.forEach { c -> mergedCatsMap.putIfAbsent(c.id, c) }
            mergedCats = mergedCatsMap.values.sortedBy { it.sortOrder }

            val mergedMenuMap = LinkedHashMap<String, MenuItem>()
            local.menuItems.forEach { mergedMenuMap[it.id] = it }
            remote.menuItems.forEach { m -> mergedMenuMap.putIfAbsent(m.id, m) }
            mergedMenu = mergedMenuMap.values.toMutableList()

            mergedSpaces = if (local.spaces.isNotEmpty()) local.spaces else remote.spaces
            mergedCatalogTs = maxOf(local.catalogUpdatedAt, remote.catalogUpdatedAt)
        }

        // Pending QR Orders: latest updatedAtMs wins (keep last 24h)
        val qrPrune = System.currentTimeMillis() - 86_400_000L
        val mergedQrMap = LinkedHashMap<String, PendingQrOrder>()
        (local.pendingQrOrders + remote.pendingQrOrders).forEach { q ->
            if (q.id.isBlank() || (q.status != "pending" && q.updatedAtMs < qrPrune)) return@forEach
            val prev = mergedQrMap[q.id]
            if (prev == null || q.updatedAtMs > prev.updatedAtMs) mergedQrMap[q.id] = q
        }
        val mergedQrOrders = mergedQrMap.values.sortedByDescending { it.createdAtMs }.take(60).toMutableList()

        // Counter closing balances: Last-Write-Wins by updatedAtMs
        val mergedBalances = LinkedHashMap<String, CounterBalanceRecord>()
        mergedBalances.putAll(local.counterBalances)
        remote.counterBalances.forEach { (k, rb) ->
            val prev = mergedBalances[k]
            if (prev == null || rb.updatedAtMs > prev.updatedAtMs) mergedBalances[k] = rb
        }

        // Table grouping modes: Last-Write-Wins using tableModeUpdatedAt timestamp!
        val mergedModes = LinkedHashMap<String, String>()
        val mergedModeTs = LinkedHashMap<String, Long>()
        mergedModes.putAll(local.tableModes)
        mergedModeTs.putAll(local.tableModeUpdatedAt)
        remote.tableModes.forEach { (k, remoteMode) ->
            val rTs = remote.tableModeUpdatedAt[k] ?: 0L
            val lTs = mergedModeTs[k] ?: -1L
            if (!mergedModes.containsKey(k) || rTs > lTs) {
                mergedModes[k] = remoteMode
                mergedModeTs[k] = rTs
            }
        }

        val maxBillNo = maxOf(
            local.nextBillNumber,
            remote.nextBillNumber,
            (mergedBills.maxOfOrNull { it.billNumber } ?: 1000) + 1
        )

        // Pull Master-controlled restaurant, receipt, GST & sync-interval settings from PC Master,
        // while preserving this phone's own Bluetooth printer and Wi-Fi / 4G / Peer URLs.
        // UPI ID & payee name ONLY update when PC Master explicitly clicked "Push UPI to Phones" (upiUpdatedAt)!
        val rs = remote.settings
        val ls = local.settings
        val syncedInterval = rs.syncIntervalSeconds.coerceIn(5, 300)
        val useRemoteUpi = remote.upiUpdatedAt > local.upiUpdatedAt && rs.upiId.contains("@")
        val mergedUpiTs = maxOf(local.upiUpdatedAt, remote.upiUpdatedAt)
        val mergedSettings = ls.copy(
            name = rs.name.ifBlank { ls.name },
            hindiName = rs.hindiName.ifBlank { ls.hindiName },
            tagline = rs.tagline,
            address = rs.address,
            plusCode = rs.plusCode,
            phone = rs.phone,
            fssai = rs.fssai,
            gstin = rs.gstin,
            gstEnabledByDefault = rs.gstEnabledByDefault,
            cgstPercent = rs.cgstPercent,
            sgstPercent = rs.sgstPercent,
            autoRoundOff = rs.autoRoundOff,
            upiId = if (useRemoteUpi) rs.upiId else ls.upiId,
            upiPayeeName = if (useRemoteUpi) rs.upiPayeeName.ifBlank { ls.upiPayeeName } else ls.upiPayeeName,
            cabinHourlyRate = if (rs.cabinHourlyRate > 0.0) rs.cabinHourlyRate else ls.cabinHourlyRate,
            receiptFooter = rs.receiptFooter,
            receiptSubFooter = rs.receiptSubFooter,
            syncIntervalSeconds = syncedInterval
        )

        val result = LocalDb(
            settings = mergedSettings,
            spaces = mergedSpaces.ifEmpty { defaultSpaces(mergedSettings.cabinHourlyRate) },
            categories = mergedCats,
            menuItems = mergedMenu,
            activeOrders = mergedOrders,
            bills = mergedBills,
            bookings = mergedBookings,
            expenses = mergedExpenses,
            staff = mergedStaff,
            attendance = mergedAttendance,
            attendanceUpdatedAt = mergedAttTs,
            staffAdvances = mergedAdv,
            deletedOrderIds = mergedDeleted,
            loggedDevices = mergedDevices,
            tableModes = mergedModes,
            tableModeUpdatedAt = mergedModeTs,
            counterBalances = mergedBalances,
            pendingQrOrders = mergedQrOrders,
            catalogUpdatedAt = mergedCatalogTs,
            upiUpdatedAt = mergedUpiTs,
            nextBillNumber = maxBillNo,
            nextOrderToken = maxOf(local.nextOrderToken, remote.nextOrderToken),
            nextKotNumber = maxOf(local.nextKotNumber, remote.nextKotNumber),
            lastResetDate = maxOf(local.lastResetDate, remote.lastResetDate)
        )
        ensureDefaultsAndMigrations(result)
        return result
    }

    fun exportJsonFile(db: LocalDb): File {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val file = File(dir, "restaurant-pos-backup-${IstTime.todayIso()}.json")
        file.writeText(serializeDb(db, includeCatalog = true).toString(2), Charsets.UTF_8)
        return file
    }

    fun exportLedgerCsvFile(db: LocalDb, monthYm: String, selectedDate: String = ""): File {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val tag = selectedDate.ifBlank { monthYm }
        val file = File(dir, "restaurant-pos-ledger-$tag.csv")
        val validDays = IstTime.daysInMonthIso(monthYm).map { it.first }.toSet()
        val rows = db.bills
            .filter { validDays.contains(IstTime.dateIso(it.settledAtMs)) }
            .filter { selectedDate.isBlank() || IstTime.dateIso(it.settledAtMs) == selectedDate }
            .sortedBy { it.billNumber }

        val sb = StringBuilder()
        sb.appendLine("BillNo,Invoice,Date(IST),Time,Area,Customer,Mobile,StaffName,DeviceName,Items,Subtotal,Discount,GST,RoundOff,Mode,Cash,UPI,Card,BillAmount,RunningTotal,Status,CancelReason")
        var running = 0.0
        fun esc(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
        for (b in rows) {
            val paid = b.status == "paid"
            if (paid) running += b.grandTotal
            val cash = if (paid) (if (b.paymentMode == "Split") b.cashPaid else if (b.paymentMode == "Cash") b.grandTotal else 0.0) else 0.0
            val upi = if (paid) (if (b.paymentMode == "Split") b.upiPaid else if (b.paymentMode == "UPI") b.grandTotal else 0.0) else 0.0
            val card = if (paid) (if (b.paymentMode == "Split") b.cardPaid else if (b.paymentMode == "Card") b.grandTotal else 0.0) else 0.0
            val f = { v: Double -> String.format(Locale.US, "%.2f", v) }
            sb.appendLine("${b.billNumber},${b.invoiceNo},${IstTime.dateIso(b.settledAtMs)},${IstTime.time24(b.settledAtMs)},${esc(b.spaceName)},${esc(b.customerName)},${esc(b.customerPhone)},${esc(b.staffName)},${esc(b.deviceName)},${b.items.sumOf { it.quantity }},${f(b.subtotal)},${f(b.discountAmount)},${f(b.cgstAmount + b.sgstAmount)},${f(b.roundOff)},${b.paymentMode},${f(cash)},${f(upi)},${f(card)},${f(b.grandTotal)},${f(running)},${b.status},${esc(b.cancelReason)}")
        }
        file.writeText(sb.toString(), Charsets.UTF_8)
        return file
    }

    fun exportExpensesCsvFile(db: LocalDb, monthYm: String, selectedDate: String = ""): File {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val tag = selectedDate.ifBlank { monthYm }
        val file = File(dir, "restaurant-pos-expenses-$tag.csv")
        val validDays = IstTime.daysInMonthIso(monthYm).map { it.first }.toSet()
        val rows = db.expenses
            .filter { validDays.contains(it.dateIso) }
            .filter { selectedDate.isBlank() || it.dateIso == selectedDate }
            .sortedBy { it.createdAtMs }

        val sb = StringBuilder()
        sb.appendLine("Date(IST),Time,Category,Title,Amount,Mode,StaffName,DeviceName,Note")
        fun esc(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
        for (ex in rows) {
            sb.appendLine("${ex.dateIso},${IstTime.time24(ex.createdAtMs)},${esc(ex.category)},${esc(ex.title)},${String.format(Locale.US, "%.2f", ex.amount)},${ex.paymentMode},${esc(ex.staffName)},${esc(ex.deviceName)},${esc(ex.note)}")
        }
        file.writeText(sb.toString(), Charsets.UTF_8)
        return file
    }

    private fun ensureDefaultsAndMigrations(db: LocalDb) {
        // Only seed default spaces if none exist yet (never overwrite tables synced from PC Master!)
        if (db.spaces.isEmpty()) {
            db.spaces = defaultSpaces(db.settings.cabinHourlyRate)
        }

        // Only run one-time starter drinks & category migration when catalog has NOT been pushed by PC Master
        if (db.catalogUpdatedAt > 0L && db.categories.isNotEmpty()) {
            return
        }

        // Ensure Beverages category & starter items exist (safe migration for v1.1 DBs!)
        if (db.categories.none { it.id == "cat-beverages" }) {
            val nextSort = (db.categories.maxOfOrNull { it.sortOrder } ?: 0) + 1
            db.categories = db.categories + MenuCategory("cat-beverages", "Beverages", "Generic", nextSort)
        }
        val starterDrinks = listOf(
            MenuItem("bm-bev-water", "cat-beverages", "Mineral Water (1L)", "Packaged drinking water", "veg", true, listOf(MenuVariant("bm-bev-w1", "Regular", 20.0)), "Cold Drinks"),
            MenuItem("bm-bev-cd250", "cat-beverages", "Cold Drink (250ml)", "Chilled soft drink", "veg", true, listOf(MenuVariant("bm-bev-c1", "Regular", 25.0)), "Cold Drinks"),
            MenuItem("bm-bev-cd750", "cat-beverages", "Cold Drink (750ml)", "Family bottle", "veg", true, listOf(MenuVariant("bm-bev-c2", "Regular", 45.0)), "Cold Drinks"),
            MenuItem("bm-bev-masala", "cat-beverages", "Masala Cold Drink", "Spiced chilled soda", "veg", true, listOf(MenuVariant("bm-bev-m1", "Regular", 40.0)), "Cold Drinks"),
            MenuItem("bm-bev-soda", "cat-beverages", "Fresh Lime Soda", "Sweet / Salted", "veg", true, listOf(MenuVariant("bm-bev-s1", "Regular", 35.0)), "Cold Drinks"),
            MenuItem("bm-bev-lassi", "cat-beverages", "Sweet Lassi", "Creamy Punjabi lassi", "veg", true, listOf(MenuVariant("bm-bev-l1", "Regular", 45.0)), "Tea & Lassi"),
            MenuItem("bm-bev-chai", "cat-beverages", "Special Chai / Tea", "Hot milk tea", "veg", true, listOf(MenuVariant("bm-bev-t1", "Regular", 15.0)), "Tea & Lassi"),
            MenuItem("bm-bev-coffee", "cat-beverages", "Hot Coffee", "Classic milk coffee", "veg", true, listOf(MenuVariant("bm-bev-cf1", "Regular", 30.0)), "Tea & Lassi")
        )
        starterDrinks.forEach { d ->
            if (db.menuItems.none { it.id == d.id }) db.menuItems.add(d)
        }

        // Migrate cleanly to the 12 generic categories matching PC Master v2.1+
        val genericCats = listOf(
            MenuCategory("cat-thali", "Thali", "Generic", 1),
            MenuCategory("cat-rice", "Rice", "Generic", 2),
            MenuCategory("cat-breads", "Breads", "Generic", 3),
            MenuCategory("cat-chicken", "Chicken", "Generic", 4),
            MenuCategory("cat-paneer", "Paneer", "Generic", 5),
            MenuCategory("cat-mutton", "Mutton", "Generic", 6),
            MenuCategory("cat-egg", "Egg", "Generic", 7),
            MenuCategory("cat-mushroom", "Mushroom", "Generic", 8),
            MenuCategory("cat-dal-sabji", "Dal & Sabji", "Generic", 9),
            MenuCategory("cat-snacks-chinese", "Snacks & Chinese", "Generic", 10),
            MenuCategory("cat-salad", "Salad", "Generic", 11),
            MenuCategory("cat-beverages", "Beverages", "Generic", 12)
        )
        val genericIds = genericCats.map { it.id }.toSet()
        val legacyIds = setOf(
            "cat-thali-veg", "cat-thali-nonveg", "cat-combo", "cat-kebabs", "cat-snacks", "cat-salad",
            "cat-roll", "cat-chowmin", "cat-munchurian", "cat-chilli", "cat-paneer", "cat-chicken",
            "cat-mutton", "cat-mushroom", "cat-eggs", "cat-dal", "cat-sabji", "cat-biryani", "cat-rice",
            "cat-roti", "cat-naan", "cat-paratha", "cat-beverages", "cat-hot-beverages"
        )
        val teaRegex = Regex("""\b(chai|tea)\b""", RegexOption.IGNORE_CASE)
        val comboRegex = Regex("""\bcombo\b""", RegexOption.IGNORE_CASE)

        fun classifyGeneric(m: MenuItem): Pair<String, String> {
            val n = m.name.trim()
            val nl = n.lowercase()
            val old = m.categoryId.lowercase()
            fun has(kw: String) = nl.contains(kw)

            if (old == "cat-combo" || n.contains('+') || comboRegex.containsMatchIn(nl)) return "cat-snacks-chinese" to "Combos"
            if (old == "cat-beverages" || old == "cat-hot-beverages" ||
                has("water") || has("cold drink") || has("soda") || has("lassi") || teaRegex.containsMatchIn(nl) || has("coffee") || has("juice") || has("energy drink")
            ) {
                val sub = if (has("lassi") || teaRegex.containsMatchIn(nl) || has("coffee")) "Tea & Lassi" else "Cold Drinks"
                return "cat-beverages" to sub
            }
            if (old == "cat-salad" || has("salad")) return "cat-salad" to "Salad"
            if (has("thali")) return "cat-thali" to (if (m.diet == "veg") "Veg Thali" else "Non-Veg Thali")
            if (old == "cat-biryani" || old == "cat-rice" || has("rice") || has("briyani") || has("biryani") || has("pulao")) {
                return when {
                    has("briyani") || has("biryani") -> "cat-rice" to "Biryani"
                    has("fry rice") || has("fried rice") -> "cat-rice" to "Fried Rice"
                    else -> "cat-rice" to "Rice"
                }
            }
            if (old == "cat-roti" || old == "cat-naan" || old == "cat-paratha" || old == "cat-breads" || has("roti") || has("naan") || has("paratha") || has("kulcha")) {
                return when {
                    has("naan") -> "cat-breads" to "Naan"
                    has("paratha") || has("kulcha") -> "cat-breads" to "Paratha"
                    else -> "cat-breads" to "Roti"
                }
            }
            if (old == "cat-mutton" || has("mutton")) return "cat-mutton" to "Mutton"
            if (has("chicken") || has("murg") || has("leg patiala") || has("malai tikka") || old == "cat-chicken") {
                return when {
                    has("roll") -> "cat-chicken" to "Rolls"
                    has("chowmin") || has("noodle") -> "cat-chicken" to "Chowmin"
                    has("chilli") || has("munchurian") || has("manchurian") -> "cat-chicken" to "Chinese"
                    has("tanduri") || has("tikka") || has("kabab") || has("patiala") -> "cat-chicken" to "Kebabs"
                    has("pakora") || has("lolipop") || has("lollipop") -> "cat-chicken" to "Snacks"
                    else -> "cat-chicken" to "Curries"
                }
            }
            if (has("mushroom") || has("babycorn") || has("baby corn") || old == "cat-mushroom") {
                return if (has("chilli") || has("munchurian") || has("manchurian")) "cat-mushroom" to "Chinese" else "cat-mushroom" to "Curries"
            }
            if (has("dal") || old == "cat-dal") return "cat-dal-sabji" to "Dal"
            if (has("sabji") || has("mix. veg") || has("mix veg") || has("bhujiya") || old == "cat-sabji") return "cat-dal-sabji" to "Sabji"
            if (has("paneer") || old == "cat-paneer") {
                return when {
                    has("roll") -> "cat-paneer" to "Rolls"
                    has("chowmin") || has("noodle") -> "cat-paneer" to "Chowmin"
                    has("chilli") || has("munchurian") || has("manchurian") -> "cat-paneer" to "Chinese"
                    has("tikka") || has("kabab") -> "cat-paneer" to "Kebabs"
                    has("pakora") -> "cat-paneer" to "Snacks"
                    else -> "cat-paneer" to "Curries"
                }
            }
            if (has("egg") || has("omelette") || old == "cat-eggs" || old == "cat-egg") {
                return when {
                    has("roll") -> "cat-egg" to "Rolls"
                    has("chowmin") || has("noodle") -> "cat-egg" to "Chowmin"
                    has("curry") || has("do pyaja") -> "cat-egg" to "Curries"
                    else -> "cat-egg" to "Egg"
                }
            }
            if (has("pakora") || has("lolipop") || has("lollipop")) return "cat-snacks-chinese" to "Snacks"
            if (has("chowmin") || has("noodle")) return "cat-snacks-chinese" to "Chowmin"
            if (has("munchurian") || has("manchurian") || has("chilli")) return "cat-snacks-chinese" to "Chinese"
            if (old in genericIds) return m.categoryId to m.subCategory
            return "cat-snacks-chinese" to "Snacks"
        }

        val customCatIds = db.categories.filter { it.id !in legacyIds && it.id !in genericIds }.map { it.id }.toSet()
        for (i in db.menuItems.indices) {
            val m = db.menuItems[i]
            if (m.categoryId in legacyIds || m.categoryId.isBlank() || (m.categoryId !in genericIds && m.categoryId !in customCatIds)) {
                val (newCat, subCat) = classifyGeneric(m)
                db.menuItems[i] = m.copy(categoryId = newCat, subCategory = m.subCategory.ifBlank { subCat })
            } else if (m.categoryId in genericIds && m.subCategory.isBlank()) {
                val (_, subCat) = classifyGeneric(m)
                db.menuItems[i] = m.copy(subCategory = subCat)
            }
        }
        val customCats = db.categories.filter { c -> c.id !in legacyIds && c.id !in genericIds }
        db.categories = genericCats + customCats.mapIndexed { idx, c -> c.copy(sortOrder = genericCats.size + idx + 1) }
    }

    private fun ensureDailyTokenReset(db: LocalDb) {
        val today = IstTime.todayIso()
        if (db.lastResetDate != today) {
            db.lastResetDate = today
            if (db.activeOrders.isEmpty()) {
                db.nextOrderToken = 1
                db.nextKotNumber = 1
            }
        }
    }

    private fun seedFromAssets(): LocalDb {
        val raw = context.assets.open("menu_seed.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = JSONObject(raw)
        val spacesList = mutableListOf<DiningSpace>()
        root.optJSONArray("spaces")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.optString("id", "")
                if (id.isNotBlank()) {
                    spacesList.add(
                        DiningSpace(
                            id = id,
                            code = o.optString("code", id),
                            name = o.optString("name", id),
                            type = o.optString("type", "table"),
                            capacity = o.optInt("capacity", 4),
                            cabinCharge = o.optDouble("cabinCharge", 0.0),
                            description = o.optString("description", "")
                        )
                    )
                }
            }
        }
        val cats = mutableListOf<MenuCategory>()
        val cArr = root.getJSONArray("categories")
        for (i in 0 until cArr.length()) {
            val o = cArr.getJSONObject(i)
            cats.add(MenuCategory(o.getString("id"), o.getString("name"), o.optString("group", "Mains"), o.optInt("sortOrder", i)))
        }
        val items = mutableListOf<MenuItem>()
        val mArr = root.getJSONArray("menuItems")
        for (i in 0 until mArr.length()) {
            val o = mArr.getJSONObject(i)
            val vars = mutableListOf<MenuVariant>()
            val vArr = o.getJSONArray("variants")
            for (j in 0 until vArr.length()) {
                val v = vArr.getJSONObject(j)
                vars.add(MenuVariant(v.getString("id"), v.getString("label"), v.getDouble("price")))
            }
            items.add(
                MenuItem(
                    id = o.getString("id"),
                    categoryId = o.getString("categoryId"),
                    name = o.getString("name"),
                    description = o.optString("description", ""),
                    diet = o.optString("diet", "veg"),
                    available = o.optBoolean("available", true),
                    variants = vars
                )
            )
        }
        return LocalDb(
            settings = RestaurantSettings(),
            spaces = defaultSpaces(300.0),
            categories = cats.sortedBy { it.sortOrder },
            menuItems = items,
            lastResetDate = IstTime.todayIso()
        )
    }

    companion object {
        fun defaultSpaces(cabinRate: Double): List<DiningSpace> = listOf(
            DiningSpace("C1", "C1", "Cabin 1", "cabin", 6, cabinRate, "Private Dining Cabin (₹${cabinRate.toInt()}/hr)"),
            DiningSpace("C2", "C2", "Cabin 2", "cabin", 6, cabinRate, "Private Dining Cabin (₹${cabinRate.toInt()}/hr)"),
            DiningSpace("T1", "T1", "Table 1", "table", 4, 0.0, "Shared Open Table (Up to 4)"),
            DiningSpace("T2", "T2", "Table 2", "table", 4, 0.0, "Shared Open Table (Up to 4)"),
            DiningSpace("T3", "T3", "Table 3", "table", 4, 0.0, "Shared Open Table (Up to 4)"),
            DiningSpace("T4", "T4", "Table 4", "table", 4, 0.0, "Shared Open Table (Up to 4)"),
            DiningSpace("O1", "O1", "Outdoor 1", "outdoor", 4, 0.0, "Outdoor Open Seating"),
            DiningSpace("O2", "O2", "Outdoor 2", "outdoor", 4, 0.0, "Outdoor Open Seating"),
            DiningSpace("O3", "O3", "Outdoor 3", "outdoor", 4, 0.0, "Outdoor Open Seating"),
            DiningSpace("O4", "O4", "Outdoor 4", "outdoor", 4, 0.0, "Outdoor Open Seating"),
            DiningSpace("O5", "O5", "Outdoor 5", "outdoor", 4, 0.0, "Outdoor Open Seating"),
            DiningSpace("PARCEL", "P1", "Takeaway / Parcel", "parcel", 0, 0.0, "Counter Parcel Pickup")
        )

        fun shortId(): String = UUID.randomUUID().toString().replace("-", "").take(10)
    }

    // ==================== JSON SERIALIZATION ====================
    private fun serializeDb(db: LocalDb, includeCatalog: Boolean = true): JSONObject = JSONObject().apply {
        put("nextBillNumber", db.nextBillNumber)
        put("nextOrderToken", db.nextOrderToken)
        put("nextKotNumber", db.nextKotNumber)
        put("lastResetDate", db.lastResetDate)
        put("catalogUpdatedAt", db.catalogUpdatedAt)
        put("upiUpdatedAt", db.upiUpdatedAt)
        put("settings", JSONObject().apply {
            val s = db.settings
            put("name", s.name); put("hindiName", s.hindiName); put("tagline", s.tagline)
            put("address", s.address); put("plusCode", s.plusCode); put("phone", s.phone)
            put("fssai", s.fssai); put("gstin", s.gstin)
            put("gstEnabledByDefault", s.gstEnabledByDefault)
            put("cgstPercent", s.cgstPercent); put("sgstPercent", s.sgstPercent)
            put("autoRoundOff", s.autoRoundOff)
            put("upiId", s.upiId); put("upiPayeeName", s.upiPayeeName)
            put("receiptFooter", s.receiptFooter); put("receiptSubFooter", s.receiptSubFooter)
            put("printerMac", s.printerMac); put("printerName", s.printerName)
            put("printerMode", s.printerMode)
            put("printerNetworkHost", s.printerNetworkHost)
            put("printerNetworkPort", s.printerNetworkPort)
            put("lineWidth", s.lineWidth); put("feedLinesAfter", s.feedLinesAfter)
            put("autoCut", s.autoCut); put("autoPrintOnSettle", s.autoPrintOnSettle)
            put("cabinHourlyRate", s.cabinHourlyRate)
            put("syncHostEnabled", s.syncHostEnabled); put("syncPort", s.syncPort)
            put("syncRemoteUrl", s.syncRemoteUrl); put("syncCloudflareUrl", s.syncCloudflareUrl)
            put("syncPeerUrl", s.syncPeerUrl)
            put("syncApiKey", s.syncApiKey)
            put("syncAutoEnabled", s.syncAutoEnabled); put("syncIntervalSeconds", s.syncIntervalSeconds.coerceIn(5, 300))
        })
        put("counterBalances", JSONObject().apply {
            db.counterBalances.forEach { (k, cb) ->
                put(k, JSONObject().apply {
                    put("dateIso", cb.dateIso); put("closingBalance", cb.closingBalance)
                    put("note", cb.note); put("staffName", cb.staffName)
                    put("deviceName", cb.deviceName); put("updatedAtMs", cb.updatedAtMs)
                })
            }
        })
        put("tableModes", JSONObject().apply {
            db.tableModes.forEach { (k, v) -> put(k, v) }
        })
        put("tableModeUpdatedAt", JSONObject().apply {
            db.tableModeUpdatedAt.forEach { (k, v) -> put(k, v) }
        })
        if (includeCatalog) {
            put("spaces", JSONArray().apply {
                db.spaces.forEachIndexed { idx, sp ->
                    put(JSONObject().apply {
                        put("id", sp.id); put("code", sp.code); put("name", sp.name)
                        put("type", sp.type); put("capacity", sp.capacity)
                        put("description", sp.description); put("cabinCharge", sp.cabinCharge)
                        put("sortOrder", idx + 1)
                    })
                }
            })
            put("categories", JSONArray().apply {
                db.categories.forEach { c ->
                    put(JSONObject().apply { put("id", c.id); put("name", c.name); put("group", c.group); put("sortOrder", c.sortOrder) })
                }
            })
            put("menuItems", JSONArray().apply {
                db.menuItems.forEach { m ->
                    put(JSONObject().apply {
                        put("id", m.id); put("categoryId", m.categoryId); put("subCategory", m.subCategory); put("name", m.name)
                        put("description", m.description); put("diet", m.diet); put("available", m.available)
                        put("variants", JSONArray().apply {
                            m.variants.forEach { v -> put(JSONObject().apply { put("id", v.id); put("label", v.label); put("price", v.price) }) }
                        })
                    })
                }
            })
        }
        put("pendingQrOrders", JSONArray().apply {
            db.pendingQrOrders.take(60).forEach { q ->
                put(JSONObject().apply {
                    put("id", q.id); put("spaceId", q.spaceId); put("spaceName", q.spaceName)
                    put("customerName", q.customerName); put("customerPhone", q.customerPhone); put("note", q.note)
                    put("items", JSONArray().apply { q.items.forEach { put(lineToJson(it)) } })
                    put("estimatedTotal", q.estimatedTotal); put("status", q.status)
                    put("handledBy", q.handledBy); put("clientIp", q.clientIp)
                    put("createdAtMs", q.createdAtMs); put("updatedAtMs", q.updatedAtMs)
                })
            }
        })
        put("activeOrders", JSONArray().apply { db.activeOrders.forEach { put(orderToJson(it)) } })
        put("bills", JSONArray().apply { db.bills.forEach { put(billToJson(it)) } })
        put("bookings", JSONArray().apply { db.bookings.forEach { put(bookingToJson(it)) } })
        put("expenses", JSONArray().apply { db.expenses.forEach { put(expenseToJson(it)) } })
        put("staff", JSONArray().apply {
            db.staff.forEach { st ->
                put(JSONObject().apply {
                    put("id", st.id); put("name", st.name); put("role", st.role)
                    put("monthlySalary", st.monthlySalary); put("phone", st.phone)
                    put("active", st.active); put("createdAtMs", st.createdAtMs)
                })
            }
        })
        put("attendance", JSONObject().apply {
            db.attendance.forEach { (k, v) -> put(k, v) }
        })
        put("attendanceUpdatedAt", JSONObject().apply {
            db.attendanceUpdatedAt.forEach { (k, v) -> put(k, v) }
        })
        put("staffAdvances", JSONArray().apply {
            db.staffAdvances.forEach { ad ->
                put(JSONObject().apply {
                    put("id", ad.id); put("staffId", ad.staffId); put("staffName", ad.staffName)
                    put("dateIso", ad.dateIso); put("type", ad.type); put("amount", ad.amount)
                    put("paymentMode", ad.paymentMode); put("note", ad.note)
                    put("linkedExpenseId", ad.linkedExpenseId); put("recordedBy", ad.recordedBy)
                    put("deviceName", ad.deviceName); put("createdAtMs", ad.createdAtMs)
                })
            }
        })
        put("deletedOrderIds", JSONObject().apply {
            db.deletedOrderIds.forEach { (id, ts) -> put(id, ts) }
        })
        put("loggedDevices", JSONArray().apply {
            db.loggedDevices.forEach { dv ->
                put(JSONObject().apply {
                    put("deviceKey", dv.deviceKey); put("deviceName", dv.deviceName)
                    put("staffName", dv.staffName); put("platform", dv.platform)
                    put("appVersion", dv.appVersion); put("lastSeenMs", dv.lastSeenMs)
                })
            }
        })
    }

    private fun lineToJson(l: OrderLineItem) = JSONObject().apply {
        put("lineId", l.lineId); put("menuItemId", l.menuItemId); put("name", l.name)
        put("variantLabel", l.variantLabel); put("diet", l.diet); put("unitPrice", l.unitPrice)
        put("quantity", l.quantity); put("note", l.note); put("sentToKitchenQty", l.sentToKitchenQty)
    }

    private fun jsonToLine(o: JSONObject) = OrderLineItem(
        o.getString("lineId"), o.getString("menuItemId"), o.getString("name"),
        o.optString("variantLabel", "Regular"), o.optString("diet", "veg"),
        o.getDouble("unitPrice"), o.getInt("quantity"), o.optString("note", ""), o.optInt("sentToKitchenQty", 0)
    )

    private fun orderToJson(o: OrderRecord) = JSONObject().apply {
        put("id", o.id); put("tokenNumber", o.tokenNumber); put("spaceId", o.spaceId)
        put("spaceName", o.spaceName); put("orderType", o.orderType)
        put("seatSlot", o.seatSlot); put("seatLabel", o.seatLabel)
        put("linkedSpaceIds", JSONArray().apply { o.linkedSpaceIds.forEach { put(it) } })
        put("status", o.status)
        put("paymentStatus", o.paymentStatus)
        put("customerName", o.customerName); put("customerPhone", o.customerPhone); put("guests", o.guests)
        put("discountValue", o.discountValue); put("discountType", o.discountType); put("applyGst", o.applyGst)
        put("notes", o.notes); put("staffName", o.staffName); put("deviceName", o.deviceName)
        put("createdAtMs", o.createdAtMs); put("updatedAtMs", o.updatedAtMs)
        put("items", JSONArray().apply { o.items.forEach { put(lineToJson(it)) } })
    }

    private fun billToJson(b: BillRecord) = JSONObject().apply {
        put("id", b.id); put("billNumber", b.billNumber); put("invoiceNo", b.invoiceNo)
        put("tokenNumber", b.tokenNumber); put("spaceId", b.spaceId); put("spaceName", b.spaceName)
        put("spaceType", b.spaceType); put("orderType", b.orderType)
        put("customerName", b.customerName); put("customerPhone", b.customerPhone); put("guests", b.guests)
        put("subtotal", b.subtotal); put("discountAmount", b.discountAmount)
        put("discountType", b.discountType); put("discountValue", b.discountValue)
        put("gstApplied", b.gstApplied); put("cgstPercent", b.cgstPercent); put("sgstPercent", b.sgstPercent)
        put("cgstAmount", b.cgstAmount); put("sgstAmount", b.sgstAmount)
        put("roundOff", b.roundOff); put("grandTotal", b.grandTotal)
        put("paymentMode", b.paymentMode); put("cashPaid", b.cashPaid); put("upiPaid", b.upiPaid); put("cardPaid", b.cardPaid)
        put("cashTendered", b.cashTendered); put("changeReturned", b.changeReturned)
        put("staffName", b.staffName); put("deviceName", b.deviceName)
        put("status", b.status); put("cancelReason", b.cancelReason)
        put("tokenStatus", b.tokenStatus); put("tokenStatusUpdatedAtMs", b.tokenStatusUpdatedAtMs)
        put("settledAtMs", b.settledAtMs)
        put("items", JSONArray().apply { b.items.forEach { put(lineToJson(it)) } })
    }

    private fun bookingToJson(b: BookingRecord) = JSONObject().apply {
        put("id", b.id); put("spaceId", b.spaceId); put("spaceName", b.spaceName)
        put("customerName", b.customerName); put("customerPhone", b.customerPhone)
        put("date", b.date); put("timeSlot", b.timeSlot); put("durationMinutes", b.durationMinutes)
        put("hourlyRate", b.hourlyRate); put("bookingFee", b.bookingFee)
        put("guests", b.guests); put("occasion", b.occasion); put("staffName", b.staffName)
        put("status", b.status); put("createdAtMs", b.createdAtMs)
    }

    private fun expenseToJson(ex: ExpenseRecord) = JSONObject().apply {
        put("id", ex.id); put("dateIso", ex.dateIso); put("category", ex.category)
        put("title", ex.title); put("amount", ex.amount); put("paymentMode", ex.paymentMode)
        put("note", ex.note); put("staffName", ex.staffName); put("deviceName", ex.deviceName)
        put("createdAtMs", ex.createdAtMs)
    }

    private fun parseDb(raw: String): LocalDb {
        val root = JSONObject(raw)
        val so = root.optJSONObject("settings") ?: JSONObject()
        val settings = RestaurantSettings(
            name = so.optString("name", "My Restaurant"),
            hindiName = so.optString("hindiName", ""),
            tagline = so.optString("tagline", "Fresh Food & Fast Service"),
            address = so.optString("address", "123 Main Street, Your City"),
            plusCode = so.optString("plusCode", ""),
            phone = so.optString("phone", "+91 00000 00000"),
            fssai = so.optString("fssai", ""),
            gstin = so.optString("gstin", ""),
            gstEnabledByDefault = so.optBoolean("gstEnabledByDefault", false),
            cgstPercent = so.optDouble("cgstPercent", 2.5),
            sgstPercent = so.optDouble("sgstPercent", 2.5),
            autoRoundOff = so.optBoolean("autoRoundOff", true),
            upiId = so.optString("upiId", ""),
            upiPayeeName = so.optString("upiPayeeName", "My Restaurant"),
            receiptFooter = so.optString("receiptFooter", "Thank you for dining at My Restaurant!\nVisit us again"),
            receiptSubFooter = so.optString("receiptSubFooter", ""),
            printerMac = so.optString("printerMac", ""),
            printerName = so.optString("printerName", ""),
            printerMode = so.optString("printerMode", "bluetooth"),
            printerNetworkHost = so.optString("printerNetworkHost", ""),
            printerNetworkPort = so.optInt("printerNetworkPort", 9100),
            lineWidth = so.optInt("lineWidth", 32),
            feedLinesAfter = so.optInt("feedLinesAfter", 4),
            autoCut = so.optBoolean("autoCut", false),
            autoPrintOnSettle = so.optBoolean("autoPrintOnSettle", false),
            cabinHourlyRate = so.optDouble("cabinHourlyRate", 300.0),
            syncHostEnabled = so.optBoolean("syncHostEnabled", false),
            syncPort = so.optInt("syncPort", 8080),
            syncRemoteUrl = so.optString("syncRemoteUrl", "http://192.168.1.100:8080"),
            syncCloudflareUrl = so.optString("syncCloudflareUrl", ""),
            syncPeerUrl = so.optString("syncPeerUrl", ""),
            syncApiKey = so.optString("syncApiKey", ""),
            syncAutoEnabled = so.optBoolean("syncAutoEnabled", true),
            syncIntervalSeconds = so.optInt("syncIntervalSeconds", 15).coerceIn(5, 300)
        )
        val counterBalances = mutableMapOf<String, CounterBalanceRecord>()
        root.optJSONObject("counterBalances")?.let { cb ->
            val keys = cb.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val o = cb.optJSONObject(k) ?: continue
                counterBalances[k] = CounterBalanceRecord(
                    dateIso = o.optString("dateIso", k),
                    closingBalance = o.optDouble("closingBalance", 0.0),
                    note = o.optString("note", ""),
                    staffName = o.optString("staffName", ""),
                    deviceName = o.optString("deviceName", ""),
                    updatedAtMs = o.optLong("updatedAtMs", 0L)
                )
            }
        }
        val tableModes = mutableMapOf<String, String>()
        root.optJSONObject("tableModes")?.let { tm ->
            val keys = tm.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                tableModes[k] = tm.optString(k, TableGroupMode.FOUR_SEPARATE.id)
            }
        }
        val tableModeUpdatedAt = mutableMapOf<String, Long>()
        root.optJSONObject("tableModeUpdatedAt")?.let { tm ->
            val keys = tm.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                tableModeUpdatedAt[k] = tm.optLong(k, 0L)
            }
        }
        val spacesList = mutableListOf<DiningSpace>()
        root.optJSONArray("spaces")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.optString("id", "")
                if (id.isNotBlank()) {
                    spacesList.add(
                        DiningSpace(
                            id = id,
                            code = o.optString("code", id),
                            name = o.optString("name", id),
                            type = o.optString("type", "table"),
                            capacity = o.optInt("capacity", 4),
                            cabinCharge = o.optDouble("cabinCharge", 0.0),
                            description = o.optString("description", "")
                        )
                    )
                }
            }
        }
        val cats = mutableListOf<MenuCategory>()
        root.optJSONArray("categories")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                cats.add(MenuCategory(o.getString("id"), o.getString("name"), o.optString("group", "Mains"), o.optInt("sortOrder", i)))
            }
        }
        val items = mutableListOf<MenuItem>()
        root.optJSONArray("menuItems")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val vars = mutableListOf<MenuVariant>()
                val va = o.getJSONArray("variants")
                for (j in 0 until va.length()) {
                    val v = va.getJSONObject(j)
                    vars.add(MenuVariant(v.getString("id"), v.getString("label"), v.getDouble("price")))
                }
                items.add(MenuItem(o.getString("id"), o.getString("categoryId"), o.getString("name"), o.optString("description", ""), o.optString("diet", "veg"), o.optBoolean("available", true), vars, o.optString("subCategory", "")))
            }
        }
        val qrOrders = mutableListOf<PendingQrOrder>()
        root.optJSONArray("pendingQrOrders")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val ls = mutableListOf<OrderLineItem>()
                val la = o.optJSONArray("items")
                if (la != null) for (j in 0 until la.length()) ls.add(jsonToLine(la.getJSONObject(j)))
                qrOrders.add(
                    PendingQrOrder(
                        id = o.optString("id", "qr-${UUID.randomUUID().toString().take(8)}"),
                        spaceId = o.optString("spaceId", ""),
                        spaceName = o.optString("spaceName", ""),
                        customerName = o.optString("customerName", ""),
                        customerPhone = o.optString("customerPhone", ""),
                        note = o.optString("note", ""),
                        items = ls,
                        estimatedTotal = o.optDouble("estimatedTotal", 0.0),
                        status = o.optString("status", "pending"),
                        handledBy = o.optString("handledBy", ""),
                        clientIp = o.optString("clientIp", ""),
                        createdAtMs = o.optLong("createdAtMs", 0L),
                        updatedAtMs = o.optLong("updatedAtMs", 0L)
                    )
                )
            }
        }
        val orders = mutableListOf<OrderRecord>()
        root.optJSONArray("activeOrders")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val ls = mutableListOf<OrderLineItem>()
                val la = o.getJSONArray("items")
                for (j in 0 until la.length()) ls.add(jsonToLine(la.getJSONObject(j)))
                val linked = mutableListOf<String>()
                o.optJSONArray("linkedSpaceIds")?.let { lk ->
                    for (j in 0 until lk.length()) linked.add(lk.getString(j))
                }
                orders.add(
                    OrderRecord(
                        id = o.getString("id"),
                        tokenNumber = o.getInt("tokenNumber"),
                        spaceId = o.getString("spaceId"),
                        spaceName = o.getString("spaceName"),
                        orderType = o.getString("orderType"),
                        seatSlot = o.optInt("seatSlot", 0),
                        seatLabel = o.optString("seatLabel", ""),
                        linkedSpaceIds = linked,
                        status = o.optString("status", "open"),
                        paymentStatus = o.optString("paymentStatus", ""),
                        customerName = o.optString("customerName", ""),
                        customerPhone = o.optString("customerPhone", ""),
                        guests = o.optInt("guests", 2),
                        discountValue = o.optDouble("discountValue", 0.0),
                        discountType = o.optString("discountType", "flat"),
                        applyGst = o.optBoolean("applyGst", true),
                        notes = o.optString("notes", ""),
                        staffName = o.optString("staffName", ""),
                        deviceName = o.optString("deviceName", ""),
                        createdAtMs = o.optLong("createdAtMs"),
                        updatedAtMs = o.optLong("updatedAtMs"),
                        items = ls
                    )
                )
            }
        }
        val bills = mutableListOf<BillRecord>()
        root.optJSONArray("bills")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val ls = mutableListOf<OrderLineItem>()
                val la = o.getJSONArray("items")
                for (j in 0 until la.length()) ls.add(jsonToLine(la.getJSONObject(j)))
                bills.add(
                    BillRecord(
                        id = o.getString("id"),
                        billNumber = o.getInt("billNumber"),
                        invoiceNo = o.getString("invoiceNo"),
                        tokenNumber = o.getInt("tokenNumber"),
                        spaceId = o.getString("spaceId"),
                        spaceName = o.getString("spaceName"),
                        spaceType = o.optString("spaceType", "table"),
                        orderType = o.optString("orderType", "dine-in"),
                        customerName = o.optString("customerName", ""),
                        customerPhone = o.optString("customerPhone", ""),
                        guests = o.optInt("guests", 1),
                        items = ls,
                        subtotal = o.getDouble("subtotal"),
                        discountAmount = o.getDouble("discountAmount"),
                        discountType = o.optString("discountType", "flat"),
                        discountValue = o.optDouble("discountValue", 0.0),
                        gstApplied = o.optBoolean("gstApplied", true),
                        cgstPercent = o.optDouble("cgstPercent", 2.5),
                        sgstPercent = o.optDouble("sgstPercent", 2.5),
                        cgstAmount = o.optDouble("cgstAmount", 0.0),
                        sgstAmount = o.optDouble("sgstAmount", 0.0),
                        roundOff = o.optDouble("roundOff", 0.0),
                        grandTotal = o.getDouble("grandTotal"),
                        paymentMode = o.optString("paymentMode", "Cash"),
                        cashPaid = o.optDouble("cashPaid", 0.0),
                        upiPaid = o.optDouble("upiPaid", 0.0),
                        cardPaid = o.optDouble("cardPaid", 0.0),
                        cashTendered = o.optDouble("cashTendered", 0.0),
                        changeReturned = o.optDouble("changeReturned", 0.0),
                        staffName = o.optString("staffName", ""),
                        deviceName = o.optString("deviceName", ""),
                        status = o.optString("status", "paid"),
                        cancelReason = o.optString("cancelReason", ""),
            tokenStatus = o.optString("tokenStatus", ""),
            tokenStatusUpdatedAtMs = o.optLong("tokenStatusUpdatedAtMs", 0L),
                        settledAtMs = o.optLong("settledAtMs")
                    )
                )
            }
        }
        val bookings = mutableListOf<BookingRecord>()
        root.optJSONArray("bookings")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                bookings.add(
                    BookingRecord(
                        id = o.getString("id"),
                        spaceId = o.getString("spaceId"),
                        spaceName = o.getString("spaceName"),
                        customerName = o.getString("customerName"),
                        customerPhone = o.getString("customerPhone"),
                        date = o.getString("date"),
                        timeSlot = o.getString("timeSlot"),
                        durationMinutes = o.optInt("durationMinutes", 60),
                        hourlyRate = o.optDouble("hourlyRate", 300.0),
                        bookingFee = o.optDouble("bookingFee", 300.0),
                        guests = o.optInt("guests", 2),
                        occasion = o.optString("occasion", ""),
                        staffName = o.optString("staffName", ""),
                        status = o.optString("status", "confirmed"),
                        createdAtMs = o.optLong("createdAtMs")
                    )
                )
            }
        }
        val expenses = mutableListOf<ExpenseRecord>()
        root.optJSONArray("expenses")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                expenses.add(
                    ExpenseRecord(
                        id = o.getString("id"),
                        dateIso = o.optString("dateIso", IstTime.dateIso(o.optLong("createdAtMs"))),
                        category = o.optString("category", "Other"),
                        title = o.optString("title", "Expense"),
                        amount = o.optDouble("amount", 0.0),
                        paymentMode = o.optString("paymentMode", "Cash"),
                        note = o.optString("note", ""),
                        staffName = o.optString("staffName", ""),
                        deviceName = o.optString("deviceName", ""),
                        createdAtMs = o.optLong("createdAtMs")
                    )
                )
            }
        }
        val staffList = mutableListOf<StaffMember>()
        root.optJSONArray("staff")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                staffList.add(
                    StaffMember(
                        id = o.optString("id", "st-${UUID.randomUUID().toString().take(7)}"),
                        name = o.optString("name", ""),
                        role = o.optString("role", "Staff"),
                        monthlySalary = o.optDouble("monthlySalary", 0.0),
                        phone = o.optString("phone", ""),
                        active = o.optBoolean("active", true),
                        createdAtMs = o.optLong("createdAtMs", System.currentTimeMillis())
                    )
                )
            }
        }
        val attMap = mutableMapOf<String, String>()
        root.optJSONObject("attendance")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k, "")
                if (v.isNotBlank()) attMap[k] = v
            }
        }
        val attTsMap = mutableMapOf<String, Long>()
        root.optJSONObject("attendanceUpdatedAt")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                attTsMap[k] = obj.optLong(k, 0L)
            }
        }
        val advList = mutableListOf<StaffAdvanceRecord>()
        root.optJSONArray("staffAdvances")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                advList.add(
                    StaffAdvanceRecord(
                        id = o.optString("id", "sa-${UUID.randomUUID().toString().take(8)}"),
                        staffId = o.optString("staffId", ""),
                        staffName = o.optString("staffName", ""),
                        dateIso = o.optString("dateIso", IstTime.dateIso(o.optLong("createdAtMs", System.currentTimeMillis()))),
                        type = o.optString("type", "Advance"),
                        amount = o.optDouble("amount", 0.0),
                        paymentMode = o.optString("paymentMode", "Cash"),
                        note = o.optString("note", ""),
                        linkedExpenseId = o.optString("linkedExpenseId", ""),
                        recordedBy = o.optString("recordedBy", ""),
                        deviceName = o.optString("deviceName", ""),
                        createdAtMs = o.optLong("createdAtMs", System.currentTimeMillis())
                    )
                )
            }
        }
        val deletedMap = mutableMapOf<String, Long>()
        root.optJSONObject("deletedOrderIds")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                deletedMap[k] = obj.optLong(k, System.currentTimeMillis())
            }
        }
        val loggedDevs = mutableListOf<LoggedDeviceRecord>()
        root.optJSONArray("loggedDevices")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val dn = o.optString("deviceName", "")
                val sn = o.optString("staffName", "")
                loggedDevs.add(
                    LoggedDeviceRecord(
                        deviceKey = o.optString("deviceKey", "$dn|$sn"),
                        deviceName = dn,
                        staffName = sn,
                        platform = o.optString("platform", "Android"),
                        appVersion = o.optString("appVersion", "1.5.2"),
                        lastSeenMs = o.optLong("lastSeenMs", System.currentTimeMillis())
                    )
                )
            }
        }
        return LocalDb(
            settings = settings,
            spaces = spacesList.ifEmpty { defaultSpaces(settings.cabinHourlyRate) },
            categories = cats,
            menuItems = items,
            activeOrders = orders,
            bills = bills,
            bookings = bookings,
            expenses = expenses,
            staff = staffList,
            attendance = attMap,
            attendanceUpdatedAt = attTsMap,
            staffAdvances = advList,
            deletedOrderIds = deletedMap,
            loggedDevices = loggedDevs,
            tableModes = tableModes,
            tableModeUpdatedAt = tableModeUpdatedAt,
            counterBalances = counterBalances,
            pendingQrOrders = qrOrders,
            catalogUpdatedAt = root.optLong("catalogUpdatedAt", 0L),
            upiUpdatedAt = root.optLong("upiUpdatedAt", 0L),
            nextBillNumber = root.optInt("nextBillNumber", 1001),
            nextOrderToken = root.optInt("nextOrderToken", 1),
            nextKotNumber = root.optInt("nextKotNumber", 1),
            lastResetDate = root.optString("lastResetDate", IstTime.todayIso())
        )
    }
}
