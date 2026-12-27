import SwiftUI

private let bgDeep = Color(red: 0.035, green: 0.031, blue: 0.027)
private let bgCard = Color(red: 0.09, green: 0.078, blue: 0.067)
private let gold = Color(red: 0.894, green: 0.773, blue: 0.565)
private let okGreen = Color(red: 0.204, green: 0.765, blue: 0.561)
private let warnAmber = Color(red: 0.945, green: 0.706, blue: 0.298)
private let badRed = Color(red: 0.878, green: 0.322, blue: 0.322)

@main
struct MasterControlApp: App {
    @State private var unlocked = false

    var body: some Scene {
        WindowGroup {
            if unlocked {
                MasterDashboardView()
                    .preferredColorScheme(.dark)
            } else {
                MasterLoginGateView(onUnlocked: { unlocked = true })
                    .preferredColorScheme(.dark)
            }
        }
    }
}

struct MasterLoginGateView: View {
    let onUnlocked: () -> Void
    @State private var password = ""
    @State private var otpCode = ""
    @State private var selectedChannel = "mobile"
    @State private var status = ""
    @State private var error = ""

    private var defaults: UserDefaults { .standard }
    private var firstDone: Bool { defaults.bool(forKey: "firstMasterLoginDone") }
    private var savedMobile: String { defaults.string(forKey: "adminOtpMobile") ?? "" }
    private var savedEmail: String { defaults.string(forKey: "adminOtpEmail") ?? "" }
    private var savedTotp: String { defaults.string(forKey: "totpSecret") ?? "" }

    private var otpCfg: OtpConfig {
        OtpConfig(
            enabled: firstDone,
            provider: savedTotp.isEmpty ? "none" : "totp",
            firstMasterLoginCompleted: firstDone,
            adminOtpMobile: savedMobile,
            adminOtpEmail: savedEmail,
            totpSecret: savedTotp
        )
    }

    var body: some View {
        let chans = CloudAdapters.availableAdminChannels(otpCfg)
        let req = CloudAdapters.isAdminOtpRequired(otpCfg)

        ZStack {
            bgDeep.ignoresSafeArea()
            VStack(spacing: 14) {
                Text("POS MASTER CONTROL").font(.system(.title2, design: .serif)).foregroundColor(gold)
                Text(req ? "OTP required (\(chans.joined(separator: " / ").uppercased()))" :
                        (!firstDone ? "First Master login: no OTP required yet." : "Enter Master password."))
                    .font(.caption).foregroundColor(.secondary).multilineTextAlignment(.center)

                SecureField("Master Password", text: $password)
                    .textFieldStyle(.roundedBorder)

                if req && !chans.isEmpty {
                    Picker("Channel", selection: $selectedChannel) {
                        ForEach(chans, id: \.self) { ch in
                            Text(ch == "email" ? "Email (\(CloudAdapters.maskTarget(savedEmail)))" :
                                    ch == "mobile" ? "SMS (\(CloudAdapters.maskTarget(savedMobile)))" : "TOTP").tag(ch)
                        }
                    }.pickerStyle(.segmented)

                    HStack {
                        TextField("6-digit OTP or Recovery Code", text: $otpCode)
                            .textFieldStyle(.roundedBorder)
                        if selectedChannel != "totp" {
                            Button("Send") {
                                let tgt = selectedChannel == "email" ? savedEmail : savedMobile
                                CloudAdapters.issueLocalOtp(purpose: "admin", target: tgt)
                                status = "OTP issued for \(CloudAdapters.maskTarget(tgt))."
                            }.buttonStyle(.bordered)
                        }
                    }
                }
                if !status.isEmpty { Text(status).font(.caption).foregroundColor(okGreen) }
                if !error.isEmpty { Text(error).font(.caption.bold()).foregroundColor(badRed) }

                Button("Unlock Master Control") {
                    var savedHash = defaults.string(forKey: "adminPassHash") ?? ""
                    if savedHash.isEmpty {
                        savedHash = CloudAdapters.hashPassword("admin123")
                        defaults.set(savedHash, forKey: "adminPassHash")
                    }
                    guard CloudAdapters.verifyPassword(storedHash: savedHash, provided: password) else {
                        error = "Incorrect Master password."; return
                    }
                    if req {
                        var recHashes = defaults.stringArray(forKey: "recoveryHashes") ?? []
                        if otpCode.contains("-") || otpCode.count >= 8 {
                            guard CloudAdapters.consumeRecoveryCode(hashes: &recHashes, provided: otpCode) else {
                                error = "Invalid recovery code."; return
                            }
                            defaults.set(recHashes, forKey: "recoveryHashes")
                        } else {
                            let tgt = selectedChannel == "email" ? savedEmail : (selectedChannel == "mobile" ? savedMobile : "admin")
                            var c = otpCfg; c.provider = selectedChannel == "totp" ? "totp" : "none"
                            let (ok, msg) = CloudAdapters.verifyOtp(purpose: "admin", target: tgt, code: otpCode, cfg: c)
                            if !ok { error = msg; return }
                        }
                    }
                    defaults.set(true, forKey: "firstMasterLoginDone")
                    onUnlocked()
                }
                .frame(maxWidth: .infinity).padding()
                .background(gold).foregroundColor(bgDeep).cornerRadius(12).bold()
            }
            .padding(22)
            .background(bgCard).cornerRadius(18)
            .padding()
        }
    }
}

struct MasterDashboardView: View {
    @State private var config = MasterConfig()
    @State private var server = MasterMobileServer()
    @State private var serverRunning = false
    @State private var serverUrl = ""
    @State private var statusMsg = "Master Server stopped"
    @State private var onlineErrors: [String] = []
    @State private var totpReveal = ""
    @State private var recoveryCodes: [String] = []
    @State private var phones: [ConnectedPhone] = []
    @State private var pendingQr: MasterQrOrder?

    var body: some View {
        TabView {
            NavigationView {
                List {
                    Section("Server") {
                        Text(statusMsg).font(.caption).foregroundColor(.secondary)
                        if !serverUrl.isEmpty { Text(serverUrl).font(.system(.callout, design: .monospaced)).foregroundColor(gold) }
                        Button(serverRunning ? "Stop Server" : "Start Server") {
                            if serverRunning {
                                server.stop(); serverRunning = false; statusMsg = "Stopped"
                            } else {
                                server.configProvider = { config }
                                server.onNewQrOrder = { ord in DispatchQueue.main.async { pendingQr = ord } }
                                server.onSync = { body, dev, staff, ip in
                                    DispatchQueue.main.async {
                                        let key = "\(dev)|\(ip)"
                                        if let idx = phones.firstIndex(where: { $0.deviceKey == key }) {
                                            phones[idx].hits += 1; phones[idx].lastSync = Date()
                                        } else {
                                            phones.insert(ConnectedPhone(deviceKey: key, deviceName: dev, remoteIp: ip, staffName: staff, hits: 1, lastSync: Date()), at: 0)
                                        }
                                    }
                                    return body
                                }
                                server.start(port: UInt16(config.syncPort)) { res in
                                    DispatchQueue.main.async {
                                        switch res {
                                        case .success(let u): serverUrl = u; serverRunning = true; statusMsg = "Listening for staff phones & QR orders"
                                        case .failure(let e): statusMsg = e.localizedDescription
                                        }
                                    }
                                }
                            }
                        }.foregroundColor(serverRunning ? badRed : okGreen)
                    }
                    Section("Ecosystem Mode") {
                        Text("Current: \(config.ecosystem.mode.uppercased())").foregroundColor(config.ecosystem.mode == "online" ? okGreen : warnAmber)
                        HStack {
                            Button("Offline LAN") { config.ecosystem.mode = "offline"; onlineErrors = [] }.buttonStyle(.bordered)
                            Button("Go Online") {
                                var cand = config; cand.ecosystem.mode = "online"
                                let errs = CloudAdapters.validateEcosystemForOnline(cand)
                                if errs.isEmpty { config = cand; onlineErrors = [] } else { onlineErrors = errs }
                            }.buttonStyle(.borderedProminent).tint(okGreen)
                        }
                        ForEach(onlineErrors, id: \.self) { Text("• \($0)").font(.caption).foregroundColor(badRed) }
                    }
                    Section("Connected Staff Phones (\(phones.count))") {
                        ForEach(phones) { p in
                            Text("\(p.deviceName) · \(p.remoteIp) (\(p.hits) hits)")
                        }
                    }
                }.navigationTitle("POS Master")
            }.tabItem { Label("Master", systemImage: "bolt.fill") }

            NavigationView {
                Form {
                    Section("Cloud Domain & Sync API Key") {
                        TextField("HTTPS Domain / Cloudflare URL", text: $config.ecosystem.publicDomain)
                        TextField("Sync API Key (min 16 chars)", text: $config.ecosystem.syncApiKey)
                        Button("Generate Sync API Key") { config.ecosystem.syncApiKey = CloudAdapters.generateHexKey() }
                    }
                    Section("Razorpay / Online Payment") {
                        Toggle("Enable Online Payment", isOn: $config.paymentGateway.enabled)
                        TextField("Key ID", text: $config.paymentGateway.keyId)
                        SecureField("Key Secret", text: $config.paymentGateway.keySecret)
                        SecureField("Webhook Secret", text: $config.paymentGateway.webhookSecret)
                    }
                    Section("OTP / TOTP / Recovery Codes") {
                        TextField("Master Mobile", text: $config.otp.adminOtpMobile)
                            .onChange(of: config.otp.adminOtpMobile) { UserDefaults.standard.set($0, forKey: "adminOtpMobile") }
                        TextField("Master Email", text: $config.otp.adminOtpEmail)
                            .onChange(of: config.otp.adminOtpEmail) { UserDefaults.standard.set($0, forKey: "adminOtpEmail") }
                        Toggle("Require OTP on Staff Login", isOn: $config.otp.requireOtpOnStaffLogin)
                        Button("Generate TOTP Secret") {
                            let sec = CloudAdapters.generateTotpSecret()
                            config.otp.totpSecret = sec; config.otp.provider = "totp"; totpReveal = sec
                            UserDefaults.standard.set(sec, forKey: "totpSecret")
                        }
                        if !totpReveal.isEmpty { Text(totpReveal).font(.caption.monospaced()).foregroundColor(okGreen) }
                        Button("Generate 6 Recovery Codes") {
                            let (plain, hashes) = CloudAdapters.generateRecoveryCodes()
                            recoveryCodes = plain
                            UserDefaults.standard.set(hashes, forKey: "recoveryHashes")
                        }
                        if !recoveryCodes.isEmpty { Text(recoveryCodes.joined(separator: "  ·  ")).font(.caption.monospaced()).foregroundColor(warnAmber) }
                    }
                }.navigationTitle("Cloud & 2FA")
            }.tabItem { Label("Cloud", systemImage: "icloud.fill") }

            NavigationView {
                Form {
                    Section("Network Thermal Printer (TCP 9100)") {
                        TextField("Printer IP (e.g. 192.168.1.50)", text: $config.printer.networkHost)
                        Toggle("Kick RJ11 Cash Drawer", isOn: $config.printer.openCashDrawer)
                        Button("Print Test Slip") {
                            ThermalPrinter.sendTcp(host: config.printer.networkHost, port: config.printer.networkPort, data: ThermalPrinter.buildTestSlip(config: config)) { res in
                                DispatchQueue.main.async {
                                    switch res {
                                    case .success(let m): statusMsg = m
                                    case .failure(let e): statusMsg = e.localizedDescription
                                    }
                                }
                            }
                        }
                        Text(statusMsg).font(.caption).foregroundColor(.secondary)
                    }
                }.navigationTitle("Printer")
            }.tabItem { Label("Printer", systemImage: "printer.fill") }
        }
        .alert(item: $pendingQr) { ord in
            Alert(
                title: Text("New QR Order · \(ord.spaceName)"),
                message: Text("\(ord.customerName) (\(ord.customerPhone))"),
                primaryButton: .default(Text("Accept")) { pendingQr = nil },
                secondaryButton: .destructive(Text("Reject")) { pendingQr = nil }
            )
        }
    }
}
