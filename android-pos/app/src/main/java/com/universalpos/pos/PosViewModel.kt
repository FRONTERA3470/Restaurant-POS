package com.universalpos.pos

import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import kotlin.random.Random

class PosViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("bm_pos_prefs", Context.MODE_PRIVATE)
    private val repo = PosRepository(app)
    val bt = BluetoothPrinterManager(app)

    val deviceName: String = run {
        val mfg = Build.MANUFACTURER.orEmpty().trim().replaceFirstChar { it.uppercase() }
        val mdl = Build.MODEL.orEmpty().trim()
        if (mdl.startsWith(mfg, ignoreCase = true)) mdl else "$mfg $mdl".trim().ifBlank { "Android POS" }
    }

    private val _staffName = MutableStateFlow(prefs.getString("staff_name", "")?.trim().orEmpty())
    val staffName: StateFlow<String> = _staffName.asStateFlow()

    // Adaptive variable UI/text scale: 0f = Auto (fit screen width), else manual clamped 0.75f..1.10f
    private val _uiTextScale = MutableStateFlow(prefs.getFloat("ui_text_scale", 0f))
    val uiTextScale: StateFlow<Float> = _uiTextScale.asStateFlow()

    fun setUiTextScale(scale: Float) {
        val clean = if (scale <= 0f) 0f else scale.coerceIn(0.75f, 1.10f)
        prefs.edit().putFloat("ui_text_scale", clean).apply()
        _uiTextScale.value = clean
    }

    private val _db = MutableStateFlow(repo.load())
    val db: StateFlow<LocalDb> = _db.asStateFlow()

    private val _tab = MutableStateFlow(PosTab.FLOOR)
    val tab: StateFlow<PosTab> = _tab.asStateFlow()

    private val _pairedPrinters = MutableStateFlow<List<PairedPrinter>>(emptyList())
    val pairedPrinters: StateFlow<List<PairedPrinter>> = _pairedPrinters.asStateFlow()

    private val _printerStatus = MutableStateFlow("Tap Settings to connect printer")
    val printerStatus: StateFlow<String> = _printerStatus.asStateFlow()

    private val _printerConnected = MutableStateFlow(false)
    val printerConnected: StateFlow<Boolean> = _printerConnected.asStateFlow()

    private val _preview = MutableStateFlow<ReceiptPreviewData?>(null)
    val preview: StateFlow<ReceiptPreviewData?> = _preview.asStateFlow()

    private val _showSettle = MutableStateFlow(false)
    val showSettle: StateFlow<Boolean> = _showSettle.asStateFlow()

    // Floor-ONLY Prepaid Token Composer dialog
    private val _showTokenComposer = MutableStateFlow(false)
    val showTokenComposer: StateFlow<Boolean> = _showTokenComposer.asStateFlow()

    // On-screen scannable QR modal: (initialAmount, label, editable)
    private val _qrModal = MutableStateFlow<Triple<Double, String, Boolean>?>(null)
    val qrModal: StateFlow<Triple<Double, String, Boolean>?> = _qrModal.asStateFlow()

    // Shared table seat/grouping & multi-table merge picker dialog
    private val _sharedTableSpaceId = MutableStateFlow<String?>(null)
    val sharedTableSpaceId: StateFlow<String?> = _sharedTableSpaceId.asStateFlow()

    private val _printing = MutableStateFlow(false)
    val printing: StateFlow<Boolean> = _printing.asStateFlow()

    // Multi-Phone Sync State
    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    private val _syncState = MutableStateFlow(SyncState.IDLE)
    val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

    private val _hostUrl = MutableStateFlow("")
    val hostUrl: StateFlow<String> = _hostUrl.asStateFlow()

    private val _syncStatus = MutableStateFlow("Local only (offline)")
    val syncStatus: StateFlow<String> = _syncStatus.asStateFlow()

    private var autoSyncJob: Job? = null
    private var qrChimeJob: Job? = null
    private var qrVibrator: Vibrator? = null
    @Volatile private var pendingSyncAgain = false
    @Volatile private var pendingSyncSilent = true
    private var lastSeenPendingQrIds: Set<String> = _db.value.pendingQrOrders
        .filter { it.status == "pending" }
        .map { it.id }
        .toSet()

    fun stopQrOrderAlert() {
        qrChimeJob?.cancel()
        qrChimeJob = null
        try { qrVibrator?.cancel() } catch (_: Exception) {}
    }

    private fun checkNewPendingQrOrders(orders: List<PendingQrOrder>) {
        val pend = orders.filter { it.status == "pending" }
        val newOnes = pend.filter { it.id !in lastSeenPendingQrIds }
        lastSeenPendingQrIds = pend.map { it.id }.toSet()
        if (newOnes.isNotEmpty()) {
            triggerQrOrderAlert(newOnes)
        } else if (pend.isEmpty()) {
            stopQrOrderAlert()
        }
    }

    private fun triggerQrOrderAlert(newOrders: List<PendingQrOrder>) {
        stopQrOrderAlert()
        val appCtx = getApplication<Application>()
        // 8-second repeating vibration pattern (10 pulses × 800ms)
        try {
            val pattern = longArrayOf(
                0L, 600L, 200L, 600L, 200L, 600L, 200L, 600L, 200L, 600L,
                200L, 600L, 200L, 600L, 200L, 600L, 200L, 600L, 200L, 600L, 200L
            )
            val vib: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (appCtx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appCtx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            qrVibrator = vib
            if (vib?.hasVibrator() == true) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION")
                    vib.vibrate(pattern, -1)
                }
            }
        } catch (_: Exception) {}

        // 8-second long multi-burst chime (10 bursts × 800ms)
        qrChimeJob = viewModelScope.launch(Dispatchers.Default) {
            var tg: ToneGenerator? = null
            try {
                tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)
                repeat(10) {
                    tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 240)
                    delay(260L)
                    tg.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 320)
                    delay(540L)
                }
            } catch (_: Exception) {
            } finally {
                try { tg?.release() } catch (_: Exception) {}
            }
        }

        val first = newOrders.first()
        val who = listOf(first.customerName, first.customerPhone).filter { it.isNotBlank() }.joinToString(" · ")
        showToast("New QR Order: ${first.spaceName}" + if (who.isNotBlank()) " ($who)" else "")
    }

    private val syncManager = SyncManager { remoteJson ->
        try {
            val remoteDb = repo.parseDbString(remoteJson)
            var mergedOut: LocalDb? = null
            synchronized(this@PosViewModel) {
                val merged = repo.mergeDatabases(_db.value, remoteDb)
                repo.save(merged)
                _db.value = copyDb(merged)
                mergedOut = merged
            }
            mergedOut?.let { checkNewPendingQrOrders(it.pendingQrOrders) }
            _syncStatus.value = "Synced client at ${IstTime.timeShort(System.currentTimeMillis())}"
            repo.serializeDbString(mergedOut ?: _db.value)
        } catch (_: Exception) {
            repo.serializeDbString(_db.value)
        }
    }

    // Active Billing Draft State (no silent default to Cabin 1 — ask user to pick Table/Cabin/Outdoor/Parcel/Token!)
    private val _curSpaceId = MutableStateFlow("")
    val curSpaceId: StateFlow<String> = _curSpaceId.asStateFlow()

    private val _showAreaPicker = MutableStateFlow(false)
    val showAreaPicker: StateFlow<Boolean> = _showAreaPicker.asStateFlow()

    private val _curSeatSlot = MutableStateFlow(0)
    val curSeatSlot: StateFlow<Int> = _curSeatSlot.asStateFlow()

    private val _curSeatLabel = MutableStateFlow("")
    val curSeatLabel: StateFlow<String> = _curSeatLabel.asStateFlow()

    private val _curLinkedSpaceIds = MutableStateFlow<List<String>>(emptyList())
    val curLinkedSpaceIds: StateFlow<List<String>> = _curLinkedSpaceIds.asStateFlow()

    private val _curOrderId = MutableStateFlow<String?>(null)
    val curOrderId: StateFlow<String?> = _curOrderId.asStateFlow()

    private val _curOrderStatus = MutableStateFlow("open")
    val curOrderStatus: StateFlow<String> = _curOrderStatus.asStateFlow()

    private val _curPaymentStatus = MutableStateFlow("")
    val curPaymentStatus: StateFlow<String> = _curPaymentStatus.asStateFlow()

    fun setDraftPaymentStatus(status: String) {
        val clean = if (status == "paid") "paid" else "cod"
        _curPaymentStatus.value = clean
        val oid = _curOrderId.value
        if (oid != null) setOrderPaymentStatus(oid, clean)
    }

    fun setOrderPaymentStatus(orderId: String, status: String) {
        val clean = if (status == "paid") "paid" else "cod"
        refreshDb(triggerSync = true) { d ->
            val idx = d.activeOrders.indexOfFirst { it.id == orderId }
            if (idx >= 0) {
                d.activeOrders[idx] = d.activeOrders[idx].copy(
                    paymentStatus = clean,
                    updatedAtMs = System.currentTimeMillis()
                )
            }
        }
        if (_curOrderId.value == orderId) _curPaymentStatus.value = clean
        showToast(if (clean == "paid") "Parcel marked Paid ✓" else "Parcel marked Pay on Delivery")
    }

    fun updateOrderCustomer(orderId: String, name: String, phone: String) {
        val cleanName = name.trim()
        val cleanPhone = phone.trim()
        refreshDb(triggerSync = true) { d ->
            val idx = d.activeOrders.indexOfFirst { it.id == orderId }
            if (idx >= 0) {
                val cur = d.activeOrders[idx]
                val nextSpaceName = if (cur.orderType == "parcel" || cur.spaceId == "PARCEL") {
                    if (cleanName.isBlank()) "Parcel #${cur.tokenNumber}" else "Parcel · $cleanName"
                } else cur.spaceName
                d.activeOrders[idx] = cur.copy(
                    customerName = cleanName,
                    customerPhone = cleanPhone,
                    spaceName = nextSpaceName,
                    updatedAtMs = System.currentTimeMillis()
                )
            }
        }
        if (_curOrderId.value == orderId) {
            _custName.value = cleanName
            _custPhone.value = cleanPhone
        }
        showToast("Name & number saved ✓")
    }

    fun updateBillCustomer(billId: String, name: String, phone: String) {
        val cleanName = name.trim()
        val cleanPhone = phone.trim()
        refreshDb(triggerSync = true) { d ->
            val idx = d.bills.indexOfFirst { it.id == billId && it.orderType == "token" }
            if (idx >= 0) {
                d.bills[idx] = d.bills[idx].copy(
                    customerName = cleanName,
                    customerPhone = cleanPhone,
                    tokenStatusUpdatedAtMs = System.currentTimeMillis()
                )
            }
        }
        showToast("Token name & number saved ✓")
    }

    private val _curOrderToken = MutableStateFlow(0)
    val curOrderToken: StateFlow<Int> = _curOrderToken.asStateFlow()

    private val _curOrderCreatedMs = MutableStateFlow(0L)
    val curOrderCreatedMs: StateFlow<Long> = _curOrderCreatedMs.asStateFlow()

    private val _curOrderStaffName = MutableStateFlow("")
    val curOrderStaffName: StateFlow<String> = _curOrderStaffName.asStateFlow()

    private val _draftItems = MutableStateFlow<List<OrderLineItem>>(emptyList())
    val draftItems: StateFlow<List<OrderLineItem>> = _draftItems.asStateFlow()

    private val _custName = MutableStateFlow("")
    val custName: StateFlow<String> = _custName.asStateFlow()

    private val _custPhone = MutableStateFlow("")
    val custPhone: StateFlow<String> = _custPhone.asStateFlow()

    private val _guests = MutableStateFlow(2)
    val guests: StateFlow<Int> = _guests.asStateFlow()

    private val _discVal = MutableStateFlow("")
    val discVal: StateFlow<String> = _discVal.asStateFlow()

    private val _discType = MutableStateFlow("flat")
    val discType: StateFlow<String> = _discType.asStateFlow()

    private val _applyGst = MutableStateFlow(true)
    val applyGst: StateFlow<Boolean> = _applyGst.asStateFlow()

    private val _scrollToPhoneSignal = MutableStateFlow(0)
    val scrollToPhoneSignal: StateFlow<Int> = _scrollToPhoneSignal.asStateFlow()

    init {
        refreshPairedPrinters()
        val s = _db.value.settings
        _applyGst.value = s.gstEnabledByDefault
        if (s.syncHostEnabled) {
            startSyncHost(s.syncPort, silent = true)
        }
        if (_staffName.value.isNotBlank()) recordLoggedDevice(_staffName.value, triggerSync = false)
        restartAutoSyncLoop()
    }

    override fun onCleared() {
        stopQrOrderAlert()
        autoSyncJob?.cancel()
        syncManager.stopHost()
        super.onCleared()
    }

    private fun copyDb(d: LocalDb): LocalDb = d.copy(
        menuItems = d.menuItems.toMutableList(),
        activeOrders = d.activeOrders.toMutableList(),
        bills = d.bills.toMutableList(),
        bookings = d.bookings.toMutableList(),
        expenses = d.expenses.toMutableList(),
        staff = d.staff.toMutableList(),
        attendance = d.attendance.toMutableMap(),
        attendanceUpdatedAt = d.attendanceUpdatedAt.toMutableMap(),
        staffAdvances = d.staffAdvances.toMutableList(),
        deletedOrderIds = d.deletedOrderIds.toMutableMap(),
        loggedDevices = d.loggedDevices.toMutableList(),
        tableModes = d.tableModes.toMutableMap(),
        tableModeUpdatedAt = d.tableModeUpdatedAt.toMutableMap(),
        counterBalances = d.counterBalances.toMutableMap(),
        pendingQrOrders = d.pendingQrOrders.toMutableList()
    )

    fun recordLoggedDevice(staff: String = _staffName.value, triggerSync: Boolean = false) {
        val clean = staff.trim()
        if (clean.isBlank()) return
        val key = "$deviceName|$clean"
        val rec = LoggedDeviceRecord(
            deviceKey = key,
            deviceName = deviceName,
            staffName = clean,
            platform = "Android",
            appVersion = "1.5.2",
            lastSeenMs = System.currentTimeMillis()
        )
        refreshDb(triggerSync = triggerSync) { d ->
            val idx = d.loggedDevices.indexOfFirst { it.deviceKey == key }
            if (idx >= 0) d.loggedDevices[idx] = rec else d.loggedDevices.add(0, rec)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    fun showToast(msg: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Toast.makeText(getApplication(), msg, Toast.LENGTH_SHORT).show()
        } else {
            mainHandler.post { Toast.makeText(getApplication(), msg, Toast.LENGTH_SHORT).show() }
        }
    }

    // ==================== STAFF LOGIN (REQUIRED NAME — NO MASTER PASSWORD) ====================
    fun loginStaff(name: String): Boolean {
        val clean = name.trim()
        if (clean.length < 2) {
            showToast("Enter your name (at least 2 letters)")
            return false
        }
        prefs.edit().putString("staff_name", clean).apply()
        _staffName.value = clean
        recordLoggedDevice(clean, triggerSync = true)
        showToast("Signed in as $clean ($deviceName)")
        return true
    }

    fun logoutStaff() {
        _staffName.value = ""
        prefs.edit().remove("staff_name").apply()
    }

    // ==================== NAVIGATION & UI SIGNALS ====================
    fun setTab(t: PosTab) {
        if (t == PosTab.BILLING && _curSpaceId.value.isBlank() && _curOrderId.value == null && _draftItems.value.isEmpty()) {
            _showAreaPicker.value = true
            return
        }
        _tab.value = t
    }
    fun openAreaPicker() { _showAreaPicker.value = true }
    fun dismissAreaPicker() { _showAreaPicker.value = false }
    fun dismissPreview() { _preview.value = null }
    fun dismissSettle() { _showSettle.value = false }
    fun dismissQrModal() { _qrModal.value = null }
    fun dismissSharedTable() { _sharedTableSpaceId.value = null }
    fun openTokenComposer() { _showTokenComposer.value = true }
    fun dismissTokenComposer() { _showTokenComposer.value = false }
    fun setCustName(v: String) { _custName.value = v }
    fun setCustPhone(v: String) { _custPhone.value = v }
    fun setGuests(v: Int) { _guests.value = v.coerceIn(1, 50) }
    fun setDiscVal(v: String) { _discVal.value = v }
    fun setDiscType(v: String) { _discType.value = v }
    fun setApplyGst(v: Boolean) { _applyGst.value = v }
    fun requestScrollToCustomer() { _scrollToPhoneSignal.value += 1 }

    // On-screen UPI QR ONLY (thermal QR printing intentionally removed)
    fun openQrModal(amount: Double, label: String, editable: Boolean = false) {
        if (!_db.value.settings.upiId.contains("@")) {
            showToast("Set a valid UPI ID in Settings first")
            _tab.value = PosTab.SETTINGS
            return
        }
        _qrModal.value = Triple(amount, label, editable)
    }

    fun openCurrentBillQrOnScreen() {
        val t = currentTotals()
        if (t.grandTotal <= 0.0) { showToast("Add dishes first."); return }
        openQrModal(t.grandTotal, currentAreaLabel(), editable = false)
    }

    fun currentAreaLabel(): String {
        val linked = _curLinkedSpaceIds.value
        if (linked.size >= 2) {
            val names = linked.mapNotNull { id -> _db.value.spaces.firstOrNull { it.id == id }?.name }
            if (names.isNotEmpty()) return names.joinToString(" + ")
        }
        val sp = _db.value.spaces.firstOrNull { it.id == _curSpaceId.value } ?: return "Billing"
        return if (sp.isGroupableTable() && _curSeatSlot.value in 1..4) {
            val sl = _curSeatLabel.value.ifBlank { "Seat ${_curSeatSlot.value}" }
            "${sp.name} · $sl"
        } else sp.name
    }

    @Synchronized
    private fun refreshDb(triggerSync: Boolean = false, mutator: (LocalDb) -> Unit) {
        val next = copyDb(_db.value)
        mutator(next)
        repo.save(next)
        _db.value = next
        if (triggerSync && next.settings.syncAutoEnabled && next.settings.syncRemoteUrl.isNotBlank()) {
            syncNow(silent = true)
        }
    }

    // ==================== MULTI-PHONE SYNC (WI-FI LAN & HTTPS REMOTE) ====================
    fun startSyncHost(port: Int = _db.value.settings.syncPort, silent: Boolean = false) {
        val res = syncManager.startHost(port)
        res.onSuccess { url ->
            _hostUrl.value = url
            _syncStatus.value = "Hosting at $url"
            if (!silent) showToast("Host ready: $url")
        }.onFailure { err ->
            _hostUrl.value = ""
            _syncStatus.value = "Host failed: ${err.message}"
            if (!silent) showToast("Could not start host: ${err.message}")
        }
    }

    fun stopSyncHost() {
        syncManager.stopHost()
        _hostUrl.value = ""
        _syncStatus.value = "Host stopped"
    }

    fun toggleSyncHost(enabled: Boolean) {
        val s = _db.value.settings
        refreshDb { it.settings = it.settings.copy(syncHostEnabled = enabled) }
        if (enabled) startSyncHost(s.syncPort) else stopSyncHost()
    }

    fun restartAutoSyncLoop() {
        autoSyncJob?.cancel()
        val s = _db.value.settings
        val intervalMs = s.syncIntervalSeconds.coerceIn(5, 300) * 1000L
        if (s.syncAutoEnabled && s.syncRemoteUrl.isNotBlank()) {
            autoSyncJob = viewModelScope.launch {
                while (isActive) {
                    delay(intervalMs) // Dynamic interval controlled by PC Master Server
                    syncNow(silent = true)
                }
            }
        }
    }

    fun syncNow(silent: Boolean = false) {
        val url = _db.value.settings.syncRemoteUrl.trim()
        if (url.isBlank()) {
            if (!silent) {
                showToast("Set PC Master Sync URL in Settings first")
            }
            return
        }
        if (_syncing.value) {
            // Queue one immediate follow-up sync instead of dropping edits made during an in-flight sync!
            pendingSyncAgain = true
            if (!silent) pendingSyncSilent = false
            return
        }
        viewModelScope.launch {
            _syncing.value = true
            _syncState.value = SyncState.SYNCING
            val prevCurId = _curOrderId.value
            val prevCurTok = _curOrderToken.value
            // Omit menu/tables on normal PC Master sync (only downloaded when Admin clicks Push on PC Master!).
            // Include catalog when syncing directly to a peer phone so backup phone-to-phone shares latest catalog too.
            val isPeerPhone = _db.value.settings.syncPeerUrl.isNotBlank() &&
                url.equals(_db.value.settings.syncPeerUrl.trim(), ignoreCase = true)
            val localSnapshot = synchronized(this@PosViewModel) {
                val base = if (_staffName.value.isNotBlank()) {
                    val next = copyDb(_db.value)
                    val key = "$deviceName|${_staffName.value}"
                    val rec = LoggedDeviceRecord(key, deviceName, _staffName.value, "Android", "1.5.2", System.currentTimeMillis())
                    val idx = next.loggedDevices.indexOfFirst { it.deviceKey == key }
                    if (idx >= 0) next.loggedDevices[idx] = rec else next.loggedDevices.add(0, rec)
                    _db.value = next
                    next
                } else {
                    _db.value
                }
                repo.serializeDbString(base, includeCatalog = isPeerPhone)
            }
            val res = syncManager.syncWith(
                url,
                localSnapshot,
                deviceName = deviceName,
                staffName = _staffName.value,
                apiKey = _db.value.settings.syncApiKey
            )
            try {
                res.onSuccess { remoteJson ->
                    try {
                        val remoteDb = repo.parseDbString(remoteJson)
                        val prevInterval = _db.value.settings.syncIntervalSeconds
                        val prevCatalogTs = _db.value.catalogUpdatedAt
                        val prevUpiTs = _db.value.upiUpdatedAt
                        val newInterval: Int
                        val catalogUpdated: Boolean
                        val upiUpdated: Boolean
                        var tokenChangedFromTo: Pair<Int, Int>? = null
                        synchronized(this@PosViewModel) {
                            val merged = repo.mergeDatabases(_db.value, remoteDb)
                            repo.save(merged)
                            _db.value = copyDb(merged)
                            newInterval = merged.settings.syncIntervalSeconds
                            catalogUpdated = merged.catalogUpdatedAt > prevCatalogTs
                            upiUpdated = merged.upiUpdatedAt > prevUpiTs
                            if (prevCurId != null && prevCurTok > 0) {
                                val updatedOrd = merged.activeOrders.firstOrNull { it.id == prevCurId }
                                if (updatedOrd != null) {
                                    if (updatedOrd.tokenNumber != prevCurTok) {
                                        _curOrderToken.value = updatedOrd.tokenNumber
                                        tokenChangedFromTo = prevCurTok to updatedOrd.tokenNumber
                                    }
                                    if (updatedOrd.staffName.isNotBlank() && _curOrderStaffName.value.isBlank()) {
                                        _curOrderStaffName.value = updatedOrd.staffName
                                    }
                                }
                            }
                        }
                        checkNewPendingQrOrders(_db.value.pendingQrOrders)
                        if (newInterval != prevInterval) {
                            restartAutoSyncLoop()
                        }
                        val t = IstTime.timeShort(System.currentTimeMillis())
                        _syncState.value = SyncState.OK
                        _syncStatus.value = "Synced OK at $t · every ${newInterval}s"
                        if (tokenChangedFromTo != null) {
                            val (oldT, newT) = tokenChangedFromTo
                            showToast("Token # updated by server: #$oldT → #$newT")
                        } else if (upiUpdated && catalogUpdated) {
                            showToast("Menu, tables & UPI ID updated from Master!")
                        } else if (upiUpdated) {
                            showToast("UPI ID updated from Master!")
                        } else if (catalogUpdated) {
                            showToast("Menu, prices & tables updated from Master!")
                        } else if (!silent) {
                            showToast(
                                if (newInterval != prevInterval) "Synced! Refresh updated to ${newInterval}s"
                                else "Synced with host ($t)"
                            )
                        }
                    } catch (e: Exception) {
                        _syncState.value = SyncState.ERROR
                        _syncStatus.value = "Sync parse error"
                        if (!silent) showToast("Invalid response from host")
                    }
                }.onFailure { err ->
                    _syncState.value = SyncState.ERROR
                    _syncStatus.value = "Sync offline: ${err.message?.take(36)}"
                    if (!silent) showToast(err.message ?: "Sync failed")
                }
            } finally {
                _syncing.value = false
                if (pendingSyncAgain) {
                    val nextSilent = pendingSyncSilent
                    pendingSyncAgain = false
                    pendingSyncSilent = true
                    syncNow(silent = nextSilent)
                }
            }
        }
    }

    // ==================== BLUETOOTH PRINTER ====================
    fun refreshPairedPrinters() {
        val list = bt.listPairedPrinters()
        _pairedPrinters.value = list
        val mac = _db.value.settings.printerMac
        _printerConnected.value = bt.isConnectedTo(mac)
        _printerStatus.value = when {
            !bt.hasPermission() -> "Grant Bluetooth permission"
            !bt.isBluetoothEnabled() -> "Bluetooth is OFF"
            _printerConnected.value -> "Connected: ${_db.value.settings.printerName}"
            list.any { it.mac.equals(mac, true) } -> "Ready: ${_db.value.settings.printerName}"
            list.isNotEmpty() -> "Pick paired printer (${list.size})"
            else -> "Pair printer in phone BT settings"
        }
    }

    fun selectPrinter(p: PairedPrinter) {
        refreshDb { it.settings = it.settings.copy(printerMac = p.mac, printerName = p.name) }
        connectSelectedPrinter()
    }

    fun connectSelectedPrinter() {
        val s = _db.value.settings
        viewModelScope.launch {
            _printerStatus.value = "Connecting to ${s.printerName}…"
            val res = bt.connect(s.printerMac)
            res.onSuccess {
                _printerConnected.value = true
                _printerStatus.value = "Connected: ${s.printerName}"
                showToast(it)
            }.onFailure {
                _printerConnected.value = false
                _printerStatus.value = "Offline: ${s.printerName}"
                showToast(it.message ?: "Bluetooth connect failed")
            }
        }
    }

    fun disconnectPrinter() {
        viewModelScope.launch {
            bt.disconnect()
            _printerConnected.value = false
            refreshPairedPrinters()
            showToast("Printer disconnected")
        }
    }

    fun printSlip(slip: ReceiptPreviewData, openPreviewAfter: Boolean = false) {
        val s = _db.value.settings
        viewModelScope.launch {
            _printing.value = true
            val res = if (s.printerMode.equals("tcp-9100", true)) {
                bt.printTcpRaw(s.printerNetworkHost, s.printerNetworkPort, slip.rawBytes, copies = 1)
            } else {
                bt.printRaw(s.printerMac, slip.rawBytes, copies = 1)
            }
            _printing.value = false
            res.onSuccess { msg ->
                _printerConnected.value = true
                _printerStatus.value = "Connected: ${s.printerName}"
                showToast(msg)
                if (openPreviewAfter) _preview.value = slip.copy(statusMessage = msg)
            }.onFailure { err ->
                _printerConnected.value = false
                val m = err.message ?: "Print failed"
                showToast(m)
                _preview.value = slip.copy(statusMessage = m)
            }
        }
    }

    fun previewTestSlip() {
        _preview.value = EscPosFormatter.buildTestSlip(_db.value.settings)
            .copy(statusMessage = "Tap 'Print BT' when paper is loaded.")
    }

    fun printTestSlipNow() = printSlip(EscPosFormatter.buildTestSlip(_db.value.settings), openPreviewAfter = true)

    // ==================== TABLE GROUPING & MULTI-TABLE MERGE ====================
    fun getTableMode(spaceId: String): TableGroupMode =
        TableGroupMode.fromId(_db.value.tableModes[spaceId])

    fun setTableGroupMode(spaceId: String, mode: TableGroupMode) {
        val now = System.currentTimeMillis()
        refreshDb(triggerSync = true) { d ->
            d.tableModes[spaceId] = mode.id
            d.tableModeUpdatedAt[spaceId] = now
        }
        val spName = _db.value.spaces.firstOrNull { it.id == spaceId }?.name ?: spaceId
        showToast("$spName: ${mode.shortLabel}")
    }

    fun findMergedOrderForSpace(spaceId: String): OrderRecord? =
        _db.value.activeOrders.firstOrNull { spaceId in it.linkedSpaceIds }

    fun createMergedGroupOrder(spaceIds: List<String>, groupName: String) {
        val unique = spaceIds.distinct().sorted()
        if (unique.size < 2) {
            showToast("Select at least 2 tables for a big group")
            return
        }
        val dbNow = _db.value
        val occupied = unique.filter { sid ->
            dbNow.activeOrders.any { it.spaceId == sid || sid in it.linkedSpaceIds }
        }
        if (occupied.isNotEmpty()) {
            val names = occupied.mapNotNull { id -> dbNow.spaces.firstOrNull { it.id == id }?.name }.joinToString(", ")
            showToast("Clear/settle $names first before merging")
            return
        }
        val joinedNames = unique.mapNotNull { id -> dbNow.spaces.firstOrNull { it.id == id }?.name }.joinToString(" + ")
        val primary = unique.first()
        _sharedTableSpaceId.value = null
        _curSpaceId.value = primary
        _curSeatSlot.value = 0
        _curSeatLabel.value = "Big Group"
        _curLinkedSpaceIds.value = unique
        _curOrderId.value = null
        _draftItems.value = emptyList()
        _custName.value = groupName.trim()
        _custPhone.value = ""
        _guests.value = (unique.size * 4).coerceAtMost(30)
        _discVal.value = ""
        _discType.value = "flat"
        _applyGst.value = dbNow.settings.gstEnabledByDefault
        _tab.value = PosTab.BILLING
        showToast("Big Group opened: $joinedNames")
    }

    // ==================== FLOOR, SEATS & BILLING ====================
    fun onSpaceCardTap(space: DiningSpace) {
        val merged = findMergedOrderForSpace(space.id)
        if (merged != null) {
            openOrder(merged)
            return
        }
        if (space.isGroupableTable()) {
            _sharedTableSpaceId.value = space.id
        } else {
            openSpace(space.id, 0, "")
        }
    }

    fun openSpace(spaceId: String, seatSlot: Int = 0, seatLabel: String = "") {
        _sharedTableSpaceId.value = null
        val dbNow = _db.value
        val sp = dbNow.spaces.firstOrNull { it.id == spaceId }
        val merged = findMergedOrderForSpace(spaceId)
        if (merged != null) {
            openOrder(merged)
            return
        }
        val existing = when {
            spaceId == "PARCEL" -> null
            sp?.isGroupableTable() == true && seatSlot in 1..4 ->
                dbNow.activeOrders.firstOrNull { it.spaceId == spaceId && it.seatSlot == seatSlot && it.linkedSpaceIds.isEmpty() }
            else -> dbNow.activeOrders.firstOrNull { it.spaceId == spaceId && it.linkedSpaceIds.isEmpty() }
        }
        if (existing != null) {
            openOrder(existing)
        } else {
            _curSpaceId.value = spaceId
            _curSeatSlot.value = if (sp?.isGroupableTable() == true) seatSlot.coerceIn(1, 4) else 0
            _curSeatLabel.value = if (sp?.isGroupableTable() == true) seatLabel.ifBlank { "Seat ${seatSlot.coerceIn(1, 4)}" } else ""
            _curLinkedSpaceIds.value = emptyList()
            _curOrderId.value = null
            _curOrderStatus.value = "open"
            _curPaymentStatus.value = if (spaceId == "PARCEL") "cod" else ""
            _curOrderToken.value = 0
            _curOrderCreatedMs.value = 0L
            _curOrderStaffName.value = ""
            _showAreaPicker.value = false
            _draftItems.value = emptyList()
            _custName.value = ""
            _custPhone.value = ""
            _guests.value = when {
                spaceId == "PARCEL" -> 1
                seatLabel.contains("4") -> 4
                seatLabel.contains("3") -> 3
                seatLabel.contains("2") -> 2
                seatLabel.contains("Solo", true) -> 1
                sp?.isGroupableTable() == true -> 1
                else -> 2
            }
            _discVal.value = ""
            _discType.value = "flat"
            _applyGst.value = dbNow.settings.gstEnabledByDefault
        }
        _tab.value = PosTab.BILLING
    }

    fun openOrder(ord: OrderRecord) {
        _sharedTableSpaceId.value = null
        _curSpaceId.value = ord.spaceId
        _curSeatSlot.value = ord.seatSlot
        _curSeatLabel.value = ord.seatLabel
        _curLinkedSpaceIds.value = ord.linkedSpaceIds
        _curOrderId.value = ord.id
        _curOrderStatus.value = ord.status
        _curPaymentStatus.value = ord.paymentStatus.ifBlank { if (ord.orderType == "parcel" || ord.spaceId == "PARCEL") "cod" else "" }
        _curOrderToken.value = ord.tokenNumber
        _curOrderCreatedMs.value = ord.createdAtMs
        _curOrderStaffName.value = ord.staffName
        _draftItems.value = ord.items
        _custName.value = ord.customerName
        _custPhone.value = ord.customerPhone
        _guests.value = ord.guests
        _discVal.value = if (ord.discountValue > 0) ord.discountValue.toInt().toString() else ""
        _discType.value = ord.discountType
        _applyGst.value = ord.applyGst
        _tab.value = PosTab.BILLING
    }

    fun adjustItemVariant(item: MenuItem, variant: MenuVariant, delta: Int) {
        val cur = _draftItems.value.toMutableList()
        val idx = cur.indexOfFirst { it.menuItemId == item.id && it.variantLabel == variant.label && it.unitPrice == variant.price }
        if (idx >= 0) {
            val nextQty = cur[idx].quantity + delta
            if (nextQty <= 0) cur.removeAt(idx) else cur[idx] = cur[idx].copy(quantity = nextQty)
        } else if (delta > 0) {
            cur.add(OrderLineItem(PosRepository.shortId(), item.id, item.name, variant.label, item.diet, variant.price, delta))
        }
        _draftItems.value = cur
    }

    fun setItemVariantQty(item: MenuItem, variant: MenuVariant, exactQty: Int) {
        val clamped = exactQty.coerceIn(0, 999)
        val cur = _draftItems.value.toMutableList()
        val idx = cur.indexOfFirst { it.menuItemId == item.id && it.variantLabel == variant.label && it.unitPrice == variant.price }
        if (idx >= 0) {
            if (clamped <= 0) cur.removeAt(idx) else cur[idx] = cur[idx].copy(quantity = clamped)
        } else if (clamped > 0) {
            cur.add(OrderLineItem(PosRepository.shortId(), item.id, item.name, variant.label, item.diet, variant.price, clamped))
        }
        _draftItems.value = cur
    }

    fun setLineItemQty(lineId: String, exactQty: Int) {
        val clamped = exactQty.coerceIn(0, 999)
        val cur = _draftItems.value.toMutableList()
        val idx = cur.indexOfFirst { it.lineId == lineId }
        if (idx >= 0) {
            if (clamped <= 0) cur.removeAt(idx) else cur[idx] = cur[idx].copy(quantity = clamped)
            _draftItems.value = cur
        }
    }

    fun addCustomBeverage(name: String, price: Double, qty: Int = 1, saveToMenu: Boolean = false) {
        val cleanName = name.trim()
        if (cleanName.isEmpty() || price <= 0.0 || qty <= 0) {
            showToast("Enter drink name & valid price")
            return
        }
        val customId = "custom-bev-${cleanName.lowercase().replace(Regex("[^a-z0-9]+"), "-")}-${price.toInt()}"
        val cur = _draftItems.value.toMutableList()
        val idx = cur.indexOfFirst { it.menuItemId == customId && it.unitPrice == price }
        if (idx >= 0) {
            cur[idx] = cur[idx].copy(quantity = cur[idx].quantity + qty)
        } else {
            cur.add(OrderLineItem(PosRepository.shortId(), customId, cleanName, "Beverage", "veg", price, qty))
        }
        _draftItems.value = cur
        if (saveToMenu) {
            refreshDb(triggerSync = true) { d ->
                if (d.menuItems.none { it.name.equals(cleanName, true) && it.variants.any { v -> v.price == price } }) {
                    val id = "bm-bev-${PosRepository.shortId().take(6)}"
                    d.menuItems.add(0, MenuItem(id, "cat-beverages", cleanName, "Custom beverage", "veg", true, listOf(MenuVariant("$id-v1", "Regular", price))))
                }
            }
        }
        showToast("Added ${qty}× $cleanName (${BillingCalc.inr(price)})")
    }

    fun addCabinFeeLine(hours: Double) {
        val sp = _db.value.spaces.firstOrNull { it.id == _curSpaceId.value } ?: return
        if (sp.type != "cabin") return
        val rate = if (sp.cabinCharge > 0) sp.cabinCharge else _db.value.settings.cabinHourlyRate
        val fee = kotlin.math.round(rate * hours)
        val lbl = if (hours % 1.0 == 0.0) "${hours.toInt()} hr" else "$hours hrs"
        val cur = _draftItems.value.toMutableList()
        cur.removeAll { it.menuItemId == "cabin-fee" }
        cur.add(OrderLineItem("cab-${PosRepository.shortId()}", "cabin-fee", "${sp.name} Booking", lbl, "veg", fee, 1, sentToKitchenQty = 1))
        _draftItems.value = cur
        showToast("Added ${sp.name} fee (${BillingCalc.inr(fee)})")
    }

    fun currentTotals(): CalculatedTotals {
        val dv = _discVal.value.toDoubleOrNull() ?: 0.0
        return BillingCalc.compute(_draftItems.value, dv, _discType.value, _applyGst.value, _db.value.settings)
    }

    fun startOrAddRunningBill(): OrderRecord? {
        val ord = saveCurrentOrder(silent = true, forceStatus = "running", syncImmediately = true) ?: return null
        showToast("Added as (Running): ${ord.spaceName} (${ord.items.sumOf { it.quantity }} items)")
        return ord
    }

    fun saveCurrentOrder(silent: Boolean = false, forceStatus: String? = null, syncImmediately: Boolean = !silent): OrderRecord? {
        val items = _draftItems.value
        if (items.isEmpty()) {
            if (!silent) showToast("Add at least one dish first.")
            return null
        }
        var saved: OrderRecord? = null
        val dv = _discVal.value.toDoubleOrNull() ?: 0.0
        val staff = _staffName.value.ifBlank { "Staff" }
        refreshDb(triggerSync = syncImmediately) { d ->
            val sp = d.spaces.firstOrNull { it.id == _curSpaceId.value } ?: d.spaces.first()
            val linked = _curLinkedSpaceIds.value
            val slot = if (linked.size >= 2) 0 else if (sp.isGroupableTable()) _curSeatSlot.value.coerceIn(1, 4) else 0
            val sl = if (linked.size >= 2) "Big Group" else _curSeatLabel.value.ifBlank { if (slot > 0) "Seat $slot" else "" }
            val label = when {
                linked.size >= 2 -> linked.mapNotNull { id -> d.spaces.firstOrNull { it.id == id }?.name }.joinToString(" + ")
                sp.isGroupableTable() && slot in 1..4 -> "${sp.name} ($sl)"
                else -> sp.name
            }

            val idx = when {
                _curOrderId.value != null -> d.activeOrders.indexOfFirst { it.id == _curOrderId.value }
                linked.size >= 2 -> -1
                sp.isGroupableTable() -> d.activeOrders.indexOfFirst { it.spaceId == sp.id && it.seatSlot == slot && it.linkedSpaceIds.isEmpty() }
                sp.type != "parcel" -> d.activeOrders.indexOfFirst { it.spaceId == sp.id && it.linkedSpaceIds.isEmpty() }
                else -> -1
            }

            val ord = if (idx >= 0) {
                val effPayStatus = if (sp.type == "parcel") _curPaymentStatus.value.ifBlank { d.activeOrders[idx].paymentStatus.ifBlank { "cod" } } else d.activeOrders[idx].paymentStatus
                d.activeOrders[idx].copy(
                    spaceName = label,
                    seatSlot = slot,
                    seatLabel = sl,
                    linkedSpaceIds = linked,
                    status = forceStatus ?: d.activeOrders[idx].status,
                    paymentStatus = effPayStatus,
                    customerName = _custName.value.trim(),
                    customerPhone = _custPhone.value.trim(),
                    guests = _guests.value,
                    discountValue = dv,
                    discountType = _discType.value,
                    applyGst = _applyGst.value,
                    staffName = d.activeOrders[idx].staffName.ifBlank { staff },
                    deviceName = d.activeOrders[idx].deviceName.ifBlank { deviceName },
                    updatedAtMs = System.currentTimeMillis(),
                    items = items
                ).also { d.activeOrders[idx] = it }
            } else {
                OrderRecord(
                    id = PosRepository.shortId(),
                    tokenNumber = d.nextOrderToken++,
                    spaceId = sp.id,
                    spaceName = label,
                    orderType = if (sp.type == "parcel") "parcel" else "dine-in",
                    seatSlot = slot,
                    seatLabel = sl,
                    linkedSpaceIds = linked,
                    status = forceStatus ?: "open",
                    paymentStatus = if (sp.type == "parcel") _curPaymentStatus.value.ifBlank { "cod" } else "",
                    customerName = _custName.value.trim(),
                    customerPhone = _custPhone.value.trim(),
                    guests = _guests.value,
                    discountValue = dv,
                    discountType = _discType.value,
                    applyGst = _applyGst.value,
                    staffName = staff,
                    deviceName = deviceName,
                    items = items
                ).also { d.activeOrders.add(it) }
            }
            _curOrderId.value = ord.id
            _curOrderStatus.value = ord.status
            _curOrderToken.value = ord.tokenNumber
            _curOrderCreatedMs.value = ord.createdAtMs
            _curOrderStaffName.value = ord.staffName
            _curSeatSlot.value = slot
            _curSeatLabel.value = sl
            saved = ord
        }
        if (!silent) saved?.let { showToast("Saved ${it.spaceName} (#${it.tokenNumber})") }
        return saved
    }

    fun clearCurrentOrder() {
        val id = _curOrderId.value
        val linked = _curLinkedSpaceIds.value
        val now = System.currentTimeMillis()
        if (id != null) {
            refreshDb(triggerSync = true) { d ->
                val toRemove = d.activeOrders.filter { it.id == id || (linked.size >= 2 && it.linkedSpaceIds == linked) }.map { it.id }
                toRemove.forEach { oid -> d.deletedOrderIds[oid] = now }
                d.deletedOrderIds[id] = now
                d.activeOrders.removeAll { it.id == id || (linked.size >= 2 && it.linkedSpaceIds == linked) }
            }
        }
        resetDraft()
        _tab.value = PosTab.FLOOR
        showToast("Order cancelled & synced")
    }

    fun cancelOrderById(orderId: String) {
        val now = System.currentTimeMillis()
        refreshDb(triggerSync = true) { d ->
            d.deletedOrderIds[orderId] = now
            d.activeOrders.removeAll { it.id == orderId }
        }
        if (_curOrderId.value == orderId) resetDraft()
        showToast("Order cancelled")
    }

    // ==================== STAFF ATTENDANCE & CASH ADVANCES ====================
    fun markAttendance(staffId: String, dateIso: String, status: String) {
        val key = "$staffId|$dateIso"
        val now = System.currentTimeMillis()
        refreshDb(triggerSync = true) { d ->
            if (status.isBlank()) d.attendance.remove(key) else d.attendance[key] = status
            d.attendanceUpdatedAt[key] = now
        }
    }

    fun markAllPresentToday(dateIso: String = IstTime.todayIso()) {
        var count = 0
        val now = System.currentTimeMillis()
        refreshDb(triggerSync = true) { d ->
            d.staff.filter { it.active }.forEach { st ->
                val k = "${st.id}|$dateIso"
                d.attendance[k] = "P"
                d.attendanceUpdatedAt[k] = now
                count++
            }
        }
        showToast("Marked $count staff Present ($dateIso)")
    }

    fun addStaffAdvance(staffId: String, type: String, amount: Double, mode: String, dateIso: String, note: String): Boolean {
        if (amount <= 0.0) {
            showToast("Enter valid amount")
            return false
        }
        val member = _db.value.staff.firstOrNull { it.id == staffId } ?: run {
            showToast("Select a staff member")
            return false
        }
        val now = System.currentTimeMillis()
        val by = _staffName.value.ifBlank { "Staff" }
        var linkedExpId = ""
        refreshDb(triggerSync = true) { d ->
            if (type != "Bonus") {
                linkedExpId = "ex-${PosRepository.shortId()}"
                d.expenses.add(
                    0,
                    ExpenseRecord(
                        id = linkedExpId,
                        dateIso = dateIso,
                        category = "Staff / Advance",
                        title = "${member.name} ($type)",
                        amount = amount,
                        paymentMode = mode,
                        note = note.trim(),
                        staffName = by,
                        deviceName = deviceName,
                        createdAtMs = now
                    )
                )
            }
            d.staffAdvances.add(
                0,
                StaffAdvanceRecord(
                    id = "sa-${PosRepository.shortId()}",
                    staffId = member.id,
                    staffName = member.name,
                    dateIso = dateIso,
                    type = type,
                    amount = amount,
                    paymentMode = mode,
                    note = note.trim(),
                    linkedExpenseId = linkedExpId,
                    recordedBy = by,
                    deviceName = deviceName,
                    createdAtMs = now
                )
            )
        }
        showToast("Logged $type for ${member.name}: ${BillingCalc.inr(amount)}")
        return true
    }

    private fun resetDraft() {
        _curOrderId.value = null
        _curSpaceId.value = ""
        _curOrderStatus.value = "open"
        _curPaymentStatus.value = ""
        _curOrderToken.value = 0
        _curOrderCreatedMs.value = 0L
        _curOrderStaffName.value = ""
        _curLinkedSpaceIds.value = emptyList()
        _curSeatLabel.value = ""
        _draftItems.value = emptyList()
        _custName.value = ""
        _custPhone.value = ""
        _discVal.value = ""
    }

    fun transferCurrentOrder(targetSpaceId: String) {
        val ord = saveCurrentOrder(silent = true) ?: return
        val target = _db.value.spaces.firstOrNull { it.id == targetSpaceId } ?: return
        val newSlot = if (target.isGroupableTable()) {
            if (_db.value.activeOrders.any { target.id in it.linkedSpaceIds && it.id != ord.id }) {
                showToast("${target.name} is part of a merged big group!")
                return
            }
            val used = _db.value.activeOrders.filter { it.spaceId == target.id && it.linkedSpaceIds.isEmpty() && it.id != ord.id }.map { it.seatSlot }.toSet()
            (1..4).firstOrNull { it !in used } ?: run {
                showToast("${target.name} is full (4/4 customers)!")
                return
            }
        } else {
            if (target.type != "parcel" && _db.value.activeOrders.any { (it.spaceId == target.id || target.id in it.linkedSpaceIds) && it.id != ord.id }) {
                showToast("${target.name} is already occupied!")
                return
            }
            0
        }
        val newLabel = if (target.isGroupableTable()) "Seat $newSlot" else ""
        val newName = if (target.isGroupableTable()) "${target.name} ($newLabel)" else target.name
        refreshDb(triggerSync = true) { d ->
            val idx = d.activeOrders.indexOfFirst { it.id == ord.id }
            if (idx >= 0) {
                d.activeOrders[idx] = d.activeOrders[idx].copy(
                    spaceId = target.id, spaceName = newName, seatSlot = newSlot, seatLabel = newLabel,
                    linkedSpaceIds = emptyList(),
                    orderType = if (target.type == "parcel") "parcel" else "dine-in",
                    staffName = d.activeOrders[idx].staffName.ifBlank { _staffName.value.ifBlank { "Staff" } },
                    deviceName = d.activeOrders[idx].deviceName.ifBlank { deviceName },
                    updatedAtMs = System.currentTimeMillis()
                )
            }
        }
        _curSpaceId.value = target.id
        _curSeatSlot.value = newSlot
        _curSeatLabel.value = newLabel
        _curLinkedSpaceIds.value = emptyList()
        showToast("Moved order to $newName")
    }

    // ==================== PRINTING (MINIMAL NORMAL-HEIGHT KOT & QR-FREE BILL) ====================
    fun printKot() {
        val ord = saveCurrentOrder(silent = true, forceStatus = "running") ?: return
        var kotNo = 0
        var printItems: List<OrderLineItem> = emptyList()
        refreshDb(triggerSync = true) { d ->
            val unsent = ord.items.filter { it.quantity > it.sentToKitchenQty && it.menuItemId != "cabin-fee" }
                .map { it.copy(quantity = it.quantity - it.sentToKitchenQty) }
            printItems = if (unsent.isEmpty()) ord.items.filter { it.menuItemId != "cabin-fee" } else unsent
            kotNo = d.nextKotNumber++
            val idx = d.activeOrders.indexOfFirst { it.id == ord.id }
            if (idx >= 0) {
                val updated = d.activeOrders[idx].items.map { it.copy(sentToKitchenQty = it.quantity) }
                d.activeOrders[idx] = d.activeOrders[idx].copy(items = updated, status = "running", updatedAtMs = System.currentTimeMillis())
                _draftItems.value = updated
                _curOrderStatus.value = "running"
            }
        }
        if (printItems.isEmpty()) { showToast("No kitchen items to print."); return }
        val slip = EscPosFormatter.buildKotSlip(ord, printItems, kotNo, _db.value.settings)
        printSlip(slip, openPreviewAfter = true)
    }

    fun printEstimate(includeQr: Boolean = false) {
        if (_draftItems.value.isEmpty()) { showToast("Add dishes first."); return }
        val ord = saveCurrentOrder(silent = true) ?: return
        refreshDb(triggerSync = true) { d ->
            val idx = d.activeOrders.indexOfFirst { it.id == ord.id }
            if (idx >= 0) d.activeOrders[idx] = d.activeOrders[idx].copy(status = "billed", updatedAtMs = System.currentTimeMillis())
        }
        printSlip(EscPosFormatter.buildProformaFromOrder(ord, _db.value.settings, includeQr = includeQr), openPreviewAfter = true)
    }

    fun printEstimateWithQr() = printEstimate(includeQr = true)

    fun previewCurrentBill() {
        if (_draftItems.value.isEmpty()) { showToast("Add dishes first."); return }
        val ord = saveCurrentOrder(silent = true) ?: return
        _preview.value = EscPosFormatter.buildProformaFromOrder(ord, _db.value.settings)
            .copy(statusMessage = "58mm Preview — tap 'Print BT' to print.")
    }

    fun openSettleDialog() {
        if (_draftItems.value.isEmpty()) { showToast("Add dishes first."); return }
        saveCurrentOrder(silent = true)
        _showSettle.value = true
    }

    fun settleOrder(
        mode: String,
        cashTendered: Double,
        spCash: Double,
        spUpi: Double,
        spCard: Double,
        shouldPrint: Boolean,
        applyGstOverride: Boolean,
        customerPhoneOverride: String = "",
        onSettled: ((BillRecord, RestaurantSettings) -> Unit)? = null
    ) {
        _applyGst.value = applyGstOverride
        if (customerPhoneOverride.isNotBlank()) _custPhone.value = customerPhoneOverride.trim()
        val ord = saveCurrentOrder(silent = true) ?: return
        val s = _db.value.settings
        val t = BillingCalc.compute(ord.items, ord.discountValue, ord.discountType, applyGstOverride, s)
        val sp = _db.value.spaces.firstOrNull { it.id == ord.spaceId }
        val staff = _staffName.value.ifBlank { "Staff" }
        var createdBill: BillRecord? = null

        refreshDb(triggerSync = true) { d ->
            val bNo = d.nextBillNumber++
            val change = if (mode == "Cash" && cashTendered > t.grandTotal) cashTendered - t.grandTotal else 0.0
            val bill = BillRecord(
                id = ord.id, // unique match to drop settled order cleanly on sync
                billNumber = bNo,
                invoiceNo = "INV-$bNo",
                tokenNumber = ord.tokenNumber,
                spaceId = ord.spaceId,
                spaceName = ord.spaceName,
                spaceType = if (ord.linkedSpaceIds.size >= 2) "group" else sp?.type ?: "table",
                orderType = ord.orderType,
                customerName = ord.customerName,
                customerPhone = ord.customerPhone,
                guests = ord.guests,
                items = ord.items,
                subtotal = t.subtotal,
                discountAmount = t.discountAmount,
                discountType = ord.discountType,
                discountValue = ord.discountValue,
                gstApplied = applyGstOverride,
                cgstPercent = if (applyGstOverride) s.cgstPercent else 0.0,
                sgstPercent = if (applyGstOverride) s.sgstPercent else 0.0,
                cgstAmount = t.cgstAmount,
                sgstAmount = t.sgstAmount,
                roundOff = t.roundOff,
                grandTotal = t.grandTotal,
                paymentMode = mode,
                cashPaid = if (mode == "Split") spCash else if (mode == "Cash") t.grandTotal else 0.0,
                upiPaid = if (mode == "Split") spUpi else if (mode == "UPI") t.grandTotal else 0.0,
                cardPaid = if (mode == "Split") spCard else if (mode == "Card") t.grandTotal else 0.0,
                cashTendered = cashTendered,
                changeReturned = change,
                staffName = ord.staffName.ifBlank { staff },
                deviceName = ord.deviceName.ifBlank { deviceName },
                status = "paid",
                settledAtMs = System.currentTimeMillis()
            )
            d.bills.add(0, bill)
            d.activeOrders.removeAll { it.id == ord.id }
            val seatedIdx = d.bookings.indexOfFirst { it.spaceId == ord.spaceId && it.status == "seated" }
            if (seatedIdx >= 0) d.bookings[seatedIdx] = d.bookings[seatedIdx].copy(status = "completed")
            createdBill = bill
        }

        _showSettle.value = false
        resetDraft()
        _tab.value = PosTab.FLOOR

        createdBill?.let { b ->
            showToast(
                when {
                    onSettled != null -> "Settled ${b.invoiceNo} · Opening WhatsApp…"
                    shouldPrint -> "Settled ${b.invoiceNo} · Printing…"
                    else -> "Settled ${b.invoiceNo} (${BillingCalc.inr(b.grandTotal)}) — No Print"
                }
            )
            onSettled?.invoke(b, s)
            if (shouldPrint) {
                printSlip(EscPosFormatter.buildBillSlip(b, s, isProforma = false), openPreviewAfter = true)
            }
        }
    }

    // ==================== FLOOR-ONLY PREPAID TOKENS ====================
    fun issuePrepaidToken(
        items: List<OrderLineItem>,
        phone: String,
        name: String,
        paymentMode: String,
        applyGst: Boolean,
        shouldPrint: Boolean
    ): Boolean {
        if (items.isEmpty()) {
            showToast("Add at least one dish for the token")
            return false
        }
        val s = _db.value.settings
        val t = BillingCalc.compute(items, 0.0, "flat", applyGst, s)
        val staff = _staffName.value.ifBlank { "Staff" }
        var createdBill: BillRecord? = null

        refreshDb(triggerSync = true) { d ->
            val bNo = d.nextBillNumber++
            val tkn = d.nextOrderToken++
            val bill = BillRecord(
                id = "tok-${PosRepository.shortId()}",
                billNumber = bNo,
                invoiceNo = "INV-$bNo",
                tokenNumber = tkn,
                spaceId = "TOKEN",
                spaceName = "Prepaid Token #$tkn",
                spaceType = "token",
                orderType = "token",
                customerName = name.trim(),
                customerPhone = phone.trim(),
                guests = 1,
                items = items,
                subtotal = t.subtotal,
                discountAmount = 0.0,
                discountType = "flat",
                discountValue = 0.0,
                gstApplied = applyGst,
                cgstPercent = if (applyGst) s.cgstPercent else 0.0,
                sgstPercent = if (applyGst) s.sgstPercent else 0.0,
                cgstAmount = t.cgstAmount,
                sgstAmount = t.sgstAmount,
                roundOff = t.roundOff,
                grandTotal = t.grandTotal,
                paymentMode = paymentMode,
                cashPaid = if (paymentMode == "Cash") t.grandTotal else 0.0,
                upiPaid = if (paymentMode == "UPI") t.grandTotal else 0.0,
                cardPaid = if (paymentMode == "Card") t.grandTotal else 0.0,
                cashTendered = t.grandTotal,
                changeReturned = 0.0,
                staffName = staff,
                deviceName = deviceName,
                status = "paid",
                settledAtMs = System.currentTimeMillis()
            )
            d.bills.add(0, bill)
            createdBill = bill
        }

        _showTokenComposer.value = false
        createdBill?.let { b ->
            showToast("Token #${b.tokenNumber} collected (${BillingCalc.inr(b.grandTotal)})")
            if (shouldPrint) {
                val slip = EscPosFormatter.buildPrepaidTokenSlip(b.tokenNumber, b.items, b.customerPhone, b.customerName, b.settledAtMs, s)
                printSlip(slip, openPreviewAfter = true)
            }
        }
        return true
    }

    // ==================== CABIN BOOKINGS (₹300/hr, 30-min Slots) ====================
    fun createCabinBooking(spaceId: String, date: String, timeSlot: String, durationMin: Int, name: String, phone: String, guests: Int, occasion: String): Boolean {
        val dbNow = _db.value
        val cab = dbNow.spaces.firstOrNull { it.id == spaceId && it.type == "cabin" }
        if (cab == null) { showToast("Only Private Cabins can be booked."); return false }
        if (name.isBlank()) { showToast("Enter guest name."); return false }
        val start = IstTime.slotToMinutes(timeSlot)
        val end = start + durationMin
        val conflict = dbNow.bookings.any {
            it.spaceId == cab.id && it.date == date && it.status in listOf("confirmed", "seated") && run {
                val bs = IstTime.slotToMinutes(it.timeSlot)
                val be = bs + it.durationMinutes
                bs >= 0 && start < be && end > bs
            }
        }
        if (conflict) { showToast("${cab.name} overlaps an existing booking!"); return false }

        val rate = dbNow.settings.cabinHourlyRate
        val fee = kotlin.math.round(rate * (durationMin / 60.0))
        val bk = BookingRecord(
            id = "BM${Random.nextInt(10000, 99999)}", spaceId = cab.id, spaceName = cab.name,
            customerName = name.trim(), customerPhone = phone.trim(), date = date,
            timeSlot = timeSlot, durationMinutes = durationMin, hourlyRate = rate,
            bookingFee = fee, guests = guests.coerceIn(1, 6), occasion = occasion.trim(),
            staffName = _staffName.value.ifBlank { "Staff" }
        )
        refreshDb(triggerSync = true) { it.bookings.add(0, bk) }
        showToast("Booked ${cab.name} · ${IstTime.fmtSlot12(timeSlot)} · ${BillingCalc.inr(fee)}")
        return true
    }

    fun seatBooking(bookingId: String) {
        var openId: String? = null
        refreshDb(triggerSync = true) { d ->
            val idx = d.bookings.indexOfFirst { it.id == bookingId }
            if (idx < 0) return@refreshDb
            val b = d.bookings[idx]
            d.bookings[idx] = b.copy(status = "seated")
            val existing = d.activeOrders.firstOrNull { it.spaceId == b.spaceId }
            if (existing != null) {
                openId = existing.id
            } else {
                val hrs = b.durationMinutes / 60.0
                val hrLbl = if (hrs % 1.0 == 0.0) "${hrs.toInt()} hr" else "$hrs hrs"
                val feeItem = OrderLineItem("cab-${b.id}", "cabin-fee", "${b.spaceName} Booking", hrLbl, "veg", b.bookingFee, 1, sentToKitchenQty = 1)
                val ord = OrderRecord(
                    id = PosRepository.shortId(), tokenNumber = d.nextOrderToken++,
                    spaceId = b.spaceId, spaceName = b.spaceName, orderType = "dine-in",
                    customerName = b.customerName, customerPhone = b.customerPhone,
                    guests = b.guests, applyGst = d.settings.gstEnabledByDefault,
                    staffName = b.staffName.ifBlank { _staffName.value.ifBlank { "Staff" } },
                    deviceName = deviceName,
                    items = listOf(feeItem)
                )
                d.activeOrders.add(ord)
                openId = ord.id
            }
        }
        val target = _db.value.activeOrders.firstOrNull { it.id == openId }
        if (target != null) {
            openOrder(target)
            showToast("Seated ${target.spaceName} with cabin fee added!")
        }
    }

    fun cancelBooking(bookingId: String) {
        refreshDb(triggerSync = true) { d ->
            val idx = d.bookings.indexOfFirst { it.id == bookingId }
            if (idx >= 0) d.bookings[idx] = d.bookings[idx].copy(status = "cancelled")
        }
        showToast("Booking cancelled")
    }

    // ==================== DAILY EXPENSES REGISTER ====================
    fun addExpense(category: String, title: String, amount: Double, mode: String, note: String, dateIso: String = IstTime.todayIso()): Boolean {
        val cleanTitle = title.trim().ifBlank { category }
        if (amount <= 0.0) {
            showToast("Enter valid expense amount")
            return false
        }
        val ex = ExpenseRecord(
            id = "ex-${PosRepository.shortId()}",
            dateIso = dateIso,
            category = category.ifBlank { "Other" },
            title = cleanTitle,
            amount = amount,
            paymentMode = mode,
            note = note.trim(),
            staffName = _staffName.value.ifBlank { "Staff" },
            deviceName = deviceName,
            createdAtMs = System.currentTimeMillis()
        )
        refreshDb(triggerSync = true) { it.expenses.add(0, ex) }
        showToast("Logged expense: ${BillingCalc.inr(amount)}")
        return true
    }

    fun deleteExpense(id: String) {
        refreshDb(triggerSync = true) { d -> d.expenses.removeAll { it.id == id } }
        showToast("Expense removed")
    }

    fun acceptQrOrder(qrId: String) {
        stopQrOrderAlert()
        val now = System.currentTimeMillis()
        val staff = _staffName.value.ifBlank { "Staff" }
        var spaceLbl = ""
        refreshDb(triggerSync = true) { d ->
            val qIdx = d.pendingQrOrders.indexOfFirst { it.id == qrId }
            if (qIdx < 0) return@refreshDb
            val qr = d.pendingQrOrders[qIdx]
            if (qr.status != "pending") return@refreshDb
            spaceLbl = qr.spaceName
            val sp = d.spaces.firstOrNull { it.id == qr.spaceId }
            val isParcel = sp?.type == "parcel" || qr.spaceId.equals("PARCEL", ignoreCase = true)

            // Parcel QR orders always create a SEPARATE takeaway order (never merge two different customers!)
            val existingIdx = if (isParcel) -1 else d.activeOrders.indexOfFirst { it.spaceId == qr.spaceId || qr.spaceId in it.linkedSpaceIds }
            val newLines = qr.items.map { it.copy(lineId = PosRepository.shortId(), note = it.note.ifBlank { qr.note }, sentToKitchenQty = 0) }
            if (existingIdx >= 0) {
                val cur = d.activeOrders[existingIdx]
                d.activeOrders[existingIdx] = cur.copy(
                    status = "running",
                    customerName = cur.customerName.ifBlank { qr.customerName },
                    customerPhone = cur.customerPhone.ifBlank { qr.customerPhone },
                    items = cur.items + newLines,
                    updatedAtMs = now
                )
            } else {
                val tok = d.nextOrderToken++
                d.activeOrders.add(
                    0,
                    OrderRecord(
                        id = "ord-${PosRepository.shortId()}",
                        tokenNumber = tok,
                        spaceId = if (isParcel) "PARCEL" else qr.spaceId,
                        spaceName = if (isParcel) {
                            if (qr.customerName.isBlank()) "Parcel #$tok" else "Parcel · ${qr.customerName}"
                        } else {
                            sp?.name ?: qr.spaceName
                        },
                        orderType = if (isParcel) "parcel" else "dine-in",
                        seatSlot = if (!isParcel && sp?.type == "table") 1 else 0,
                        seatLabel = if (!isParcel && sp?.type == "table") "Group (4)" else "",
                        status = "running",
                        customerName = qr.customerName,
                        customerPhone = qr.customerPhone,
                        guests = if (isParcel) 1 else if (sp?.type == "cabin") 2 else 4,
                        applyGst = d.settings.gstEnabledByDefault,
                        notes = qr.note,
                        staffName = staff,
                        deviceName = deviceName,
                        createdAtMs = now,
                        updatedAtMs = now,
                        items = newLines
                    )
                )
            }
            d.pendingQrOrders[qIdx] = qr.copy(status = "accepted", handledBy = staff, updatedAtMs = now)
        }
        if (spaceLbl.isNotBlank()) showToast("Accepted QR order for $spaceLbl → (Running)")
    }

    fun rejectQrOrder(qrId: String) {
        stopQrOrderAlert()
        val now = System.currentTimeMillis()
        val staff = _staffName.value.ifBlank { "Staff" }
        refreshDb(triggerSync = true) { d ->
            val qIdx = d.pendingQrOrders.indexOfFirst { it.id == qrId }
            if (qIdx >= 0 && d.pendingQrOrders[qIdx].status == "pending") {
                d.pendingQrOrders[qIdx] = d.pendingQrOrders[qIdx].copy(status = "rejected", handledBy = staff, updatedAtMs = now)
            }
        }
        showToast("QR order rejected")
    }

    fun saveCounterBalance(dateIso: String, closingBalance: Double, note: String) {
        val cleanDate = dateIso.trim()
        if (cleanDate.isBlank()) return
        val rec = CounterBalanceRecord(
            dateIso = cleanDate,
            closingBalance = closingBalance.coerceAtLeast(0.0),
            note = note.trim(),
            staffName = _staffName.value.ifBlank { "Staff" },
            deviceName = deviceName,
            updatedAtMs = System.currentTimeMillis()
        )
        refreshDb(triggerSync = true) { d ->
            d.counterBalances[cleanDate] = rec
        }
        showToast("Saved end-of-day counter balance: ${BillingCalc.inr(rec.closingBalance)}")
    }

    fun shareExpensesCsv(monthYm: String, selectedDate: String) {
        val file = repo.exportExpensesCsvFile(_db.value, monthYm, selectedDate)
        shareFile(file, "text/csv", "Share ${IstTime.ymLabel(monthYm)} Expenses CSV")
    }

    // ==================== CALENDAR-MONTH NUMBERWISE LEDGER ====================
    fun buildLedger(
        monthYm: String = IstTime.currentYm(),
        selectedDate: String = "",
        mode: String = "all",
        staffFilter: String = "all",
        status: String = "all",
        query: String = "",
        asc: Boolean = true
    ): Triple<List<DaySummary>, List<LedgerRow>, Double> {
        val allBills = _db.value.bills
        val isAll = monthYm.equals("ALL", ignoreCase = true)
        val dayMeta = if (isAll) IstTime.lastDaysIso(5) else IstTime.daysInMonthIso(monthYm)
        val validDates = dayMeta.map { it.first }.toSet()

        val inWindow = when {
            selectedDate.isNotBlank() -> allBills.filter { IstTime.dateIso(it.settledAtMs) == selectedDate }
            isAll -> allBills
            else -> allBills.filter { validDates.contains(IstTime.dateIso(it.settledAtMs)) }
        }.sortedBy { it.billNumber }
        val summaries = dayMeta.map { (iso, lbl, wd) ->
            val dbills = allBills.filter { IstTime.dateIso(it.settledAtMs) == iso }.sortedBy { it.billNumber }
            val paid = dbills.filter { it.status == "paid" }
            DaySummary(
                date = iso, label = lbl, weekday = wd, totalBills = dbills.size,
                paidCount = paid.size, cancelledCount = dbills.size - paid.size,
                firstBill = dbills.firstOrNull()?.invoiceNo ?: "—",
                lastBill = dbills.lastOrNull()?.invoiceNo ?: "—",
                cash = paid.sumOf { if (it.paymentMode == "Split") it.cashPaid else if (it.paymentMode == "Cash") it.grandTotal else 0.0 },
                upi = paid.sumOf { if (it.paymentMode == "Split") it.upiPaid else if (it.paymentMode == "UPI") it.grandTotal else 0.0 },
                card = paid.sumOf { if (it.paymentMode == "Split") it.cardPaid else if (it.paymentMode == "Card") it.grandTotal else 0.0 },
                gst = paid.sumOf { it.cgstAmount + it.sgstAmount },
                netTotal = paid.sumOf { it.grandTotal }
            )
        }

        val term = query.trim().lowercase()
        val filtered = inWindow.filter { b ->
            if (selectedDate.isNotBlank() && IstTime.dateIso(b.settledAtMs) != selectedDate) return@filter false
            if (mode != "all" && !b.paymentMode.equals(mode, true)) return@filter false
            if (staffFilter != "all" && !b.staffName.equals(staffFilter, true)) return@filter false
            if (status != "all" && !b.status.equals(status, true)) return@filter false
            if (term.isNotEmpty()) {
                val hit = b.invoiceNo.lowercase().contains(term) || b.billNumber.toString().contains(term) ||
                    b.customerPhone.lowercase().contains(term) || b.customerName.lowercase().contains(term) ||
                    b.spaceName.lowercase().contains(term) || b.staffName.lowercase().contains(term) ||
                    b.deviceName.lowercase().contains(term)
                if (!hit) return@filter false
            }
            true
        }

        var running = 0.0
        val rowsAsc = filtered.map { b ->
            val paid = b.status == "paid"
            if (paid) running += b.grandTotal
            val cash = if (paid) (if (b.paymentMode == "Split") b.cashPaid else if (b.paymentMode == "Cash") b.grandTotal else 0.0) else 0.0
            val upi = if (paid) (if (b.paymentMode == "Split") b.upiPaid else if (b.paymentMode == "UPI") b.grandTotal else 0.0) else 0.0
            val card = if (paid) (if (b.paymentMode == "Split") b.cardPaid else if (b.paymentMode == "Card") b.grandTotal else 0.0) else 0.0
            LedgerRow(b, IstTime.dateIso(b.settledAtMs), IstTime.dateShort(b.settledAtMs), IstTime.timeShort(b.settledAtMs), b.cgstAmount + b.sgstAmount, b.items.sumOf { it.quantity }, cash, upi, card, running)
        }
        val ordered = if (asc) rowsAsc else rowsAsc.reversed()
        return Triple(summaries, ordered, running)
    }

    fun previewPastBill(bill: BillRecord) {
        _preview.value = EscPosFormatter.buildBillSlip(bill, _db.value.settings, isProforma = false)
            .copy(statusMessage = "Tap 'Print BT' to reprint.")
    }

    fun previewPastToken(bill: BillRecord) {
        _preview.value = EscPosFormatter.buildPrepaidTokenSlip(bill.tokenNumber, bill.items, bill.customerPhone, bill.customerName, bill.settledAtMs, _db.value.settings)
            .copy(statusMessage = "Prepaid token — tap 'Print BT' to print.")
    }

    fun cancelBill(billId: String, reason: String) {
        refreshDb(triggerSync = true) { d ->
            val idx = d.bills.indexOfFirst { it.id == billId }
            if (idx >= 0) d.bills[idx] = d.bills[idx].copy(status = "cancelled", cancelReason = reason.ifBlank { "Cancelled by staff" })
        }
        showToast("Bill cancelled")
    }

    // ==================== MENU, SETTINGS & SHARE ====================
    fun toggleMenuAvailability(itemId: String) {
        refreshDb(triggerSync = true) { d ->
            val idx = d.menuItems.indexOfFirst { it.id == itemId }
            if (idx >= 0) d.menuItems[idx] = d.menuItems[idx].copy(available = !d.menuItems[idx].available)
        }
    }

    fun addQuickDish(name: String, categoryId: String, diet: String, price: Double) {
        val id = "bm-m-${PosRepository.shortId().take(6)}"
        val item = MenuItem(id, categoryId, name.trim(), "", diet, true, listOf(MenuVariant("$id-v1", "Regular", price)))
        refreshDb(triggerSync = true) { it.menuItems.add(0, item) }
        showToast("Added $name (${BillingCalc.inr(price)})")
    }

    fun updateSettings(updated: RestaurantSettings) {
        refreshDb { d ->
            d.settings = updated
            if (d.spaces.isEmpty()) {
                d.spaces = PosRepository.defaultSpaces(updated.cabinHourlyRate)
            } else {
                d.spaces = d.spaces.map { sp ->
                    if (sp.type == "cabin") sp.copy(cabinCharge = updated.cabinHourlyRate) else sp
                }
            }
        }
        if (updated.syncHostEnabled && !syncManager.isHosting()) {
            startSyncHost(updated.syncPort, silent = true)
        } else if (!updated.syncHostEnabled && syncManager.isHosting()) {
            stopSyncHost()
        }
        restartAutoSyncLoop()
        showToast("Settings saved!")
    }

    fun shareLedgerCsv(monthYm: String, selectedDate: String) {
        val file = repo.exportLedgerCsvFile(_db.value, monthYm, selectedDate)
        shareFile(file, "text/csv", "Share ${IstTime.ymLabel(monthYm)} Bill Ledger")
    }

    fun shareJsonBackup() {
        val file = repo.exportJsonFile(_db.value)
        shareFile(file, "application/json", "Share My Restaurant Backup")
    }

    private fun shareFile(file: File, mime: String, chooserTitle: String) {
        try {
            val ctx = getApplication<Application>()
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(Intent.createChooser(intent, chooserTitle).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            showToast("Share failed: ${e.message}")
        }
    }
}
