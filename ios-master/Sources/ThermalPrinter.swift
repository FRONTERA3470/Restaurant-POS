import Foundation
import Network

/// Universal LAN / Wi-Fi ESC/POS TCP 9100 Thermal Printer driver for iPhone & iPad.
/// Supports any 58mm / 76mm / 80mm network thermal printer + RJ11 cash drawer pulse.
enum ThermalPrinter {
    static func buildTestSlip(config: MasterConfig) -> Data {
        let w = max(28, min(48, config.printer.lineWidth))
        var bytes = Data([0x1B, 0x40, 0x1B, 0x21, 0x00, 0x1D, 0x21, 0x00])
        func line(_ s: String) {
            let ascii = s.prefix(w).filter { $0.asciiValue.map { $0 >= 32 && $0 <= 126 } ?? false }
            bytes.append(Data(String(ascii).utf8))
            bytes.append(0x0A)
        }
        bytes.append(contentsOf: [0x1B, 0x61, 0x01, 0x1B, 0x45, 0x01])
        line(config.restaurantName.uppercased())
        bytes.append(contentsOf: [0x1B, 0x45, 0x00])
        line("IOS MASTER TEST SLIP")
        line(String(repeating: "=", count: w))
        bytes.append(contentsOf: [0x1B, 0x61, 0x00])
        line("Ecosystem: \(config.ecosystem.mode.uppercased())")
        line("Width: \(w) cols")
        line("Universal Restaurant POS")
        bytes.append(contentsOf: [0x0A, 0x0A, 0x0A, 0x0A])
        if config.printer.autoCut { bytes.append(contentsOf: [0x1D, 0x56, 0x41, 0x03]) }
        if config.printer.openCashDrawer { bytes.append(contentsOf: [0x1B, 0x70, 0x00, 0x19, 0xFA]) }
        return bytes
    }

    static func sendTcp(host: String, port: Int, data: Data, completion: @escaping (Result<String, Error>) -> Void) {
        let cleanHost = host.trimmingCharacters(in: .whitespaces)
        guard !cleanHost.isEmpty, let nwPort = NWEndpoint.Port(rawValue: UInt16(max(1, min(65535, port)))) else {
            completion(.failure(NSError(domain: "Printer", code: 1, userInfo: [NSLocalizedDescriptionKey: "Enter valid printer IP address."])))
            return
        }
        let conn = NWConnection(host: NWEndpoint.Host(cleanHost), port: nwPort, using: .tcp)
        conn.stateUpdateHandler = { state in
            switch state {
            case .ready:
                conn.send(content: data, completion: .contentProcessed { err in
                    conn.cancel()
                    if let err = err { completion(.failure(err)) }
                    else { completion(.success("Sent \(data.count) bytes to \(cleanHost):\(port)")) }
                })
            case .failed(let err):
                conn.cancel()
                completion(.failure(err))
            default:
                break
            }
        }
        conn.start(queue: .global(qos: .userInitiated))
    }
}
