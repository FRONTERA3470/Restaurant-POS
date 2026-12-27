import Foundation
import Network

/// Embedded HTTP/1.1 Master Sync & QR Server running directly on iPhone/iPad (Apple Network.framework).
/// Enforces path traversal blocking, 16 KB guest cap, 8s per-IP order cooldown, Online Sync API Key,
/// OTP cookie gate, and Razorpay HMAC-SHA256 webhook verification.
final class MasterMobileServer {
    private var listener: NWListener?
    private let queue = DispatchQueue(label: "com.universalpos.master.server", attributes: .concurrent)
    private var orderCooldown: [String: Date] = [:]
    private let cdLock = NSLock()

    var configProvider: () -> MasterConfig = { MasterConfig() }
    var menuProvider: () -> [SimpleMenuItem] = { [] }
    var spacesProvider: () -> [SimpleSpace] = { [] }
    var onSync: (_ body: String, _ device: String, _ staff: String, _ ip: String) -> String = { body, _, _, _ in body }
    var onNewQrOrder: (MasterQrOrder) -> Void = { _ in }
    var onPaymentWebhook: (_ orderId: String, _ paymentId: String) -> Void = { _, _ in }

    func start(port: UInt16 = 8080, completion: @escaping (Result<String, Error>) -> Void) {
        stop()
        do {
            guard let nwPort = NWEndpoint.Port(rawValue: port) else {
                completion(.failure(NSError(domain: "Server", code: 1, userInfo: [NSLocalizedDescriptionKey: "Invalid port"])))
                return
            }
            let l = try NWListener(using: .tcp, on: nwPort)
            l.newConnectionHandler = { [weak self] conn in self?.handleConnection(conn) }
            l.stateUpdateHandler = { state in
                if case .ready = state {
                    completion(.success("http://\(Self.localWifiIp() ?? "127.0.0.1"):\(port)"))
                } else if case .failed(let err) = state {
                    completion(.failure(err))
                }
            }
            self.listener = l
            l.start(queue: queue)
        } catch {
            completion(.failure(error))
        }
    }

    func stop() {
        listener?.cancel()
        listener = nil
    }

    private func handleConnection(_ conn: NWConnection) {
        conn.start(queue: queue)
        conn.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { [weak self] data, _, _, err in
            guard let self = self, let data = data, !data.isEmpty, err == nil else {
                conn.cancel(); return
            }
            let raw = String(data: data, encoding: .utf8) ?? ""
            guard let sep = raw.range(of: "\r\n\r\n") else { conn.cancel(); return }
            let headerLines = String(raw[..<sep.lowerBound]).components(separatedBy: "\r\n")
            let body = String(raw[sep.upperBound...])
            let reqParts = (headerLines.first ?? "").split(separator: " ")
            guard reqParts.count >= 2 else { conn.cancel(); return }
            let method = String(reqParts[0]).uppercased()
            let rawPath = String(reqParts[1]).components(separatedBy: "?").first?.lowercased() ?? "/"

            if rawPath.contains("..") || rawPath.contains("\\") || rawPath.contains("%2e") || rawPath.contains("%2f") || rawPath.contains("//") {
                self.send(conn, 400, "Bad Request", #"{"error":"Invalid request path."}"#); return
            }
            let path = rawPath.hasSuffix("/") && rawPath.count > 1 ? String(rawPath.dropLast()) : rawPath
            var headers: [String: String] = [:]
            for ln in headerLines.dropFirst() {
                if let idx = ln.firstIndex(of: ":") {
                    headers[ln[..<idx].trimmingCharacters(in: .whitespaces).lowercased()] = ln[ln.index(after: idx)...].trimmingCharacters(in: .whitespaces)
                }
            }

            let cfg = self.configProvider()
            let isOnline = cfg.ecosystem.mode.lowercased() == "online"
            let host = (headers["host"] ?? "").components(separatedBy: ":").first?.lowercased() ?? ""
            let allowedHosts = Set(cfg.ecosystem.allowedDomains.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces).lowercased() })
            let viaTunnel = headers["cf-connecting-ip"] != nil || headers["x-forwarded-for"] != nil || host.hasSuffix(".trycloudflare.com") || allowedHosts.contains(host)
            let isPublic = path == "/order" || path.hasPrefix("/api/public/")
            let isWebhook = path.hasPrefix("/api/webhooks/")

            if viaTunnel {
                let ok = (method == "GET" && path == "/ping") || (method == "POST" && path == "/sync") || (isOnline && isWebhook && method == "POST") || (isOnline && cfg.ecosystem.allowPublicQrOrders && isPublic)
                if !ok {
                    self.send(conn, 403, "Forbidden", #"{"error":"Route blocked in current ecosystem mode."}"#); return
                }
            }

            if isPublic && body.utf8.count > 16_384 {
                self.send(conn, 413, "Payload Too Large", #"{"error":"Guest payload exceeds 16 KB."}"#); return
            }
            let remoteIp = headers["cf-connecting-ip"] ?? "lan"

            if method == "GET" && path == "/ping" {
                self.send(conn, 200, "OK", "{\"ok\":true,\"app\":\"UniversalPOSMasteriOS\",\"version\":\"2.6.0\",\"ecosystemMode\":\"\(cfg.ecosystem.mode)\"}")
            } else if method == "POST" && path == "/sync" {
                if isOnline && cfg.ecosystem.requireSyncApiKeyOnline {
                    let provided = headers["x-bm-sync-key"] ?? (headers["authorization"]?.replacingOccurrences(of: "Bearer ", with: "") ?? "")
                    if !CloudAdapters.fixedTimeEquals(cfg.ecosystem.syncApiKey, provided) {
                        self.send(conn, 401, "Unauthorized", #"{"error":"Valid Sync API Key required."}"#); return
                    }
                }
                let merged = self.onSync(body, headers["x-inv-device"] ?? "Device (\(remoteIp))", headers["x-inv-staff"] ?? "", remoteIp)
                self.send(conn, 200, "OK", merged)
            } else if method == "GET" && path == "/api/public/menu" {
                let items = self.menuProvider().filter { $0.available }
                let payload = (try? JSONEncoder().encode(items)).flatMap { String(data: $0, encoding: .utf8) } ?? "[]"
                self.send(conn, 200, "OK", "{\"ecosystemMode\":\"\(cfg.ecosystem.mode)\",\"otpRequired\":\(cfg.otp.enabled && cfg.otp.requireOtpOnQrOrder),\"menuItems\":\(payload)}")
            } else if method == "POST" && path == "/api/public/otp/verify" {
                guard let j = (try? JSONSerialization.jsonObject(with: Data(body.utf8))) as? [String: Any] else {
                    self.send(conn, 400, "Bad Request", #"{"error":"Invalid JSON"}"#); return
                }
                let (ok, msg) = CloudAdapters.verifyOtp(purpose: "public", target: j["target"] as? String ?? "", code: j["code"] as? String ?? "", cfg: cfg.otp)
                if !ok { self.send(conn, 401, "Unauthorized", "{\"ok\":false,\"error\":\"\(msg)\"}"); return }
                let tok = CloudAdapters.issueDomainToken()
                self.send(conn, 200, "OK", #"{"ok":true}"#, setCookie: "bm_domain_otp=\(tok); HttpOnly; SameSite=Strict; Path=/")
            } else if method == "POST" && path == "/api/public/order" {
                self.cdLock.lock()
                let last = self.orderCooldown[remoteIp] ?? .distantPast
                if Date().timeIntervalSince(last) < 8 {
                    self.cdLock.unlock()
                    self.send(conn, 429, "Too Many Requests", #"{"error":"Please wait before placing another order."}"#); return
                }
                self.orderCooldown[remoteIp] = Date()
                self.cdLock.unlock()

                if cfg.otp.enabled && (cfg.otp.requireOtpOnQrOrder || cfg.otp.requireOtpOnDomainAccess) {
                    let cookie = headers["cookie"]?.components(separatedBy: ";").map { $0.trimmingCharacters(in: .whitespaces) }.first { $0.hasPrefix("bm_domain_otp=") }?.replacingOccurrences(of: "bm_domain_otp=", with: "")
                    if !CloudAdapters.validateDomainToken(cookie) {
                        self.send(conn, 401, "Unauthorized", #"{"error":"OTP verification required."}"#); return
                    }
                }
                guard let j = (try? JSONSerialization.jsonObject(with: Data(body.utf8))) as? [String: Any],
                      let spId = j["spaceId"] as? String else {
                    self.send(conn, 400, "Bad Request", #"{"error":"Invalid order payload"}"#); return
                }
                let sp = self.spacesProvider().first { $0.id.caseInsensitiveCompare(spId) == .orderedSame }
                let ord = MasterQrOrder(
                    id: "qr-" + UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(12),
                    spaceId: spId,
                    spaceName: sp?.name ?? spId,
                    customerName: String((j["customerName"] as? String ?? "Guest").prefix(40)),
                    customerPhone: String((j["customerPhone"] as? String ?? "").prefix(18)),
                    itemsSummary: "QR Order",
                    estimatedTotal: 0,
                    paymentStatus: "pay_at_counter",
                    otpVerified: cfg.otp.enabled
                )
                self.onNewQrOrder(ord)
                self.send(conn, 200, "OK", "{\"ok\":true,\"orderId\":\"\(ord.id)\"}")
            } else if method == "POST" && path == "/api/webhooks/razorpay" {
                let sig = headers["x-razorpay-signature"] ?? ""
                if !CloudAdapters.verifyWebhookSignature(rawBody: body, signature: sig, webhookSecret: cfg.paymentGateway.webhookSecret) {
                    self.send(conn, 401, "Unauthorized", #"{"error":"Invalid webhook signature."}"#); return
                }
                self.onPaymentWebhook("", "")
                self.send(conn, 200, "OK", #"{"ok":true}"#)
            } else {
                self.send(conn, 404, "Not Found", #"{"error":"Not found"}"#)
            }
        }
    }

    private func send(_ conn: NWConnection, _ code: Int, _ text: String, _ json: String, setCookie: String? = nil) {
        let bodyData = Data(json.utf8)
        var hdr = "HTTP/1.1 \(code) \(text)\r\nContent-Type: application/json; charset=utf-8\r\nX-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\nReferrer-Policy: no-referrer\r\n"
        if let c = setCookie { hdr += "Set-Cookie: \(c)\r\n" }
        hdr += "Content-Length: \(bodyData.count)\r\nConnection: close\r\n\r\n"
        conn.send(content: Data(hdr.utf8) + bodyData, completion: .contentProcessed { _ in conn.cancel() })
    }

    static func localWifiIp() -> String? {
        var address: String?
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return nil }
        defer { freeifaddrs(ifaddr) }
        for ptr in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let flags = Int32(ptr.pointee.ifa_flags)
            let addr = ptr.pointee.ifa_addr.pointee
            if (flags & (IFF_UP | IFF_RUNNING | IFF_LOOPBACK)) == (IFF_UP | IFF_RUNNING) && addr.sa_family == UInt8(AF_INET) {
                let name = String(cString: ptr.pointee.ifa_name)
                var hostname = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                if getnameinfo(ptr.pointee.ifa_addr, socklen_t(addr.sa_len), &hostname, socklen_t(hostname.count), nil, 0, NI_NUMERICHOST) == 0 {
                    let ip = String(cString: hostname)
                    if name == "en0" { return ip }
                    if ip.hasPrefix("192.168.") || ip.hasPrefix("10.") { address = ip }
                }
            }
        }
        return address
    }
}
