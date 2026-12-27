package com.universalpos.master

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

private val BgDeep = Color(0xFF090807)
private val BgCard = Color(0xFF171411)
private val Gold = Color(0xFFE4C590)
private val GoldBorder = Color(0x44E4C590)
private val Ok = Color(0xFF34C38F)
private val Warn = Color(0xFFF1B44C)
private val Bad = Color(0xFFE05252)
private val TxtPri = Color(0xFFF6F1E7)
private val TxtMuted = Color(0xFFABA396)

/**
 * Standalone PC-Free Master Control Mobile App for restaurants that want to run everything
 * from an Android tablet or phone (no Windows PC required!).
 */
class MasterMainActivity : ComponentActivity() {
    private lateinit var printer: UniversalThermalPrinter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        printer = UniversalThermalPrinter(applicationContext)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Gold, background = BgDeep, surface = BgCard)) {
                var masterUnlocked by remember { mutableStateOf(false) }
        val prefs = remember { applicationContext.getSharedPreferences("master_auth", MODE_PRIVATE) }
        if (!masterUnlocked) {
            MasterLoginGate(
                prefs = prefs,
                onUnlocked = { loadedMobile, loadedEmail, loadedTotp, firstLogin ->
                    masterUnlocked = true
                    if (firstLogin && loadedMobile.isBlank() && loadedEmail.isBlank() && loadedTotp.isBlank()) {
                        // Prompt owner to add Master Mobile / Email on Cloud tab
                    }
                }
            )
        } else {
            MasterControlApp(printer, prefs)
        }
            }
        }
    }
}

@Composable
private fun MasterLoginGate(
    prefs: android.content.SharedPreferences,
    onUnlocked: (mobile: String, email: String, totp: String, firstLogin: Boolean) -> Unit
) {
    val firstDone = prefs.getBoolean("firstMasterLoginDone", false)
    val savedMobile = prefs.getString("adminOtpMobile", "").orEmpty()
    val savedEmail = prefs.getString("adminOtpEmail", "").orEmpty()
    val savedTotp = prefs.getString("totpSecret", "").orEmpty()
    // Store PBKDF2-HMAC-SHA256 hash instead of plaintext password!
    var savedHash = prefs.getString("adminPassHash", "").orEmpty()
    if (savedHash.isBlank()) {
        val legacyPlain = prefs.getString("adminPass", "admin123").orEmpty()
        savedHash = CloudAdapters.hashPassword(legacyPlain)
        prefs.edit().putString("adminPassHash", savedHash).remove("adminPass").apply()
    }
    val otpCfg = OtpConfig(
        enabled = firstDone,
        provider = if (savedTotp.isNotBlank()) "totp" else "none",
        firstMasterLoginCompleted = firstDone,
        adminOtpMobile = savedMobile,
        adminOtpEmail = savedEmail,
        totpSecret = savedTotp
    )
    val chans = CloudAdapters.availableAdminChannels(otpCfg)
    val otpRequired = CloudAdapters.isAdminOtpRequired(otpCfg)
    var selCh by remember { mutableStateOf(chans.firstOrNull().orEmpty()) }
    var password by remember { mutableStateOf("") }
    var otpCode by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    var err by remember { mutableStateOf("") }

    Box(Modifier.fillMaxSize().background(BgDeep).padding(20.dp), contentAlignment = Alignment.Center) {
        SectionCard("Master Control Login") {
            Text(
                if (!firstDone) "First Master Login: no OTP required yet. Set your Master Mobile or Email right after sign-in."
                else if (otpRequired) "OTP required for Master login (${chans.joinToString(" / ").uppercase()})."
                else "Enter Master password (add Mobile/Email in Cloud tab to activate OTP).",
                color = TxtMuted, fontSize = 12.sp
            )
            OutlinedTextField(
                value = password, onValueChange = { password = it },
                label = { Text("Master Password *") }, singleLine = true, modifier = Modifier.fillMaxWidth()
            )
            if (otpRequired && chans.isNotEmpty()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    chans.forEach { ch ->
                        val label = when (ch) {
                            "email" -> "Email (${CloudAdapters.maskTarget(savedEmail)})"
                            "mobile" -> "SMS (${CloudAdapters.maskTarget(savedMobile)})"
                            else -> "TOTP"
                        }
                        OutlinedButton(
                            onClick = { selCh = ch },
                            border = BorderStroke(1.dp, if (selCh == ch) Gold else GoldBorder),
                            modifier = Modifier.weight(1f)
                        ) { Text(label, color = if (selCh == ch) Gold else TxtMuted, fontSize = 10.sp, maxLines = 1) }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = otpCode, onValueChange = { otpCode = it.trim().take(10) },
                        label = { Text("6-digit OTP or Recovery Code *") }, singleLine = true, modifier = Modifier.weight(1f)
                    )
                    if (selCh != "totp") {
                        OutlinedButton(onClick = {
                            val target = if (selCh == "email") savedEmail else savedMobile
                            CloudAdapters.issueLocalOtp("admin", target)
                            msg = "OTP issued for ${CloudAdapters.maskTarget(target)} (configure SMS/SMTP gateway for remote delivery)."
                        }) { Text("Send", color = Gold) }
                    }
                }
            }
            if (msg.isNotBlank()) Text(msg, color = Ok, fontSize = 11.sp)
            if (err.isNotBlank()) Text(err, color = Bad, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
            Button(
                onClick = {
                    if (!CloudAdapters.verifyPassword(savedHash, password)) {
                        err = "Incorrect Master password."; return@Button
                    }
                    if (otpRequired) {
                        val recHashes = prefs.getStringSet("recoveryHashes", emptySet()).orEmpty().toMutableSet()
                        if (otpCode.contains("-") || otpCode.length >= 8) {
                            if (!CloudAdapters.consumeRecoveryCode(recHashes, otpCode)) {
                                err = "Invalid recovery code."; return@Button
                            }
                            prefs.edit().putStringSet("recoveryHashes", recHashes).apply()
                        } else {
                            val target = when (selCh) {
                                "email" -> savedEmail
                                "mobile" -> savedMobile
                                else -> "admin"
                            }
                            val (ok, vMsg) = CloudAdapters.verifyOtp("admin", target, otpCode, otpCfg.copy(provider = if (selCh == "totp") "totp" else "none"))
                            if (!ok) { err = vMsg; return@Button }
                        }
                    }
                    prefs.edit().putBoolean("firstMasterLoginDone", true).apply()
                    onUnlocked(savedMobile, savedEmail, savedTotp, !firstDone)
                },
                colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = BgDeep),
                modifier = Modifier.fillMaxWidth()
            ) { Text("Unlock Master Control", fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable
private fun MasterControlApp(printer: UniversalThermalPrinter, prefs: android.content.SharedPreferences) {
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(0) }
    var config by remember {
        mutableStateOf(
            MasterConfig(
                otp = OtpConfig(
                    firstMasterLoginCompleted = prefs.getBoolean("firstMasterLoginDone", false),
                    adminOtpMobile = prefs.getString("adminOtpMobile", "").orEmpty(),
                    adminOtpEmail = prefs.getString("adminOtpEmail", "").orEmpty(),
                    totpSecret = prefs.getString("totpSecret", "").orEmpty(),
                    requireOtpOnStaffLogin = prefs.getBoolean("staffOtpReq", false),
                    smtpHost = prefs.getString("smtpHost", "").orEmpty(),
                    smtpUser = prefs.getString("smtpUser", "").orEmpty(),
                    smtpFromEmail = prefs.getString("smtpFromEmail", "").orEmpty()
                )
            )
        )
    }
    var serverUrl by remember { mutableStateOf("") }
    var serverRunning by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf("Master Server stopped") }
    var errorList by remember { mutableStateOf<List<String>>(emptyList()) }
    var totpReveal by remember { mutableStateOf("") }
    val phones = remember { mutableStateListOf<ConnectedPhone>() }
    val qrOrders = remember { mutableStateListOf<MasterQrOrder>() }
    val menu = remember {
        mutableStateListOf(
            SimpleMenuItem("m1", "Mains", "Signature Paneer Curry", 220.0, "veg"),
            SimpleMenuItem("m2", "Breads", "Butter Naan", 40.0, "veg"),
            SimpleMenuItem("m3", "Beverages", "Cold Drink", 30.0, "veg")
        )
    }
    val spaces = remember {
        mutableStateListOf(
            SimpleSpace("C1", "Cabin 1", "cabin"),
            SimpleSpace("T1", "Table 1", "table"),
            SimpleSpace("T2", "Table 2", "table"),
            SimpleSpace("PARCEL", "Parcel / Takeaway", "parcel")
        )
    }

    val server = remember {
        MasterMobileServer(
            configProvider = { config },
            menuProvider = { menu.toList() },
            spacesProvider = { spaces.toList() },
            onSync = { remoteJson, devName, staff, ip ->
                val key = "$devName|$ip"
                val idx = phones.indexOfFirst { it.deviceKey == key }
                val next = ConnectedPhone(key, devName, ip, staff, System.currentTimeMillis(), if (idx >= 0) phones[idx].hits + 1 else 1)
                if (idx >= 0) phones[idx] = next else phones.add(0, next)
                remoteJson.ifBlank { "{}" }
            },
            onNewQrOrder = { ord -> qrOrders.add(0, ord) },
            onPaymentWebhookPaid = { _, _ -> statusMsg = "Payment webhook verified & captured" }
        )
    }

    DisposableEffect(Unit) { onDispose { server.stop() } }

    val pendingQr = qrOrders.firstOrNull { it.status == "pending" }
    if (pendingQr != null) {
        AlertDialog(
            onDismissRequest = {},
            containerColor = BgCard,
            title = { Text("New QR Order · ${pendingQr.spaceName}", color = Gold, fontFamily = FontFamily.Serif) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${pendingQr.customerName} · ${pendingQr.customerPhone}", color = TxtPri, fontWeight = FontWeight.Bold)
                    Text(pendingQr.itemsSummary, color = TxtMuted, fontSize = 13.sp)
                    Text(
                        "Total: ₹${pendingQr.estimatedTotal.toInt()} · ${pendingQr.paymentStatus.uppercase()}${if (pendingQr.otpVerified) " · OTP ✓" else ""}",
                        color = if (pendingQr.paymentStatus == "paid") Ok else Warn,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                OutlinedButton(onClick = {
                    val i = qrOrders.indexOfFirst { it.id == pendingQr.id }
                    if (i >= 0) qrOrders[i] = qrOrders[i].copy(status = "rejected")
                }) { Text("Reject", color = Bad) }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val i = qrOrders.indexOfFirst { it.id == pendingQr.id }
                        if (i >= 0) qrOrders[i] = qrOrders[i].copy(status = "accepted")
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Ok, contentColor = BgDeep)
                ) { Text("Accept Order", fontWeight = FontWeight.Bold) }
            }
        )
    }

    Scaffold(
        containerColor = BgDeep,
        topBar = {
            Column(Modifier.fillMaxWidth().background(Color(0xFF12100E)).padding(horizontal = 14.dp, vertical = 10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text(config.restaurantName.uppercase(), color = Gold, fontFamily = FontFamily.Serif, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text("Mobile Master Control · ${config.ecosystem.mode.uppercase()}", color = if (config.ecosystem.mode == "online") Ok else Warn, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                    Surface(
                        color = if (serverRunning) Color(0x2234C38F) else Color(0x22E05252),
                        border = BorderStroke(1.dp, if (serverRunning) Ok else Bad),
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text(
                            if (serverRunning) "SERVER LIVE" else "STOPPED",
                            color = if (serverRunning) Ok else Bad,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        },
        bottomBar = {
            NavigationBar(containerColor = Color(0xFF12100E)) {
                listOf("Master", "Menu", "Cloud", "Printer").forEachIndexed { idx, label ->
                    NavigationBarItem(
                        selected = tab == idx,
                        onClick = { tab = idx },
                        icon = { Text(listOf("⚡", "🍽", "☁", "⎙")[idx], fontSize = 16.sp) },
                        label = { Text(label, fontSize = 11.sp) }
                    )
                }
            }
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(pad).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (tab == 0) {
                item {
                    SectionCard("Master Sync & QR Server") {
                        Text(statusMsg, color = TxtMuted, fontSize = 12.sp)
                        if (serverUrl.isNotBlank()) Text(serverUrl, color = Gold, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    if (serverRunning) {
                                        server.stop(); serverRunning = false; statusMsg = "Master Server stopped"
                                    } else {
                                        server.start(config.syncPort).onSuccess {
                                            serverUrl = it; serverRunning = true; statusMsg = "Listening for staff phones & QR orders"
                                        }.onFailure { statusMsg = "Error: ${it.message}" }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = if (serverRunning) Bad else Ok, contentColor = BgDeep),
                                modifier = Modifier.weight(1f)
                            ) { Text(if (serverRunning) "Stop Server" else "Start Server", fontWeight = FontWeight.Bold) }
                        }
                    }
                }
                item {
                    SectionCard("Ecosystem Mode (Offline vs Online)") {
                        Text(
                            "Offline keeps everything on local Wi-Fi. Switching to Online requires HTTPS domain, Sync API Key & any enabled payment/OTP secrets.",
                            color = TxtMuted, fontSize = 11.5.sp
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    config = config.copy(ecosystem = config.ecosystem.copy(mode = "offline"))
                                    errorList = emptyList(); statusMsg = "Switched to Offline LAN Mode"
                                },
                                border = BorderStroke(1.dp, if (config.ecosystem.mode == "offline") Warn else GoldBorder),
                                modifier = Modifier.weight(1f)
                            ) { Text("Offline LAN", color = if (config.ecosystem.mode == "offline") Warn else TxtMuted) }
                            Button(
                                onClick = {
                                    val candidate = config.copy(ecosystem = config.ecosystem.copy(mode = "online"))
                                    val errs = CloudAdapters.validateEcosystemForOnline(candidate)
                                    if (errs.isNotEmpty()) {
                                        errorList = errs; tab = 2
                                    } else {
                                        config = candidate; errorList = emptyList(); statusMsg = "Ecosystem is now ONLINE"
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Ok, contentColor = BgDeep),
                                modifier = Modifier.weight(1f)
                            ) { Text("Go Online", fontWeight = FontWeight.Bold) }
                        }
                    }
                }
                item {
                    SectionCard("Connected Staff Phones (${phones.size})") {
                        if (phones.isEmpty()) Text("No phones synced yet. Share the server URL above.", color = TxtMuted, fontSize = 12.sp)
                    }
                }
                items(phones) { p ->
                    SectionCard("${p.deviceName} · ${p.remoteIp}") {
                        Text("Staff: ${p.staffName.ifBlank { "—" }} · Hits: ${p.hits}", color = TxtMuted, fontSize = 12.sp)
                    }
                }
            }

            if (tab == 1) {
                item {
                    SectionCard("Quick Menu & Price Control") {
                        Text("${menu.size} dishes · ${spaces.size} tables/cabins ready for phone sync & QR page.", color = TxtMuted, fontSize = 12.sp)
                        Button(
                            onClick = { statusMsg = "Menu & price update queued for phones & QR page." },
                            colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = BgDeep),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Push Menu & Tables to Phones / QR", fontWeight = FontWeight.Bold) }
                    }
                }
                items(menu) { item ->
                    SectionCard(item.name) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("${item.categoryName} · ₹${item.price.toInt()}", color = TxtMuted, fontSize = 12.sp)
                            Text(if (item.available) "IN STOCK" else "SOLD OUT", color = if (item.available) Ok else Bad, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            if (tab == 2) {
                if (errorList.isNotEmpty()) {
                    item {
                        SectionCard("Complete these fields to go Online:") {
                            errorList.forEach { Text("• $it", color = Bad, fontSize = 12.sp) }
                        }
                    }
                }
                item {
                    SectionCard("Cloud Domain & Sync API Key") {
                        OutlinedTextField(
                            value = config.ecosystem.publicDomain,
                            onValueChange = { config = config.copy(ecosystem = config.ecosystem.copy(publicDomain = it)) },
                            label = { Text("Public HTTPS Domain / Cloudflare URL") },
                            placeholder = { Text("https://order.example.com") },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = config.ecosystem.syncApiKey,
                            onValueChange = { config = config.copy(ecosystem = config.ecosystem.copy(syncApiKey = it)) },
                            label = { Text("Sync API Key (min 16 chars)") },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = { config = config.copy(ecosystem = config.ecosystem.copy(syncApiKey = CloudAdapters.generateSyncApiKey())) },
                            colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = BgDeep)
                        ) { Text("Generate Sync API Key", fontWeight = FontWeight.Bold) }
                    }
                }
                item {
                    SectionCard("Razorpay / Online Payment Gateway") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = config.paymentGateway.enabled,
                                onCheckedChange = { config = config.copy(paymentGateway = config.paymentGateway.copy(enabled = it, provider = if (it && config.paymentGateway.provider == "none") "razorpay" else config.paymentGateway.provider)) }
                            )
                            Text("Enable Online Payment (${config.paymentGateway.provider.uppercase()})", color = TxtPri)
                        }
                        OutlinedTextField(
                            value = config.paymentGateway.keyId,
                            onValueChange = { config = config.copy(paymentGateway = config.paymentGateway.copy(keyId = it)) },
                            label = { Text("Key ID (rzp_live_...)") },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = config.paymentGateway.keySecret,
                            onValueChange = { config = config.copy(paymentGateway = config.paymentGateway.copy(keySecret = it)) },
                            label = { Text("Key Secret") },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = config.paymentGateway.webhookSecret,
                            onValueChange = { config = config.copy(paymentGateway = config.paymentGateway.copy(webhookSecret = it)) },
                            label = { Text("Webhook Secret") },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                item {
                    SectionCard("OTP / TOTP 2FA Security (Master & Staff)") {
                        Text(
                            if (config.otp.firstMasterLoginCompleted) "First Master login complete — future Master logins require OTP on your Mobile, Email, or TOTP."
                            else "Add a Master Mobile or Email below to protect every Master login after your first sign-in.",
                            color = TxtMuted, fontSize = 11.5.sp
                        )
                        OutlinedTextField(
                            value = config.otp.adminOtpMobile,
                            onValueChange = {
                                config = config.copy(otp = config.otp.copy(adminOtpMobile = it))
                                prefs.edit().putString("adminOtpMobile", it.trim()).apply()
                            },
                            label = { Text("Master OTP Mobile Number") },
                            placeholder = { Text("+91 98XXXXXXXX") },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = config.otp.adminOtpEmail,
                            onValueChange = {
                                config = config.copy(otp = config.otp.copy(adminOtpEmail = it))
                                prefs.edit().putString("adminOtpEmail", it.trim()).apply()
                            },
                            label = { Text("Master OTP Email Address") },
                            placeholder = { Text("owner@example.com") },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = config.otp.requireOtpOnStaffLogin,
                                onCheckedChange = {
                                    config = config.copy(otp = config.otp.copy(enabled = it || config.otp.enabled, requireOtpOnStaffLogin = it))
                                    prefs.edit().putBoolean("staffOtpReq", it).apply()
                                }
                            )
                            Text("Require OTP for Staff Login", color = TxtPri)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = config.otp.enabled,
                                onCheckedChange = { config = config.copy(otp = config.otp.copy(enabled = it, provider = if (it && config.otp.provider == "none") "totp" else config.otp.provider)) }
                            )
                            Text("Enable OTP Layer (${config.otp.provider.uppercase()})", color = TxtPri)
                        }
                        Button(
                            onClick = {
                                val sec = CloudAdapters.generateTotpSecret()
                                config = config.copy(otp = config.otp.copy(provider = "totp", totpSecret = sec))
                                prefs.edit().putString("totpSecret", sec).apply()
                                totpReveal = sec
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = BgDeep)
                        ) { Text("Generate TOTP Secret", fontWeight = FontWeight.Bold) }
                        if (totpReveal.isNotBlank()) {
                            Text("TOTP Secret: $totpReveal", color = Ok, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                        }
                        var recCodes by remember { mutableStateOf<List<String>>(emptyList()) }
                        OutlinedButton(
                            onClick = {
                                val (plain, hashes) = CloudAdapters.generateRecoveryCodes(6)
                                prefs.edit().putStringSet("recoveryHashes", hashes).apply()
                                recCodes = plain
                            },
                            border = BorderStroke(1.dp, Gold)
                        ) { Text("Generate 6 Recovery Codes", color = Gold, fontWeight = FontWeight.Bold) }
                        if (recCodes.isNotEmpty()) {
                            Text("Save offline (single-use):\n${recCodes.joinToString("  ·  ")}", color = Warn, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                        }
                    }
                }
            }

            if (tab == 3) {
                item {
                    SectionCard("Universal Thermal Printer (BT / USB-OTG / LAN)") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("bluetooth" to "BT", "usb-otg" to "USB", "tcp-9100" to "LAN 9100").forEach { (m, lbl) ->
                                OutlinedButton(
                                    onClick = { config = config.copy(printer = config.printer.copy(mode = m)) },
                                    border = BorderStroke(1.dp, if (config.printer.mode == m) Gold else GoldBorder),
                                    modifier = Modifier.weight(1f)
                                ) { Text(lbl, color = if (config.printer.mode == m) Gold else TxtMuted, fontSize = 11.sp) }
                            }
                        }
                        if (config.printer.mode == "bluetooth") {
                            OutlinedTextField(
                                value = config.printer.btMac,
                                onValueChange = { config = config.copy(printer = config.printer.copy(btMac = it)) },
                                label = { Text("Bluetooth Printer MAC") },
                                singleLine = true, modifier = Modifier.fillMaxWidth()
                            )
                        } else if (config.printer.mode == "tcp-9100") {
                            OutlinedTextField(
                                value = config.printer.networkHost,
                                onValueChange = { config = config.copy(printer = config.printer.copy(networkHost = it)) },
                                label = { Text("Network Printer IP (e.g. 192.168.1.50)") },
                                singleLine = true, modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Button(
                            onClick = {
                                scope.launch {
                                    val res = printer.print(config, printer.buildTestSlip(config))
                                    statusMsg = res.getOrElse { it.message ?: "Print failed" }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Ok, contentColor = BgDeep),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Print Universal Test Slip", fontWeight = FontWeight.Bold) }
                        Text(statusMsg, color = TxtMuted, fontSize = 11.5.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = BgCard),
        border = BorderStroke(1.dp, GoldBorder),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, color = Gold, fontFamily = FontFamily.Serif, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            content()
        }
    }
}
