package com.universalpos.master

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

/**
 * Universal Thermal Printer driver for Android Master Control App.
 * Supports ANY ESC/POS 58mm / 76mm / 80mm thermal printer via:
 *  - Bluetooth Classic SPP (`bluetooth`)
 *  - Android USB-OTG Host (`usb-otg`)
 *  - LAN / Wi-Fi raw TCP port 9100 (`tcp-9100`)
 */
class UniversalThermalPrinter(private val context: Context) {
    private val sppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    fun buildTestSlip(cfg: MasterConfig): ByteArray {
        val w = cfg.printer.lineWidth.coerceIn(28, 48)
        val out = ByteArrayOutputStream()
        fun raw(vararg b: Int) = b.forEach { out.write(it) }
        fun line(t: String) {
            out.write(t.take(w).replace(Regex("[^\\x20-\\x7E]"), "").toByteArray(Charsets.US_ASCII))
            out.write(0x0A)
        }
        raw(0x1B, 0x40, 0x1B, 0x21, 0x00, 0x1D, 0x21, 0x00) // ESC @ + 1x1 reset
        raw(0x1B, 0x61, 0x01) // center
        raw(0x1B, 0x45, 0x01); line(cfg.restaurantName.uppercase()); raw(0x1B, 0x45, 0x00)
        line("MASTER MOBILE TEST SLIP")
        line("=".repeat(w))
        raw(0x1B, 0x61, 0x00) // left
        line("Mode: ${cfg.printer.mode}")
        line("Width: $w cols")
        line("Ecosystem: ${cfg.ecosystem.mode.uppercase()}")
        line("-".repeat(w))
        line("Universal Restaurant POS")
        out.write(byteArrayOf(0x0A, 0x0A, 0x0A, 0x0A))
        if (cfg.printer.autoCut) raw(0x1D, 0x56, 0x41, 0x03)
        if (cfg.printer.openCashDrawer) raw(0x1B, 0x70, 0x00, 0x19, 0xFA)
        return out.toByteArray()
    }

    suspend fun print(cfg: MasterConfig, bytes: ByteArray): Result<String> = withContext(Dispatchers.IO) {
        when (cfg.printer.mode.lowercase()) {
            "tcp-9100" -> printTcp(cfg.printer.networkHost, cfg.printer.networkPort, bytes)
            "usb-otg" -> printUsbOtg(bytes)
            else -> printBluetooth(cfg.printer.btMac, bytes)
        }
    }

    private fun printTcp(host: String, port: Int, data: ByteArray): Result<String> {
        val h = host.trim()
        if (h.isEmpty()) return Result.failure(IOException("Enter network printer IP address."))
        val p = port.coerceIn(1, 65535)
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(h, p), 4000)
                s.soTimeout = 4000
                s.getOutputStream().use { out ->
                    out.write(data)
                    out.flush()
                }
            }
            Result.success("Printed ${data.size} bytes to $h:$p")
        } catch (e: Exception) {
            Result.failure(IOException("TCP 9100 error: ${e.message}"))
        }
    }

    private fun printUsbOtg(data: ByteArray): Result<String> {
        val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return Result.failure(IOException("USB Host not supported on this phone."))
        val dev = mgr.deviceList.values.firstOrNull { d ->
            (0 until d.interfaceCount).any { idx ->
                d.getInterface(idx).interfaceClass == UsbConstants.USB_CLASS_PRINTER
            }
        } ?: mgr.deviceList.values.firstOrNull()
            ?: return Result.failure(IOException("No USB-OTG thermal printer detected."))
        if (!mgr.hasPermission(dev)) {
            return Result.failure(SecurityException("Grant USB permission for ${dev.productName ?: dev.deviceName} and retry."))
        }
        val intf = (0 until dev.interfaceCount).map { dev.getInterface(it) }
            .firstOrNull { i -> (0 until i.endpointCount).any { i.getEndpoint(it).direction == UsbConstants.USB_DIR_OUT && i.getEndpoint(it).type == UsbConstants.USB_ENDPOINT_XFER_BULK } }
            ?: return Result.failure(IOException("No bulk OUT endpoint on USB printer."))
        val ep = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
            .first { it.direction == UsbConstants.USB_DIR_OUT && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
        val conn = mgr.openDevice(dev) ?: return Result.failure(IOException("Unable to open USB device."))
        return try {
            conn.claimInterface(intf, true)
            val sent = conn.bulkTransfer(ep, data, data.size, 4000)
            if (sent < 0) Result.failure(IOException("USB bulk transfer failed ($sent)."))
            else Result.success("Printed $sent bytes via USB-OTG (${dev.productName ?: "Printer"}).")
        } finally {
            try { conn.releaseInterface(intf) } catch (_: Exception) {}
            conn.close()
        }
    }

    @SuppressLint("MissingPermission")
    private fun printBluetooth(mac: String, data: ByteArray): Result<String> {
        if (mac.isBlank()) return Result.failure(IOException("Select or enter Bluetooth printer MAC address."))
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val ad = mgr?.adapter ?: return Result.failure(IOException("Bluetooth unavailable."))
        if (!ad.isEnabled) return Result.failure(IOException("Turn ON Bluetooth first."))
        return try {
            val dev = ad.getRemoteDevice(mac.uppercase())
            val sock = try {
                dev.createInsecureRfcommSocketToServiceRecord(sppUuid).also { it.connect() }
            } catch (_: Exception) {
                dev.createRfcommSocketToServiceRecord(sppUuid).also { it.connect() }
            }
            sock.use { s ->
                s.outputStream.use { out ->
                    var off = 0
                    while (off < data.size) {
                        val len = minOf(512, data.size - off)
                        out.write(data, off, len)
                        out.flush()
                        off += len
                    }
                }
            }
            Result.success("Printed ${data.size} bytes via Bluetooth ($mac).")
        } catch (e: Exception) {
            Result.failure(IOException("Bluetooth print failed: ${e.message}"))
        }
    }
}
