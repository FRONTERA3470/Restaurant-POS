package com.universalpos.pos

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import kotlinx.coroutines.launch
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

class MainActivity : ComponentActivity() {
    private val vm: PosViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val uiScale by vm.uiTextScale.collectAsState()
            UniversalPosTheme(userScale = uiScale) {
                UniversalPosApp(vm)
            }
        }
    }
}

@Composable
fun UniversalPosApp(vm: PosViewModel) {
    val staffName by vm.staffName.collectAsState()
    if (staffName.isBlank()) {
        LoginScreen(vm)
        return
    }

    val tab by vm.tab.collectAsState()
    val db by vm.db.collectAsState()
    val connected by vm.printerConnected.collectAsState()
    val preview by vm.preview.collectAsState()
    val showSettle by vm.showSettle.collectAsState()
    val showTokenComposer by vm.showTokenComposer.collectAsState()
    val qrModal by vm.qrModal.collectAsState()
    val sharedTableId by vm.sharedTableSpaceId.collectAsState()
    val showAreaPicker by vm.showAreaPicker.collectAsState()
    val printing by vm.printing.collectAsState()
    val syncState by vm.syncState.collectAsState()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    val btPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { vm.refreshPairedPrinters() }

    val requestBtPerms = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            btPermLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN))
        }
    }

    LaunchedEffect(Unit) {
        if (!vm.bt.hasPermission()) requestBtPerms()
        else vm.refreshPairedPrinters()
    }

    // Back button: close side panel first, otherwise return to Floor tab (do NOT exit app!)
    BackHandler(enabled = drawerState.isOpen || tab != PosTab.FLOOR) {
        if (drawerState.isOpen) {
            scope.launch { drawerState.close() }
        } else {
            vm.setTab(PosTab.FLOOR)
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = Color(0xFF11100E),
                drawerContentColor = BmColors.TextPrimary,
                modifier = Modifier.width(276.dp)
            ) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    // Drawer Brand Header
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            Modifier.size(40.dp).border(1.5.dp, BmColors.Gold, CircleShape).background(BmColors.BgCard, CircleShape),
                            contentAlignment = Alignment.Center
                        ) { Text("POS", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 14.sp) }
                        Column(Modifier.weight(1f)) {
                            Text("MY RESTAURANT", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 16.sp, letterSpacing = 0.8.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("$staffName · ${vm.deviceName}", color = BmColors.TextSecondary, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    HorizontalDivider(color = BmColors.GoldBorder)

                    Text("MENU", color = BmColors.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, modifier = Modifier.padding(top = 6.dp, start = 6.dp))
                    listOf(
                        Triple(PosTab.CABINS, "◷", "Cabin Bookings"),
                        Triple(PosTab.EXPENSES, "−", "Daily Expenses"),
                        Triple(PosTab.STAFF, "☺", "Staff Attendance"),
                        Triple(PosTab.LEDGER, "▤", "Monthly Ledger"),
                        Triple(PosTab.SETTINGS, "⚙", "Settings")
                    ).forEach { (dest, icon, lbl) ->
                        DrawerNavRow(icon, lbl, selected = tab == dest) {
                            vm.setTab(dest)
                            scope.launch { drawerState.close() }
                        }
                    }

                    Spacer(Modifier.weight(1f))
                    HorizontalDivider(color = BmColors.GoldBorder)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Android v1.5.2", color = BmColors.TextMuted, fontSize = 10.5.sp)
                        OutlinedButton(
                            onClick = {
                                scope.launch { drawerState.close() }
                                vm.logoutStaff()
                            },
                            border = BorderStroke(1.dp, BmColors.Gold),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.height(36.dp)
                        ) {
                            Text("Switch Staff", color = BmColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    ) {
    Scaffold(
        containerColor = BmColors.BgDeep,
        topBar = {
            Surface(color = Color(0xFF090807), shadowElevation = 4.dp) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Clicking My Restaurant icon opens the side panel drawer!
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .clickable { scope.launch { drawerState.open() } }
                            .padding(end = 6.dp, top = 2.dp, bottom = 2.dp)
                    ) {
                        Box(
                            Modifier.size(34.dp).border(1.5.dp, BmColors.Gold, CircleShape).background(BmColors.BgCard, CircleShape),
                            contentAlignment = Alignment.Center
                        ) { Text("POS", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 12.sp) }
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("MY RESTAURANT", color = BmColors.TextPrimary, fontFamily = FontFamily.Serif, fontSize = 13.5.sp, letterSpacing = 0.7.sp, maxLines = 1, softWrap = false)
                                Text("☰", color = BmColors.Gold, fontSize = 11.sp)
                            }
                            Text("$staffName · ${vm.deviceName}".take(28), color = BmColors.Gold, fontSize = 8.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        // Multi-Phone Sync Pill: Blue=syncing, Green=OK, Red=failed, Neutral=idle
                        val syncBg = when (syncState) {
                            SyncState.SYNCING -> Color(0x2850A5F1)
                            SyncState.OK -> Color(0x2834C38F)
                            SyncState.ERROR -> Color(0x28E05252)
                            SyncState.IDLE -> BmColors.BgCard
                        }
                        val syncBorder = when (syncState) {
                            SyncState.SYNCING -> BmColors.Info
                            SyncState.OK -> BmColors.Ok
                            SyncState.ERROR -> BmColors.Danger
                            SyncState.IDLE -> BmColors.GoldBorder
                        }
                        val syncFg = when (syncState) {
                            SyncState.SYNCING -> BmColors.Info
                            SyncState.OK -> BmColors.Ok
                            SyncState.ERROR -> BmColors.Danger
                            SyncState.IDLE -> BmColors.TextSecondary
                        }
                        val syncLabel = if (syncState == SyncState.SYNCING) "…" else "SYNC"
                        Surface(
                            color = syncBg,
                            border = BorderStroke(1.dp, syncBorder),
                            shape = RoundedCornerShape(50),
                            modifier = Modifier.clickable { vm.syncNow(silent = false) }
                        ) {
                            Text(
                                syncLabel,
                                color = syncFg,
                                fontSize = 10.sp, fontWeight = FontWeight.Bold,
                                maxLines = 1, softWrap = false,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                            )
                        }

                        // On-Screen UPI QR button
                        Surface(
                            color = BmColors.GoldSoft,
                            border = BorderStroke(1.dp, BmColors.Gold),
                            shape = RoundedCornerShape(50),
                            modifier = Modifier.clickable {
                                val amt = if (tab == PosTab.BILLING && vm.currentTotals().grandTotal > 0) vm.currentTotals().grandTotal else 0.0
                                vm.openQrModal(amt, if (amt > 0) vm.currentAreaLabel() else "Counter Payment", editable = amt == 0.0)
                            }
                        ) {
                            Text("QR", color = BmColors.GoldBright, fontSize = 10.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, softWrap = false, modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp))
                        }

                        // Bluetooth Printer Pill
                        Surface(
                            color = if (connected) Color(0x2834C38F) else Color(0x28F1B44C),
                            border = BorderStroke(1.dp, if (connected) BmColors.Ok else BmColors.Warn),
                            shape = RoundedCornerShape(50),
                            modifier = Modifier.clickable { vm.setTab(PosTab.SETTINGS) }
                        ) {
                            Row(Modifier.padding(horizontal = 8.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Box(Modifier.size(6.dp).background(if (connected) BmColors.Ok else BmColors.Warn, CircleShape))
                                Text(if (connected) "BT OK" else "BT", color = if (connected) BmColors.Ok else BmColors.Warn, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }
        },
        bottomBar = {
            NavigationBar(containerColor = Color(0xFF090807), tonalElevation = 0.dp) {
                PosTab.entries.filter { it.inBottomBar }.forEach { t ->
                    val active = tab == t
                    NavigationBarItem(
                        selected = active,
                        onClick = { vm.setTab(t) },
                        icon = {
                            val glyph = when (t) {
                                PosTab.FLOOR -> "▦"
                                PosTab.BILLING -> "₹"
                                PosTab.CABINS -> "◷"
                                else -> "▦"
                            }
                            Text(glyph, fontSize = 17.sp, color = if (active) BmColors.TextDark else BmColors.Gold)
                        },
                        label = {
                            Text(
                                t.label,
                                fontSize = 11.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal
                            )
                        },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = BmColors.TextDark,
                            selectedTextColor = BmColors.Gold,
                            unselectedTextColor = BmColors.TextSecondary,
                            indicatorColor = BmColors.Gold
                        )
                    )
                }
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (tab) {
                PosTab.FLOOR -> FloorScreen(vm)
                PosTab.BILLING -> BillingScreen(vm)
                PosTab.CABINS -> CabinsScreen(vm)
                PosTab.EXPENSES -> ExpensesScreen(vm)
                PosTab.STAFF -> StaffAttendanceScreen(vm)
                PosTab.LEDGER -> LedgerScreen(vm)
                PosTab.SETTINGS -> SettingsScreen(vm, requestBtPerms)
            }
        }
    }
    }

    preview?.let { data ->
        ReceiptPreviewDialog(
            data = data,
            printing = printing,
            onDismiss = { vm.dismissPreview() },
            onPrint = { vm.printSlip(data, openPreviewAfter = false) }
        )
    }

    if (showSettle) SettleDialog(vm)

    if (showTokenComposer) TokenComposerDialog(vm) { vm.dismissTokenComposer() }

    if (showAreaPicker) {
        StartBillAreaPickerDialog(
            vm = vm,
            onDismiss = { vm.dismissAreaPicker() }
        )
    }

    qrModal?.let { (amount, label, editable) ->
        QrScreenDialog(vm, amount, label, editable) { vm.dismissQrModal() }
    }

    sharedTableId?.let { tid ->
        SharedTableDialog(vm, tid) { vm.dismissSharedTable() }
    }

    val pendingQrDialog = db.pendingQrOrders.filter { it.status == "pending" }.sortedBy { it.createdAtMs }
    if (pendingQrDialog.isNotEmpty()) {
        IncomingQrOrderDialog(
            orders = pendingQrDialog,
            onAccept = { vm.acceptQrOrder(it) },
            onReject = { vm.rejectQrOrder(it) }
        )
    }
}

@Composable
private fun StartBillAreaPickerDialog(
    vm: PosViewModel,
    onDismiss: () -> Unit
) {
    val db by vm.db.collectAsState()
    val tables = db.spaces.filter { it.type == "table" }
    val cabins = db.spaces.filter { it.type == "cabin" }
    val outdoors = db.spaces.filter { it.type == "outdoor" }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
            border = BorderStroke(1.5.dp, BmColors.GoldBorderStrong),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .widthIn(max = 460.dp)
                .heightIn(max = 620.dp)
        ) {
            Column(
                Modifier
                    .padding(14.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Start / Open Bill",
                            color = BmColors.Gold,
                            fontFamily = FontFamily.Serif,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Choose Table, Cabin, Outdoor, Takeaway / Parcel or Token",
                            color = BmColors.TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                    TextButton(onClick = onDismiss) { Text("✕", color = BmColors.TextSecondary, fontSize = 16.sp) }
                }

                // Quick Takeaway / Parcel / Prepaid Token row
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            onDismiss()
                            vm.openSpace("PARCEL", seatSlot = 0, seatLabel = "")
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = BmColors.Info, contentColor = Color.White),
                        shape = RoundedCornerShape(9.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Parcel / Takeaway", fontSize = 11.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Button(
                        onClick = {
                            onDismiss()
                            vm.openTokenComposer()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = BmColors.Warn, contentColor = BmColors.TextDark),
                        shape = RoundedCornerShape(9.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Prepaid Token", fontSize = 11.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                @Composable
                fun SpaceGroupSection(title: String, list: List<DiningSpace>) {
                    Text(
                        title,
                        color = BmColors.Gold,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        list.forEach { sp ->
                            val occ = db.activeOrders.any { it.spaceId == sp.id || sp.id in it.linkedSpaceIds }
                            Surface(
                                color = if (occ) Color(0x28FF9C42) else BmColors.BgDeep,
                                border = BorderStroke(1.dp, if (occ) Color(0xFFFF9C42) else BmColors.GoldBorder),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.clickable {
                                    onDismiss()
                                    vm.onSpaceCardTap(sp)
                                }
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(sp.name, color = BmColors.GoldBright, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    Text(
                                        if (occ) "ACTIVE" else "FREE",
                                        color = if (occ) Color(0xFFFFCA8A) else BmColors.Ok,
                                        fontSize = 9.5.sp,
                                        fontWeight = FontWeight.ExtraBold
                                    )
                                }
                            }
                        }
                    }
                }

                SpaceGroupSection("TABLES", tables)
                SpaceGroupSection("PRIVATE CABINS", cabins)
                SpaceGroupSection("OUTDOOR SEATING", outdoors)
            }
        }
    }
}

@Composable
private fun IncomingQrOrderDialog(
    orders: List<PendingQrOrder>,
    onAccept: (String) -> Unit,
    onReject: (String) -> Unit
) {
    val q = orders.first()
    Dialog(
        onDismissRequest = { /* Require explicit Accept or Reject */ },
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false, usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = Color(0xFF141C17),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(2.dp, BmColors.Ok),
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 440.dp)
                .heightIn(max = 600.dp)
        ) {
            Column(Modifier.fillMaxWidth()) {
                // TOP: Table/Cabin + Customer Name & Mobile Number
                Surface(color = Color(0xFF163727), modifier = Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.size(9.dp).background(BmColors.Ok, CircleShape))
                                Text(
                                    "NEW QR ORDER",
                                    color = Color(0xFF7BF2C4),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    letterSpacing = 0.8.sp
                                )
                            }
                            if (orders.size > 1) {
                                Surface(
                                    color = BmColors.Ok.copy(0.2f),
                                    border = BorderStroke(1.dp, BmColors.Ok),
                                    shape = RoundedCornerShape(999.dp)
                                ) {
                                    Text(
                                        "1 of ${orders.size} waiting",
                                        color = Color(0xFFBFFFE3),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                        Text(
                            q.spaceName,
                            color = BmColors.GoldBright,
                            fontFamily = FontFamily.Serif,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                q.customerName.ifBlank { "Guest" },
                                color = Color(0xFFF6FFFB),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            if (q.customerPhone.isNotBlank()) {
                                Text(
                                    q.customerPhone,
                                    color = Color(0xFF7AC4FF),
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(color = BmColors.Ok.copy(0.45f), thickness = 1.dp)

                // MIDDLE: Ordered Items + Note + Total
                Column(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    q.items.forEach { it ->
                        val lineTot = it.unitPrice * it.quantity
                        val vLbl = if (it.variantLabel.isNotBlank() && it.variantLabel != "Regular") " · ${it.variantLabel}" else ""
                        Surface(
                            color = Color(0xFF0E1310),
                            border = BorderStroke(1.dp, BmColors.Gold.copy(0.22f)),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = 9.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.Top
                            ) {
                                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text(
                                        "${it.quantity}× ${it.name}",
                                        color = BmColors.TextPrimary,
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        "${BillingCalc.inr(it.unitPrice)} each$vLbl" + (if (it.note.isNotBlank()) " · ${it.note}" else ""),
                                        color = BmColors.TextSecondary,
                                        fontSize = 11.sp
                                    )
                                }
                                Text(
                                    BillingCalc.inr(lineTot),
                                    color = BmColors.GoldBright,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                    if (q.note.isNotBlank()) {
                        Surface(
                            color = BmColors.Warn.copy(0.12f),
                            border = BorderStroke(1.dp, BmColors.Warn.copy(0.55f)),
                            shape = RoundedCornerShape(9.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                "Note: ${q.note}",
                                color = Color(0xFFFFD992),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                            )
                        }
                    }
                    HorizontalDivider(color = BmColors.Gold.copy(0.3f), modifier = Modifier.padding(top = 4.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "ORDER TOTAL",
                            color = BmColors.TextSecondary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 0.6.sp
                        )
                        Text(
                            BillingCalc.inr(q.estimatedTotal),
                            color = BmColors.GoldBright,
                            fontFamily = FontFamily.Serif,
                            fontSize = 21.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // BOTTOM: Reject & Accept Buttons
                HorizontalDivider(color = BmColors.Ok.copy(0.3f), thickness = 1.dp)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF0F1612))
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = { onReject(q.id) },
                        border = BorderStroke(1.5.dp, BmColors.Danger),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f).height(46.dp)
                    ) {
                        Text("Reject", color = BmColors.Danger, fontSize = 14.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, softWrap = false)
                    }
                    Button(
                        onClick = { onAccept(q.id) },
                        colors = ButtonDefaults.buttonColors(containerColor = BmColors.Ok, contentColor = BmColors.TextDark),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1.25f).height(46.dp)
                    ) {
                        Text("Accept", fontSize = 14.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

// ==================== SIDE PANEL DRAWER ITEM ====================
@Composable
private fun DrawerNavRow(icon: String, label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        color = if (selected) BmColors.Gold else Color.Transparent,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().height(46.dp).clickable(onClick = onClick)
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                icon,
                color = if (selected) BmColors.TextDark else BmColors.Gold,
                fontSize = 17.sp,
                modifier = Modifier.width(22.dp),
                textAlign = TextAlign.Center
            )
            Text(
                label,
                color = if (selected) BmColors.TextDark else BmColors.TextPrimary,
                fontSize = 14.sp,
                fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

// ==================== REQUIRED STAFF NAME LOGIN SCREEN ====================
@Composable
fun LoginScreen(vm: PosViewModel) {
    val scope = rememberCoroutineScope()
    val db by vm.db.collectAsState()
    val masterUrl = db.settings.syncRemoteUrl
    val otpClient = remember { SyncManager { "{}" } }
    var name by remember { mutableStateOf("") }
    var otpRequired by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf("") }
    var otpCode by remember { mutableStateOf("") }
    var otpMsg by remember { mutableStateOf("") }
    var errMsg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(masterUrl) {
        if (masterUrl.isNotBlank()) otpRequired = otpClient.fetchStaffOtpRequired(masterUrl)
    }

    Box(
        Modifier.fillMaxSize().background(BmColors.BgDeep).padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
            border = BorderStroke(1.4.dp, BmColors.GoldBorderStrong),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    Modifier.size(64.dp).border(2.dp, BmColors.Gold, CircleShape).background(BmColors.BgDeep, CircleShape),
                    contentAlignment = Alignment.Center
                ) { Text("POS", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 24.sp) }

                Text("MY RESTAURANT POS", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 22.sp, letterSpacing = 1.sp)
                Text(if (otpRequired) "Staff Sign-In (OTP Required)" else "Staff Sign-In", color = BmColors.TextPrimary, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    if (otpRequired) "Enter your name and verify with the 6-digit OTP sent to your mobile number or email."
                    else "Enter your name to begin billing. Syncs live with your Master Server on Wi-Fi or 4G/5G.",
                    color = BmColors.TextSecondary, fontSize = 12.sp, textAlign = TextAlign.Center
                )

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Enter Your Name *") },
                    placeholder = { Text("e.g. Rahul, Manager, Counter 1") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = bmFieldColors()
                )

                if (otpRequired) {
                    OutlinedTextField(
                        value = target,
                        onValueChange = { target = it },
                        label = { Text("Staff Mobile or Email") },
                        placeholder = { Text("+91 98XXXXXXXX or staff@example.com") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = bmFieldColors()
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = otpCode,
                            onValueChange = { otpCode = it.filter(Char::isDigit).take(6) },
                            label = { Text("6-digit OTP *") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            colors = bmFieldColors()
                        )
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    errMsg = ""; otpMsg = "Sending OTP…"
                                    otpClient.sendStaffOtp(masterUrl, name, target)
                                        .onSuccess { otpMsg = it }
                                        .onFailure { errMsg = it.message ?: "Could not send OTP"; otpMsg = "" }
                                }
                            },
                            border = BorderStroke(1.dp, BmColors.Gold),
                            modifier = Modifier.height(50.dp)
                        ) { Text("Send", color = BmColors.Gold, fontWeight = FontWeight.Bold) }
                    }
                    if (otpMsg.isNotBlank()) Text(otpMsg, color = BmColors.Ok, fontSize = 11.sp)
                }
                if (errMsg.isNotBlank()) Text(errMsg, color = BmColors.Danger, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)

                Surface(color = BmColors.BgDeep, border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Detected Device", color = BmColors.TextMuted, fontSize = 11.5.sp)
                        Text(vm.deviceName, color = BmColors.Info, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                    }
                }

                Button(
                    onClick = {
                        if (name.trim().length < 2) { errMsg = "Enter your name (at least 2 chars)."; return@Button }
                        if (!otpRequired) { vm.loginStaff(name); return@Button }
                        busy = true; errMsg = ""
                        scope.launch {
                            otpClient.verifyStaffLoginOtp(masterUrl, name, target, otpCode, vm.deviceName)
                                .onSuccess { vm.loginStaff(name) }
                                .onFailure { errMsg = it.message ?: "Invalid OTP" }
                            busy = false
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark)
                ) { Text(if (busy) "VERIFYING…" else "ENTER POS", fontWeight = FontWeight.ExtraBold, fontSize = 14.sp, letterSpacing = 1.sp) }
            }
        }
    }
}

// ==================== FLOOR SCREEN (CONCURRENT BILLS, TABLES, OUTDOOR, FLOOR-ONLY TOKENS) ====================
@Composable
fun FloorScreen(vm: PosViewModel) {
    val db by vm.db.collectAsState()
    val today = remember { IstTime.todayIso() }
    val todayBills = db.bills.filter { it.status == "paid" && IstTime.dateIso(it.settledAtMs) == today }
    val rev = todayBills.sumOf { it.grandTotal }
    val cash = todayBills.sumOf { if (it.paymentMode == "Split") it.cashPaid else if (it.paymentMode == "Cash") it.grandTotal else 0.0 }
    val upi = todayBills.sumOf { if (it.paymentMode == "Split") it.upiPaid else if (it.paymentMode == "UPI") it.grandTotal else 0.0 }
    val todayExp = db.expenses.filter { it.dateIso == today }.sumOf { it.amount }
    val todayTokens = todayBills.filter { it.orderType == "token" }.take(6)

    val cabins = db.spaces.filter { it.type == "cabin" }
    val tables = db.spaces.filter { it.type == "table" }
    val outdoor = db.spaces.filter { it.type == "outdoor" }
    val parcels = db.activeOrders.filter { it.orderType == "parcel" }
    val allOpen = db.activeOrders.sortedByDescending { it.updatedAtMs }
    var showRunningPicker by remember { mutableStateOf(false) }
    var editCustTarget by remember { mutableStateOf<Triple<String, Pair<String, String>, (String, String) -> Unit>?>(null) }
    var tablesExpanded by remember { mutableStateOf(true) }
    var cabinsExpanded by remember { mutableStateOf(true) }
    var outdoorExpanded by remember { mutableStateOf(true) }

    val cabinActive = cabins.count { c -> db.activeOrders.any { it.spaceId == c.id } }
    val tableActive = tables.count { t -> db.activeOrders.any { it.spaceId == t.id || t.id in it.linkedSpaceIds } }
    val outdoorActive = outdoor.count { o -> db.activeOrders.any { it.spaceId == o.id } }

    LazyColumn(
        Modifier.fillMaxSize().background(BmColors.BgDeep),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // KPI Row (Running Bills only — Today Sales removed from Floor per user request)
        item {
            val runningTotal = allOpen.sumOf { BillingCalc.compute(it.items, it.discountValue, it.discountType, it.applyGst, db.settings).grandTotal }
            val runningCnt = allOpen.count { it.status == "running" }
            KpiCard(
                "Running Bills",
                "${allOpen.size} (${BillingCalc.inr(runningTotal)})",
                "$runningCnt actively serving · Today Exp ${BillingCalc.inr(todayExp)}",
                Modifier.fillMaxWidth()
            )
        }

        // Quick Action Row directly BELOW Running Bills KPI
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(
                    onClick = { showRunningPicker = true },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF9E5210), contentColor = Color(0xFFFFE1BF)),
                    border = BorderStroke(1.dp, Color(0xFFFF9C42)),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 9.dp),
                    shape = RoundedCornerShape(9.dp),
                    modifier = Modifier.weight(1.15f)
                ) { Text("+ Running", fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                Button(
                    onClick = { vm.openTokenComposer() },
                    colors = ButtonDefaults.buttonColors(containerColor = BmColors.Warn, contentColor = BmColors.TextDark),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 9.dp),
                    shape = RoundedCornerShape(9.dp),
                    modifier = Modifier.weight(1f)
                ) { Text("+ Token", fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                Button(
                    onClick = { vm.openSpace("PARCEL", 0) },
                    colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 9.dp),
                    shape = RoundedCornerShape(9.dp),
                    modifier = Modifier.weight(1f)
                ) { Text("+ Parcel", fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            }
        }

        // Incoming Guest QR Table Orders Approval Banner (from Extender Wi-Fi)
        val pendingQr = db.pendingQrOrders.filter { it.status == "pending" }
        if (pendingQr.isNotEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF16241C)),
                    border = BorderStroke(1.5.dp, BmColors.Ok),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "INCOMING QR ORDERS (${pendingQr.size} WAITING)",
                            color = BmColors.Ok,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 0.8.sp
                        )
                        pendingQr.forEach { q ->
                            Surface(
                                color = BmColors.BgDeep,
                                border = BorderStroke(1.dp, BmColors.Ok.copy(0.6f)),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        val qWho = listOf(q.customerName, q.customerPhone).filter { it.isNotBlank() }.joinToString(" · ")
                                        Text(
                                            q.spaceName + (if (qWho.isNotBlank()) " · $qWho" else ""),
                                            color = BmColors.GoldBright, fontWeight = FontWeight.Bold, fontSize = 12.5.sp,
                                            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                                        )
                                        Text(BillingCalc.inr(q.estimatedTotal), color = BmColors.Ok, fontFamily = FontFamily.Serif, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Text(
                                        q.items.joinToString(", ") { "${it.quantity}× ${it.name}" },
                                        color = BmColors.TextSecondary, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis
                                    )
                                    if (q.note.isNotBlank()) {
                                        Text("Note: ${q.note}", color = BmColors.Warn, fontSize = 10.5.sp)
                                    }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = { vm.rejectQrOrder(q.id) },
                                            border = BorderStroke(1.dp, BmColors.Danger),
                                            contentPadding = PaddingValues(horizontal = 8.dp),
                                            modifier = Modifier.weight(0.9f).height(38.dp)
                                        ) { Text("Reject", color = BmColors.Danger, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                                        Button(
                                            onClick = { vm.acceptQrOrder(q.id) },
                                            colors = ButtonDefaults.buttonColors(containerColor = BmColors.Ok, contentColor = BmColors.TextDark),
                                            contentPadding = PaddingValues(horizontal = 8.dp),
                                            modifier = Modifier.weight(1.3f).height(38.dp)
                                        ) { Text("Accept → Running", fontSize = 11.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, softWrap = false) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Live Concurrent Open Bills Strip (multiple tables/staff working at same time!)
        if (allOpen.isNotEmpty()) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("RUNNING & OPEN BILLS (${allOpen.size} ACTIVE — TAP TO ADD OR SETTLE)", color = Color(0xFFFFBA75), fontSize = 10.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.0.sp)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        allOpen.forEach { ord ->
                            val t = BillingCalc.compute(ord.items, ord.discountValue, ord.discountType, ord.applyGst, db.settings).grandTotal
                            val isRun = ord.status == "running"
                            Surface(
                                color = BmColors.BgCardSelected,
                                border = BorderStroke(1.2.dp, if (ord.linkedSpaceIds.size >= 2) BmColors.Info else if (isRun) Color(0xFFFF9C42) else BmColors.Warn),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.widthIn(min = 148.dp).clickable { vm.openOrder(ord) }
                            ) {
                                Column(Modifier.padding(10.dp)) {
                                    Text(
                                        (if (isRun) "● RUN · " else "") + ord.spaceName,
                                        color = if (isRun) Color(0xFFFFCA8A) else BmColors.GoldBright,
                                        fontWeight = FontWeight.Bold, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                                    )
                                    Text(BillingCalc.inr(t), color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 17.sp)
                                    val iq = ord.items.sumOf { it.quantity }
                                    Text(
                                        "$iq ${if (iq == 1) "item" else "items"} · ${IstTime.elapsed(ord.createdAtMs)} · ${ord.staffName.ifBlank { "Staff" }}",
                                        color = BmColors.TextSecondary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Collapsible Floor Sections: 1st Tables, 2nd Cabins, 3rd Outdoor
        item {
            FloorCollapseHeader(
                title = "SHARED TABLES (TABLE 1 – 4)",
                occupied = tableActive,
                total = tables.size,
                expanded = tablesExpanded,
                onToggle = { tablesExpanded = !tablesExpanded }
            )
        }
        if (tablesExpanded) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    tables.chunked(2).forEach { pair ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            pair.forEach { sp ->
                                val mergedOrd = vm.findMergedOrderForSpace(sp.id)
                                val tableOrders = db.activeOrders.filter { it.spaceId == sp.id && it.linkedSpaceIds.isEmpty() }.sortedBy { it.seatSlot }
                                val mode = TableGroupMode.fromId(db.tableModes[sp.id])
                                SharedTableTile(sp, mode, mergedOrd, tableOrders, db.settings, Modifier.weight(1f), onOpenOrder = { vm.openOrder(it) }) { vm.onSpaceCardTap(sp) }
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        item {
            FloorCollapseHeader(
                title = "PRIVATE CABINS (₹${db.settings.cabinHourlyRate.toInt()}/HR)",
                occupied = cabinActive,
                total = cabins.size,
                expanded = cabinsExpanded,
                onToggle = { cabinsExpanded = !cabinsExpanded }
            )
        }
        if (cabinsExpanded) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    cabins.chunked(2).forEach { pair ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            pair.forEach { sp ->
                                val ord = db.activeOrders.firstOrNull { it.spaceId == sp.id }
                                SpaceTile(sp, ord, db.settings, Modifier.weight(1f), onOpenOrder = { vm.openOrder(it) }) { vm.onSpaceCardTap(sp) }
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        item {
            FloorCollapseHeader(
                title = "OUTDOOR SEATING (OUTDOOR 1 – 5)",
                occupied = outdoorActive,
                total = outdoor.size,
                expanded = outdoorExpanded,
                onToggle = { outdoorExpanded = !outdoorExpanded }
            )
        }
        if (outdoorExpanded) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    outdoor.chunked(2).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { sp ->
                                val ord = db.activeOrders.firstOrNull { it.spaceId == sp.id }
                                SpaceTile(sp, ord, db.settings, Modifier.weight(1f), onOpenOrder = { vm.openOrder(it) }) { vm.onSpaceCardTap(sp) }
                            }
                            if (row.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        // PREPAID TOKENS & ACTIVE PARCELS LIST (Buttons moved up below KPI row!)
        if (todayTokens.isNotEmpty() || parcels.isNotEmpty()) {
            item {
                Text("TODAY'S PREPAID TOKENS & PARCELS", color = BmColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
            }
        }

        if (todayTokens.isNotEmpty()) {
            item {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    todayTokens.forEach { tok ->
                        val tokWho = listOf(tok.customerName, tok.customerPhone).filter { it.isNotBlank() }.joinToString(" · ")
                        Surface(
                            color = BmColors.BgCard,
                            border = BorderStroke(1.dp, BmColors.Warn.copy(0.65f)),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.widthIn(min = 148.dp).clickable { vm.previewPastToken(tok) }
                        ) {
                            Column(Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text("TOKEN #${tok.tokenNumber} · PREPAID", color = BmColors.Warn, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text(BillingCalc.inr(tok.grandTotal), color = BmColors.GoldBright, fontFamily = FontFamily.Serif, fontSize = 16.sp)
                                Text(
                                    tokWho.ifBlank { IstTime.timeShort(tok.settledAtMs) },
                                    color = BmColors.TextSecondary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                                Surface(
                                    color = BmColors.BgDeep,
                                    border = BorderStroke(1.dp, BmColors.GoldBorder),
                                    shape = RoundedCornerShape(5.dp),
                                    modifier = Modifier.padding(top = 2.dp).clickable {
                                        editCustTarget = Triple(
                                            "Token #${tok.tokenNumber} — Customer",
                                            tok.customerName to tok.customerPhone
                                        ) { nm, ph -> vm.updateBillCustomer(tok.id, nm, ph) }
                                    }
                                ) {
                                    Text(
                                        if (tokWho.isBlank()) "+ Name / No." else "Edit Name / No.",
                                        color = BmColors.Gold, fontSize = 9.5.sp, fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        items(parcels, key = { it.id }) { ord ->
            val t = BillingCalc.compute(ord.items, ord.discountValue, ord.discountType, ord.applyGst, db.settings)
            val isPaidParcel = ord.paymentStatus == "paid"
            val pWho = listOf(ord.customerName, ord.customerPhone).filter { it.isNotBlank() }.joinToString(" · ")
            Card(
                colors = CardDefaults.cardColors(containerColor = BmColors.BgCardSelected),
                border = BorderStroke(1.2.dp, if (isPaidParcel) BmColors.Ok else if (ord.status == "running") Color(0xFFFF9C42) else BmColors.Warn),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().clickable { vm.openOrder(ord) }
            ) {
                Column(Modifier.padding(12.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(ord.customerName.ifBlank { "Parcel #${ord.tokenNumber}" }, color = BmColors.TextPrimary, fontWeight = FontWeight.Bold)
                            if (pWho.isNotBlank()) {
                                Text(pWho, color = BmColors.Info, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Text(
                                (if (ord.status == "running") "● (Running) · " else "") + "${ord.items.sumOf { it.quantity }} item(s) · ${IstTime.elapsed(ord.createdAtMs)}",
                                color = if (ord.status == "running") Color(0xFFFFBA75) else BmColors.TextSecondary, fontSize = 12.sp
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Surface(
                                color = if (isPaidParcel) Color(0x2834C38F) else Color(0x28F1B44C),
                                border = BorderStroke(1.dp, if (isPaidParcel) BmColors.Ok else BmColors.Warn),
                                shape = RoundedCornerShape(4.dp)
                            ) {
                                Text(
                                    if (isPaidParcel) "✓ PAID PARCEL" else "PAY ON DELIVERY",
                                    color = if (isPaidParcel) BmColors.Ok else BmColors.Warn,
                                    fontSize = 9.sp, fontWeight = FontWeight.ExtraBold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                            Text(BillingCalc.inr(t.grandTotal), color = BmColors.GoldBright, fontFamily = FontFamily.Serif, fontSize = 20.sp)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Surface(
                            color = if (isPaidParcel) BmColors.Ok else BmColors.BgDeep,
                            border = BorderStroke(1.dp, if (isPaidParcel) BmColors.Ok else BmColors.GoldBorder),
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier.weight(1f).clickable { vm.setOrderPaymentStatus(ord.id, "paid") }
                        ) {
                            Text("✓ Paid Parcel", color = if (isPaidParcel) BmColors.TextDark else BmColors.Ok, fontSize = 10.5.sp, fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center, maxLines = 1, softWrap = false, modifier = Modifier.padding(vertical = 6.dp))
                        }
                        Surface(
                            color = if (!isPaidParcel) BmColors.Warn else BmColors.BgDeep,
                            border = BorderStroke(1.dp, if (!isPaidParcel) BmColors.Warn else BmColors.GoldBorder),
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier.weight(1f).clickable { vm.setOrderPaymentStatus(ord.id, "cod") }
                        ) {
                            Text("Pay on Delivery", color = if (!isPaidParcel) BmColors.TextDark else BmColors.Warn, fontSize = 10.5.sp, fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center, maxLines = 1, softWrap = false, modifier = Modifier.padding(vertical = 6.dp))
                        }
                        Surface(
                            color = BmColors.BgDeep,
                            border = BorderStroke(1.dp, BmColors.GoldBorderStrong),
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier.clickable {
                                editCustTarget = Triple(
                                    "Parcel #${ord.tokenNumber} — Customer",
                                    ord.customerName to ord.customerPhone
                                ) { nm, ph -> vm.updateOrderCustomer(ord.id, nm, ph) }
                            }
                        ) {
                            Text(
                                if (pWho.isBlank()) "+ Name/No." else "Edit",
                                color = BmColors.Gold, fontSize = 10.5.sp, fontWeight = FontWeight.Bold,
                                maxLines = 1, softWrap = false,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    if (showRunningPicker) {
        Dialog(onDismissRequest = { showRunningPicker = false }) {
            Card(
                colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
                border = BorderStroke(1.4.dp, Color(0xFFFF9C42)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().heightIn(max = 580.dp)
            ) {
                Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Start / Add Running Order", color = Color(0xFFFFCA8A), fontFamily = FontFamily.Serif, fontSize = 19.sp)
                    Text("Pick a Cabin, Table, Outdoor table or Parcel to start or update a (Running) bill:", color = BmColors.TextSecondary, fontSize = 11.5.sp)
                    db.spaces.forEach { sp ->
                        val activeCnt = db.activeOrders.count { it.spaceId == sp.id || sp.id in it.linkedSpaceIds }
                        Surface(
                            color = if (activeCnt > 0) BmColors.BgCardSelected else BmColors.BgDeep,
                            border = BorderStroke(1.dp, if (activeCnt > 0) Color(0xFFFF9C42) else BmColors.GoldBorder),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth().clickable {
                                showRunningPicker = false
                                vm.onSpaceCardTap(sp)
                            }
                        ) {
                            Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(sp.name, color = BmColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                                Text(
                                    if (activeCnt > 0) "● $activeCnt active" else "+ Start",
                                    color = if (activeCnt > 0) Color(0xFFFFBA75) else BmColors.Gold,
                                    fontSize = 11.sp, fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                    TextButton(onClick = { showRunningPicker = false }, modifier = Modifier.align(Alignment.End)) {
                        Text("Close", color = BmColors.Gold)
                    }
                }
            }
        }
    }

    editCustTarget?.let { (title, initPair, onSave) ->
        CustomerInfoDialog(
            title = title,
            initialName = initPair.first,
            initialPhone = initPair.second,
            onDismiss = { editCustTarget = null },
            onSave = { nm, ph ->
                onSave(nm, ph)
                editCustTarget = null
            }
        )
    }
}

@Composable
private fun CustomerInfoDialog(
    title: String,
    initialName: String,
    initialPhone: String,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit
) {
    var name by remember(initialName) { mutableStateOf(initialName) }
    var phone by remember(initialPhone) { mutableStateOf(initialPhone) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BmColors.BgCard,
        title = { Text(title, color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 19.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Customer Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = bmFieldColors()
                )
                OutlinedTextField(
                    value = phone,
                    onValueChange = { phone = it },
                    label = { Text("Mobile Number") },
                    placeholder = { Text("+91 98XXXXXXXX", color = BmColors.TextMuted) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = bmFieldColors()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(name.trim(), phone.trim()) },
                colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark)
            ) { Text("Save", fontWeight = FontWeight.Bold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = BmColors.TextSecondary) }
        }
    )
}

@Composable
private fun FloorCollapseHeader(
    title: String,
    occupied: Int,
    total: Int,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    Surface(
        color = BmColors.BgCard,
        border = BorderStroke(1.dp, if (expanded) BmColors.GoldBorderStrong else BmColors.GoldBorder),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                Modifier.weight(1f).padding(end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    if (expanded) "▾" else "▸",
                    color = BmColors.GoldBright,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.ExtraBold
                )
                Text(
                    title,
                    color = BmColors.Gold,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.8.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Surface(
                color = if (occupied > 0) Color(0x33FF9C42) else Color(0x2234C38F),
                border = BorderStroke(1.dp, if (occupied > 0) Color(0xFFFF9C42) else BmColors.Ok),
                shape = RoundedCornerShape(999.dp)
            ) {
                Text(
                    if (occupied > 0) "$occupied/$total ACTIVE" else "$total FREE",
                    color = if (occupied > 0) Color(0xFFFFCA8A) else BmColors.Ok,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
        }
    }
}

@Composable
private fun KpiCard(title: String, value: String, sub: String, modifier: Modifier) {
    Card(colors = CardDefaults.cardColors(containerColor = BmColors.BgCard), border = BorderStroke(1.dp, BmColors.GoldBorder), shape = RoundedCornerShape(12.dp), modifier = modifier) {
        Column(Modifier.padding(11.dp)) {
            Text(title.uppercase(), color = BmColors.TextMuted, fontSize = 9.5.sp, letterSpacing = 1.sp)
            Text(value, color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 19.sp, maxLines = 1)
            Text(sub, color = BmColors.TextSecondary, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun RunningStatusRow(label: String, ord: OrderRecord, settings: RestaurantSettings, isMerged: Boolean = false, onClick: () -> Unit) {
    val ot = BillingCalc.compute(ord.items, ord.discountValue, ord.discountType, ord.applyGst, settings).grandTotal
    val qty = ord.items.sumOf { it.quantity }
    val unsent = ord.items.sumOf { (it.quantity - it.sentToKitchenQty).coerceAtLeast(0) }
    val isRun = ord.status == "running"
    val bg = when {
        isMerged -> Color(0x2050A5F1)
        isRun -> Color(0x24FF9138)
        else -> Color(0x18E4C590)
    }
    val bd = when {
        isMerged -> BmColors.Info
        isRun -> Color(0xFFFF9C42)
        else -> BmColors.GoldBorder
    }
    val stText = when {
        isRun -> "● (Running)"
        ord.status == "billed" -> "BILLED"
        else -> "OPEN"
    }
    val stColor = when {
        isRun -> Color(0xFFFFBA75)
        ord.status == "billed" -> BmColors.Gold
        else -> BmColors.TextSecondary
    }
    Surface(
        color = bg,
        border = BorderStroke(1.dp, bd),
        shape = RoundedCornerShape(7.dp),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)
    ) {
        Row(Modifier.padding(horizontal = 7.dp, vertical = 5.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, color = BmColors.GoldBright, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "$stText · ${qty}i · ${IstTime.elapsed(ord.createdAtMs)}" + if (unsent > 0) " · ${unsent}n" else "",
                    color = stColor, fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1
                )
            }
            Text(BillingCalc.inr(ot), color = if (isMerged) BmColors.Info else Color(0xFFFFCA8A), fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, softWrap = false, modifier = Modifier.padding(start = 4.dp))
        }
    }
}

@Composable
private fun SharedTableTile(
    sp: DiningSpace,
    mode: TableGroupMode,
    mergedOrd: OrderRecord?,
    orders: List<OrderRecord>,
    settings: RestaurantSettings,
    modifier: Modifier,
    onOpenOrder: (OrderRecord) -> Unit,
    onClick: () -> Unit
) {
    val isMerged = mergedOrd != null
    val count = orders.size
    val hasRun = (mergedOrd?.status == "running") || orders.any { it.status == "running" }
    val totalAll = if (mergedOrd != null) {
        BillingCalc.compute(mergedOrd.items, mergedOrd.discountValue, mergedOrd.discountType, mergedOrd.applyGst, settings).grandTotal
    } else {
        orders.sumOf { BillingCalc.compute(it.items, it.discountValue, it.discountType, it.applyGst, settings).grandTotal }
    }
    val borderColor = when {
        isMerged -> BmColors.Info
        hasRun -> Color(0xFFFF9C42)
        count >= mode.slots.size && count > 0 -> BmColors.Danger
        count > 0 -> BmColors.Warn
        else -> BmColors.GoldBorder
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = if (isMerged || count > 0) BmColors.BgCardSelected else BmColors.BgCard),
        border = BorderStroke(if (isMerged || count > 0) 1.5.dp else 1.dp, borderColor),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier
    ) {
        Column {
            Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 11.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(sp.code, color = if (isMerged) BmColors.Info else BmColors.Gold, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    if (isMerged) {
                        StatusPill("merged")
                    } else if (hasRun) {
                        Surface(color = Color(0x30FF9138), shape = RoundedCornerShape(4.dp)) {
                            Text("● RUN $count/${mode.slots.size}", color = Color(0xFFFFBA75), fontSize = 9.sp, fontWeight = FontWeight.ExtraBold, modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp))
                        }
                    } else {
                        Surface(color = if (count == 0) Color(0x2834C38F) else Color(0x28F1B44C), shape = RoundedCornerShape(4.dp)) {
                            Text("$count / ${mode.slots.size}", color = if (count == 0) BmColors.Ok else BmColors.Warn, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp))
                        }
                    }
                }
                Text(sp.name, color = BmColors.TextPrimary, fontFamily = FontFamily.Serif, fontSize = 18.sp)
                if (mergedOrd != null || count > 0) {
                    Text(BillingCalc.inr(totalAll), color = if (isMerged) BmColors.Info else BmColors.GoldBright, fontFamily = FontFamily.Serif, fontSize = 17.sp)
                } else {
                    Text(mode.shortLabel, color = BmColors.TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            // Live Running Bill Status Strip directly BELOW Table & Seat No
            Column(
                Modifier.fillMaxWidth().background(Color(0x880B0A09)).padding(horizontal = 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (mergedOrd != null) {
                    RunningStatusRow("Big Group (#${mergedOrd.tokenNumber})", mergedOrd, settings, isMerged = true) { onOpenOrder(mergedOrd) }
                } else if (orders.isEmpty()) {
                    Text("No running bill · Tap to start", color = BmColors.TextMuted, fontSize = 9.5.sp, modifier = Modifier.clickable(onClick = onClick))
                } else {
                    orders.forEach { o ->
                        val seatLbl = o.seatLabel.ifBlank { "Seat ${o.seatSlot}" } + if (o.customerName.isNotBlank()) " · ${o.customerName}" else ""
                        RunningStatusRow(seatLbl, o, settings) { onOpenOrder(o) }
                    }
                }
            }
        }
    }
}

@Composable
private fun SpaceTile(sp: DiningSpace, ord: OrderRecord?, settings: RestaurantSettings, modifier: Modifier, onOpenOrder: (OrderRecord) -> Unit, onClick: () -> Unit) {
    val active = ord != null
    val isRun = ord?.status == "running"
    val borderColor = when {
        isRun -> Color(0xFFFF9C42)
        ord?.status == "billed" -> BmColors.Info
        active -> BmColors.Warn
        sp.type == "cabin" -> BmColors.GoldBorderStrong
        else -> BmColors.GoldBorder
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = if (active) BmColors.BgCardSelected else BmColors.BgCard),
        border = BorderStroke(if (active) 1.5.dp else 1.dp, borderColor),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier
    ) {
        Column {
            Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 11.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(sp.code, color = BmColors.Gold, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    if (isRun) {
                        Surface(color = Color(0x30FF9138), shape = RoundedCornerShape(4.dp)) {
                            Text("● RUNNING", color = Color(0xFFFFBA75), fontSize = 9.sp, fontWeight = FontWeight.ExtraBold, modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp))
                        }
                    } else {
                        StatusPill(if (ord == null) "free" else ord.status)
                    }
                }
                Text(sp.name, color = BmColors.TextPrimary, fontFamily = FontFamily.Serif, fontSize = 18.sp)
                if (ord != null) {
                    val t = BillingCalc.compute(ord.items, ord.discountValue, ord.discountType, ord.applyGst, settings)
                    Text(BillingCalc.inr(t.grandTotal), color = BmColors.GoldBright, fontFamily = FontFamily.Serif, fontSize = 18.sp)
                } else {
                    Text(if (sp.type == "cabin") "₹${sp.cabinCharge.toInt()}/hr · Tap to bill" else "Walk-in · Tap to bill", color = BmColors.TextMuted, fontSize = 10.5.sp)
                }
            }
            Column(Modifier.fillMaxWidth().background(Color(0x880B0A09)).padding(horizontal = 8.dp, vertical = 6.dp)) {
                if (ord != null) {
                    val lbl = sp.name + (if (ord.customerName.isNotBlank()) " · ${ord.customerName}" else " · #${ord.tokenNumber}")
                    RunningStatusRow(lbl, ord, settings) { onOpenOrder(ord) }
                } else {
                    Text("No running bill · Free", color = BmColors.TextMuted, fontSize = 9.5.sp, modifier = Modifier.clickable(onClick = onClick))
                }
            }
        }
    }
}

// ==================== SHARED TABLE: 4 GROUP MODES + BIG GROUP MULTI-TABLE MERGE ====================
@Composable
fun SharedTableDialog(vm: PosViewModel, spaceId: String, onDismiss: () -> Unit) {
    val db by vm.db.collectAsState()
    val sp = db.spaces.firstOrNull { it.id == spaceId } ?: return
    val currentMode = TableGroupMode.fromId(db.tableModes[spaceId])
    val tableOrders = db.activeOrders.filter { it.spaceId == spaceId && it.linkedSpaceIds.isEmpty() }
    val allTables = db.spaces.filter { it.isGroupableTable() }

    var showMerge by remember { mutableStateOf(false) }
    var selectedMergeIds by remember { mutableStateOf(setOf(spaceId)) }
    var groupName by remember { mutableStateOf("") }

    Dialog(onDismissRequest = onDismiss) {
        Card(
            colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
            border = BorderStroke(1.2.dp, BmColors.GoldBorderStrong),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().heightIn(max = 660.dp)
        ) {
            Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("${sp.name} — Seating Mode", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 20.sp)

                // Toggle between Group Split vs Big Group Multi-Table Merge
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Surface(
                        color = if (!showMerge) BmColors.Gold else BmColors.BgDeep,
                        border = BorderStroke(1.dp, BmColors.Gold),
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.weight(1f).clickable { showMerge = false }
                    ) { Text("Split / Group (4)", color = if (!showMerge) BmColors.TextDark else BmColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) }
                    Surface(
                        color = if (showMerge) BmColors.Info else BmColors.BgDeep,
                        border = BorderStroke(1.dp, BmColors.Info),
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.weight(1f).clickable { showMerge = true }
                    ) { Text("Merge 2+ Tables", color = if (showMerge) Color.White else BmColors.Info, fontSize = 11.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) }
                }

                if (!showMerge) {
                    Text("CHOOSE GROUPING FOR ${sp.name.uppercase()} (ALL TABLES INDEPENDENT)", color = BmColors.TextMuted, fontSize = 9.5.sp, letterSpacing = 0.8.sp)
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        TableGroupMode.entries.chunked(2).forEach { pair ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                pair.forEach { mode ->
                                    val sel = currentMode == mode
                                    Surface(
                                        color = if (sel) BmColors.GoldSoft else BmColors.BgDeep,
                                        border = BorderStroke(if (sel) 1.5.dp else 1.dp, if (sel) BmColors.Gold else BmColors.GoldBorder),
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.weight(1f).clickable { vm.setTableGroupMode(spaceId, mode) }
                                    ) {
                                        Text(
                                            mode.shortLabel,
                                            color = if (sel) BmColors.GoldBright else BmColors.TextSecondary,
                                            fontSize = 10.5.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
                                            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 9.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = BmColors.GoldBorder)

                    // Render exact seats for chosen mode (preserve existing bill's true label if occupied)
                    val modeSlots = currentMode.slots
                    modeSlots.forEach { (slotNum, slotLabel) ->
                        val ord = tableOrders.firstOrNull { it.seatSlot == slotNum }
                        val displayLabel = ord?.seatLabel?.takeIf { it.isNotBlank() } ?: slotLabel
                        SeatSlotRow(displayLabel, ord, db.settings) {
                            if (ord != null) vm.openOrder(ord) else vm.openSpace(spaceId, slotNum, slotLabel)
                        }
                    }

                    // Show any extra existing orders on slots outside the newly picked mode so nothing is ever hidden
                    val extraOrders = tableOrders.filter { o -> modeSlots.none { it.first == o.seatSlot } }
                    if (extraOrders.isNotEmpty()) {
                        Text("OTHER OPEN BILLS ON ${sp.name.uppercase()}", color = BmColors.Warn, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        extraOrders.forEach { ord ->
                            SeatSlotRow(ord.seatLabel.ifBlank { "Seat ${ord.seatSlot}" }, ord, db.settings) { vm.openOrder(ord) }
                        }
                    }
                } else {
                    Text("Select 2 or more FREE indoor tables for a big group occupying multiple tables.", color = BmColors.TextSecondary, fontSize = 11.5.sp)
                    allTables.forEach { t ->
                        val isOccupied = db.activeOrders.any { it.spaceId == t.id || t.id in it.linkedSpaceIds }
                        val checked = t.id in selectedMergeIds
                        Surface(
                            color = if (checked) Color(0x2850A5F1) else BmColors.BgDeep,
                            border = BorderStroke(1.dp, if (checked) BmColors.Info else BmColors.GoldBorder),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth().clickable(enabled = !isOccupied) {
                                selectedMergeIds = if (checked) selectedMergeIds - t.id else selectedMergeIds + t.id
                            }
                        ) {
                            Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(
                                        checked = checked,
                                        enabled = !isOccupied,
                                        onCheckedChange = { on -> selectedMergeIds = if (on) selectedMergeIds + t.id else selectedMergeIds - t.id },
                                        colors = CheckboxDefaults.colors(checkedColor = BmColors.Info, checkmarkColor = Color.White)
                                    )
                                    Text(t.name, color = if (isOccupied) BmColors.TextMuted else BmColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                                    Text(
                                        if (t.type == "outdoor") " · Outdoor" else " · Indoor",
                                        color = BmColors.TextMuted, fontSize = 10.5.sp
                                    )
                                }
                                Text(if (isOccupied) "OCCUPIED" else "FREE", color = if (isOccupied) BmColors.Danger else BmColors.Ok, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    OutlinedTextField(groupName, { groupName = it }, label = { Text("Group / Party Name (Opt)") }, singleLine = true, modifier = Modifier.fillMaxWidth(), colors = bmFieldColors())
                    Button(
                        onClick = { vm.createMergedGroupOrder(selectedMergeIds.toList(), groupName) },
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = BmColors.Info, contentColor = Color.White)
                    ) { Text("OPEN BIG GROUP BILL (${selectedMergeIds.size} TABLES)", fontWeight = FontWeight.ExtraBold, fontSize = 12.sp) }
                }

                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text("Close", color = BmColors.Gold) }
            }
        }
    }
}

@Composable
private fun SeatSlotRow(label: String, ord: OrderRecord?, settings: RestaurantSettings, onClick: () -> Unit) {
    val isRun = ord?.status == "running"
    Surface(
        color = if (ord != null) BmColors.BgCardSelected else BmColors.BgDeep,
        border = BorderStroke(1.dp, if (isRun) Color(0xFFFF9C42) else if (ord != null) BmColors.Warn else BmColors.GoldBorder),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 11.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    label + (ord?.customerName?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                    color = BmColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 13.5.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Text(
                    if (ord != null) {
                        val tag = if (isRun) "● (Running) · " else if (ord.status == "billed") "BILLED · " else "OPEN · "
                        val qty = ord.items.sumOf { it.quantity }
                        "$tag#${ord.tokenNumber} · $qty ${if (qty == 1) "item" else "items"} · ${IstTime.elapsed(ord.createdAtMs)}"
                    } else "Empty · tap to start",
                    color = if (isRun) Color(0xFFFFBA75) else BmColors.TextSecondary,
                    fontSize = 11.sp,
                    fontWeight = if (isRun) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            if (ord != null) {
                val t = BillingCalc.compute(ord.items, ord.discountValue, ord.discountType, ord.applyGst, settings)
                Text(BillingCalc.inr(t.grandTotal), color = BmColors.GoldBright, fontFamily = FontFamily.Serif, fontSize = 18.sp, maxLines = 1, softWrap = false)
            } else {
                Text("+ START", color = BmColors.Gold, fontWeight = FontWeight.ExtraBold, fontSize = 11.5.sp, maxLines = 1, softWrap = false)
            }
        }
    }
}

// ==================== ON-SCREEN SCANNABLE UPI QR MODAL (NO THERMAL PRINT) ====================
@Composable
fun QrScreenDialog(vm: PosViewModel, initialAmount: Double, label: String, editable: Boolean, onDismiss: () -> Unit) {
    val db by vm.db.collectAsState()
    var amtText by remember { mutableStateOf(if (initialAmount > 0) initialAmount.toInt().toString() else "") }
    val amt = amtText.toDoubleOrNull() ?: 0.0
    val upiUri = remember(db.settings.upiId, amt) {
        if (amt > 0) EscPosFormatter.buildUpiUri(db.settings, amt, label) else null
    }
    val bmp = remember(upiUri) {
        upiUri?.let { try { QrEncoder.toBitmap(it, 8) } catch (_: Exception) { null } }
    }

    Dialog(onDismissRequest = onDismiss) {
        Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(db.settings.name.uppercase(), color = Color(0xFF1A1714), fontFamily = FontFamily.Serif, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text(label, color = Color(0xFF6B5A3C), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)

                if (editable) {
                    OutlinedTextField(
                        value = amtText, onValueChange = { amtText = it },
                        label = { Text("Enter Amount (₹)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.Black, unfocusedTextColor = Color.Black,
                            focusedBorderColor = Color(0xFFB89B6A), unfocusedBorderColor = Color(0xFFCCCCCC)
                        )
                    )
                }

                if (amt > 0) {
                    Text(BillingCalc.inr(amt, true), color = Color(0xFF0E0D0C), fontFamily = FontFamily.Serif, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                }

                if (bmp != null) {
                    Image(bmp.asImageBitmap(), "Scan to Pay QR", Modifier.size(250.dp))
                    Text(db.settings.upiId, color = Color(0xFF333333), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Text("PhonePe · GPay · Paytm · BHIM", color = Color(0xFF666666), fontSize = 11.5.sp)
                } else {
                    Text("Enter an amount above to generate the UPI QR", color = Color(0xFF666666), fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 32.dp))
                }

                Button(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0E0D0C), contentColor = BmColors.Gold)
                ) { Text("Close", fontWeight = FontWeight.Bold) }
            }
        }
    }
}

// ==================== CLEAN 58MM RECEIPT PREVIEW (NO QR, NORMAL HEIGHT) ====================
@Composable
fun ReceiptPreviewDialog(data: ReceiptPreviewData, printing: Boolean, onDismiss: () -> Unit, onPrint: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Card(
            colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
            border = BorderStroke(1.2.dp, BmColors.GoldBorderStrong),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().heightIn(max = 640.dp)
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(data.title, color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 20.sp)

                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState())
                        .background(Color(0xFFFDFBF6), RoundedCornerShape(4.dp))
                        .padding(10.dp)
                ) {
                    Text(
                        data.previewText,
                        color = Color(0xFF111111),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.5.sp,
                        lineHeight = 12.5.sp,
                        softWrap = false
                    )
                }

                if (data.statusMessage.isNotBlank()) {
                    Text(data.statusMessage, color = BmColors.TextSecondary, fontSize = 11.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f).height(46.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        border = BorderStroke(1.dp, BmColors.GoldBorder)
                    ) {
                        Text("Close", color = BmColors.TextSecondary, fontSize = 12.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    Button(
                        onClick = onPrint,
                        enabled = !printing,
                        modifier = Modifier.weight(1.2f).height(46.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark)
                    ) { Text(if (printing) "Printing…" else "Print BT", fontWeight = FontWeight.Bold, fontSize = 12.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
    }
}

// ==================== SETTLE DIALOG (NO PRINT / PRINT BILL, GST TOGGLE, ON-SCREEN UPI QR) ====================
@Composable
fun SettleDialog(vm: PosViewModel) {
    val db by vm.db.collectAsState()
    val initGst by vm.applyGst.collectAsState()
    val draftItems by vm.draftItems.collectAsState()
    val discVal by vm.discVal.collectAsState()
    val discType by vm.discType.collectAsState()
    val initPhone by vm.custPhone.collectAsState()
    val ctx = LocalContext.current

    var applyGstNow by remember(initGst) { mutableStateOf(initGst) }
    val t = BillingCalc.compute(draftItems, discVal.toDoubleOrNull() ?: 0.0, discType, applyGstNow, db.settings)

    var mode by remember { mutableStateOf("Cash") }
    var waPhone by remember(initPhone) { mutableStateOf(initPhone) }
    var cashGiven by remember(t.grandTotal) { mutableStateOf(t.grandTotal.toInt().toString()) }
    var spCash by remember(t.grandTotal) { mutableStateOf(t.grandTotal.toInt().toString()) }
    var spUpi by remember { mutableStateOf("0") }
    var spCard by remember { mutableStateOf("0") }

    val upiQrBmp = remember(db.settings.upiId, t.grandTotal) {
        EscPosFormatter.buildUpiUri(db.settings, t.grandTotal, "My Restaurant Bill")?.let {
            try { QrEncoder.toBitmap(it, 6) } catch (_: Exception) { null }
        }
    }
    val change = ((cashGiven.toDoubleOrNull() ?: 0.0) - t.grandTotal).coerceAtLeast(0.0)

    Dialog(onDismissRequest = { vm.dismissSettle() }) {
        Card(
            colors = CardDefaults.cardColors(containerColor = BmColors.BgCard),
            border = BorderStroke(1.2.dp, BmColors.GoldBorderStrong),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                Modifier.padding(15.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Settle Bill", color = BmColors.Gold, fontFamily = FontFamily.Serif, fontSize = 21.sp)
                Text(BillingCalc.inr(t.grandTotal), color = BmColors.GoldBright, fontFamily = FontFamily.Serif, fontSize = 32.sp, fontWeight = FontWeight.Bold)

                Surface(
                    color = if (applyGstNow) BmColors.GoldSoft else BmColors.BgDeep,
                    border = BorderStroke(1.dp, if (applyGstNow) BmColors.Gold else BmColors.GoldBorder),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth().clickable { applyGstNow = !applyGstNow }
                ) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (applyGstNow) "GST Included (+${BillingCalc.inr(t.cgstAmount + t.sgstAmount, true)})" else "No GST (0%)",
                            color = if (applyGstNow) BmColors.GoldBright else BmColors.TextSecondary,
                            fontSize = 12.sp, fontWeight = FontWeight.Bold
                        )
                        Text(if (applyGstNow) "Remove GST" else "Add GST", color = BmColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("Cash", "UPI", "Card", "Split").forEach { m ->
                        val sel = mode == m
                        Surface(
                            color = if (sel) BmColors.Gold else BmColors.BgDeep,
                            border = BorderStroke(1.dp, if (sel) BmColors.Gold else BmColors.GoldBorder),
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier.weight(1f).clickable { mode = m }
                        ) { Text(m, color = if (sel) BmColors.TextDark else BmColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 8.dp)) }
                    }
                }

                when (mode) {
                    "Cash" -> {
                        OutlinedTextField(cashGiven, { cashGiven = it }, label = { Text("Cash Received (₹)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth(), colors = bmFieldColors())
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Change to Return:", color = BmColors.TextSecondary)
                            Text(BillingCalc.inr(change), color = BmColors.Ok, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        }
                    }
                    "UPI" -> {
                        if (upiQrBmp != null) {
                            Image(upiQrBmp.asImageBitmap(), "UPI QR", Modifier.size(190.dp).background(Color.White, RoundedCornerShape(8.dp)).padding(6.dp))
                            Text("${db.settings.upiId} · Scan to pay ${BillingCalc.inr(t.grandTotal)}", color = BmColors.TextSecondary, fontSize = 11.5.sp)
                        } else {
                            Text("Set UPI ID in Settings to show live QR.", color = BmColors.Warn, fontSize = 12.sp)
                        }
                    }
                    "Split" -> {
                        OutlinedTextField(spCash, { spCash = it }, label = { Text("Cash (₹)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth(), colors = bmFieldColors())
                        OutlinedTextField(spUpi, { spUpi = it }, label = { Text("UPI (₹)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth(), colors = bmFieldColors())
                        OutlinedTextField(spCard, { spCard = it }, label = { Text("Card (₹)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth(), colors = bmFieldColors())
                    }
                }

                OutlinedTextField(
                    value = waPhone,
                    onValueChange = { waPhone = it },
                    label = { Text("WhatsApp Receipt Mobile (Optional)") },
                    placeholder = { Text("+91 98XXXXXXXX", color = BmColors.TextMuted) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = bmFieldColors()
                )
                Button(
                    onClick = {
                        vm.settleOrder(
                            mode = mode,
                            cashTendered = cashGiven.toDoubleOrNull() ?: 0.0,
                            spCash = spCash.toDoubleOrNull() ?: 0.0,
                            spUpi = spUpi.toDoubleOrNull() ?: 0.0,
                            spCard = spCard.toDoubleOrNull() ?: 0.0,
                            shouldPrint = false,
                            applyGstOverride = applyGstNow,
                            customerPhoneOverride = waPhone.trim(),
                            onSettled = { bill, settings ->
                                val url = EscPosFormatter.buildWhatsAppBillUrl(bill, settings, waPhone.trim())
                                try {
                                    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                                    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                    ctx.startActivity(intent)
                                } catch (_: Exception) {
                                    val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("Receipt URL", url))
                                    android.widget.Toast.makeText(ctx, "WhatsApp not found — receipt link copied!", android.widget.Toast.LENGTH_LONG).show()
                                }
                            }
                        )
                    },
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF25D366), contentColor = Color(0xFF05210F))
                ) {
                    Text("Settle & Send WhatsApp Receipt", fontWeight = FontWeight.ExtraBold, fontSize = 12.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }

                // Direct 1-tap Settle (No Print) OR Settle & Print Bill!
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            vm.settleOrder(
                                mode = mode,
                                cashTendered = cashGiven.toDoubleOrNull() ?: 0.0,
                                spCash = spCash.toDoubleOrNull() ?: 0.0,
                                spUpi = spUpi.toDoubleOrNull() ?: 0.0,
                                spCard = spCard.toDoubleOrNull() ?: 0.0,
                                shouldPrint = false,
                                applyGstOverride = applyGstNow
                            )
                        },
                        modifier = Modifier.weight(1f).height(48.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = BmColors.Ok, contentColor = BmColors.TextDark)
                    ) { Text("Settle (No Print)", fontWeight = FontWeight.ExtraBold, fontSize = 11.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }

                    Button(
                        onClick = {
                            vm.settleOrder(
                                mode = mode,
                                cashTendered = cashGiven.toDoubleOrNull() ?: 0.0,
                                spCash = spCash.toDoubleOrNull() ?: 0.0,
                                spUpi = spUpi.toDoubleOrNull() ?: 0.0,
                                spCard = spCard.toDoubleOrNull() ?: 0.0,
                                shouldPrint = true,
                                applyGstOverride = applyGstNow
                            )
                        },
                        modifier = Modifier.weight(1f).height(48.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = BmColors.Gold, contentColor = BmColors.TextDark)
                    ) { Text("Settle & Print", fontWeight = FontWeight.ExtraBold, fontSize = 11.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                }

                TextButton(onClick = { vm.dismissSettle() }) { Text("Cancel", color = BmColors.TextSecondary) }
            }
        }
    }
}
