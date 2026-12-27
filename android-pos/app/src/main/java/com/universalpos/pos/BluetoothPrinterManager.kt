package com.universalpos.pos

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/**
 * Direct Bluetooth Classic SPP & Network TCP 9100 printer manager for any ESC/POS thermal printer.
 * Features 3-tier RFCOMM fallback + chunked writes so large raster bitmaps never drop dots.
 */
class BluetoothPrinterManager(private val context: Context) {
    private val sppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val mutex = Mutex()
    private var socket: BluetoothSocket? = null
    private var connectedMac: String? = null

    private fun adapter(): BluetoothAdapter? {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return mgr?.adapter
    }

    fun hasPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isBluetoothEnabled(): Boolean = adapter()?.isEnabled == true

    @SuppressLint("MissingPermission")
    fun listPairedPrinters(): List<PairedPrinter> {
        if (!hasPermission()) return emptyList()
        val ad = adapter() ?: return emptyList()
        val bonded = try { ad.bondedDevices } catch (_: SecurityException) { emptySet() }
        return bonded
            .map { PairedPrinter(name = it.name ?: "Bluetooth Device", mac = it.address ?: "") }
            .sortedWith(
                compareByDescending<PairedPrinter> {
                    it.name.contains("Thermal", true) || it.name.contains("Receipt", true) ||
                        it.name.contains("Printer", true) || it.name.contains("POS", true) ||
                        it.name.contains("ESC", true) || it.name.contains("TM-", true) ||
                        it.name.contains("XP-", true) || it.name.contains("RP", true)
                }.thenBy { it.name.lowercase() }
            )
    }

    fun isConnectedTo(mac: String): Boolean = socket?.isConnected == true && connectedMac.equals(mac, true)

    @SuppressLint("MissingPermission")
    suspend fun connect(mac: String): Result<String> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!hasPermission()) return@withLock Result.failure(SecurityException("Bluetooth permission not granted."))
            val ad = adapter() ?: return@withLock Result.failure(IOException("Bluetooth not available on this device."))
            if (!ad.isEnabled) return@withLock Result.failure(IOException("Please turn ON Bluetooth first."))
            if (mac.isBlank()) return@withLock Result.failure(IOException("Select a paired printer in Settings."))

            if (isConnectedTo(mac)) {
                return@withLock Result.success("Already connected to $mac")
            }

            closeQuietly()
            try { ad.cancelDiscovery() } catch (_: Exception) {}

            val device = try {
                ad.getRemoteDevice(mac.uppercase())
            } catch (e: Exception) {
                return@withLock Result.failure(IOException("Invalid printer MAC address: $mac"))
            }

            val sock = openSocketWithFallback(device)
                ?: return@withLock Result.failure(IOException("Could not connect to ${device.name ?: mac}. Make sure the printer is ON, charged, and paired."))

            socket = sock
            connectedMac = mac
            Result.success("Connected to ${device.name ?: mac}")
        }
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        mutex.withLock { closeQuietly() }
    }

    /**
     * Connects if needed and sends raw ESC/POS bytes in 512-byte chunks (safe for MT580P internal buffer).
     */
    suspend fun printRaw(mac: String, data: ByteArray, copies: Int = 1): Result<String> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!hasPermission()) return@withLock Result.failure(SecurityException("Grant Bluetooth permission to print."))
            val ad = adapter() ?: return@withLock Result.failure(IOException("Bluetooth not available."))
            if (!ad.isEnabled) return@withLock Result.failure(IOException("Turn ON Bluetooth to print."))
            if (mac.isBlank()) return@withLock Result.failure(IOException("Pick your paired Bluetooth printer in Settings."))

            if (!isConnectedTo(mac)) {
                closeQuietly()
                try { ad.cancelDiscovery() } catch (_: Exception) {}
                val device = try { ad.getRemoteDevice(mac.uppercase()) } catch (e: Exception) {
                    return@withLock Result.failure(IOException("Invalid Bluetooth MAC: $mac"))
                }
                val sock = openSocketWithFallback(device)
                    ?: return@withLock Result.failure(IOException("Printer offline / unreachable (${device.name ?: mac}). Turn it ON and retry."))
                socket = sock
                connectedMac = mac
            }

            val out = socket?.outputStream ?: return@withLock Result.failure(IOException("Printer output stream unavailable."))
            return@withLock try {
                val safeCopies = copies.coerceIn(1, 3)
                val chunkSize = 512
                repeat(safeCopies) {
                    var offset = 0
                    while (offset < data.size) {
                        val len = minOf(chunkSize, data.size - offset)
                        out.write(data, offset, len)
                        out.flush()
                        offset += len
                        if (offset < data.size) delay(15)
                    }
                    if (safeCopies > 1) delay(350)
                }
                Result.success("Printed $safeCopies copy(s) (${data.size} bytes) via Bluetooth.")
            } catch (e: IOException) {
                closeQuietly()
                Result.failure(IOException("Bluetooth print interrupted: ${e.message}. Tap Print again."))
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openSocketWithFallback(device: BluetoothDevice): BluetoothSocket? {
        // 1. Standard secure SPP RFCOMM
        try {
            val s = device.createRfcommSocketToServiceRecord(sppUuid)
            s.connect()
            return s
        } catch (_: Exception) {}

        // 2. Insecure SPP RFCOMM (widely needed for HaoYin / portable 58mm thermal printers)
        try {
            val s = device.createInsecureRfcommSocketToServiceRecord(sppUuid)
            s.connect()
            return s
        } catch (_: Exception) {}

        // 3. Direct channel 1 reflection fallback
        try {
            val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
            val s = method.invoke(device, 1) as BluetoothSocket
            s.connect()
            return s
        } catch (_: Exception) {}

        return null
    }

    /**
     * Universal LAN / Wi-Fi raw ESC/POS printer support (TCP port 9100 — works with Epson, XPrinter, TVSE, etc.).
     */
    suspend fun printTcpRaw(host: String, port: Int = 9100, data: ByteArray, copies: Int = 1): Result<String> = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) return@withContext Result.failure(IOException("Enter network printer IP address in Settings."))
        val safePort = port.coerceIn(1, 65535)
        try {
            repeat(copies.coerceIn(1, 3)) {
                java.net.Socket().use { sock ->
                    sock.connect(java.net.InetSocketAddress(cleanHost, safePort), 4000)
                    sock.soTimeout = 4000
                    sock.getOutputStream().use { out ->
                        out.write(data)
                        out.flush()
                    }
                }
            }
            Result.success("Printed ${copies.coerceIn(1, 3)} copy(s) to $cleanHost:$safePort.")
        } catch (e: Exception) {
            Result.failure(IOException("Network printer error ($cleanHost:$safePort): ${e.message}"))
        }
    }

    private fun closeQuietly() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        connectedMac = null
    }
}
