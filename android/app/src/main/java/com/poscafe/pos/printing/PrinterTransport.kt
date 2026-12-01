package com.poscafe.pos.printing

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Delivers raw ESC/POS bytes to a [PrinterTarget]. Throws on any failure (the caller decides what it means). */
fun interface PrinterTransport {
    suspend fun send(target: PrinterTarget, payload: ByteArray)
}

/** The three device transports: TCP 9100, Bluetooth Classic SPP and USB printer class. */
@Singleton
class AndroidPrinterTransport @Inject constructor(
    @ApplicationContext private val context: Context,
) : PrinterTransport {

    override suspend fun send(target: PrinterTarget, payload: ByteArray) = withContext(Dispatchers.IO) {
        when (target) {
            is PrinterTarget.Tcp -> sendTcp(target, payload)
            is PrinterTarget.Bluetooth -> sendBluetooth(target, payload)
            is PrinterTarget.Usb -> sendUsb(target, payload)
        }
    }

    private fun sendTcp(target: PrinterTarget.Tcp, payload: ByteArray) {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(target.host, target.port), 4_000)
            socket.getOutputStream().apply {
                write(payload)
                flush()
            }
        }
    }

    // ---------------------------------------------------------------- Bluetooth

    @SuppressLint("MissingPermission") // checked by PrinterDevices.hasBluetoothPermission
    private suspend fun sendBluetooth(target: PrinterTarget.Bluetooth, payload: ByteArray) {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw IOException("This device has no Bluetooth")
        if (!PrinterDevices.hasBluetoothPermission(context)) {
            throw IOException("Allow Bluetooth (Nearby devices) for this app in More → Receipt printer")
        }
        if (!adapter.isEnabled) throw IOException("Bluetooth is off — turn it on to print")
        // Discovery slows an RFCOMM connect down; on API 31+ cancelling it needs BLUETOOTH_SCAN, which is not asked for.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) runCatching { adapter.cancelDiscovery() }
        val device = runCatching { adapter.getRemoteDevice(target.address) }.getOrNull()
            ?: throw IOException("Bluetooth printer address ${target.address} is not valid")
        var socket: BluetoothSocket? = null
        try {
            socket = device.createRfcommSocketToServiceRecord(SPP_UUID)
            socket.connect()
            socket.outputStream.apply {
                write(payload)
                flush()
            }
            // Many SPP printers drop what is still in their buffer when the link closes at once.
            delay(drainDelayMs(payload.size))
        } catch (e: IOException) {
            throw IOException("Bluetooth printer ${target.label} did not answer: ${e.message}", e)
        } finally {
            runCatching { socket?.close() }
        }
    }

    // ---------------------------------------------------------------- USB

    private fun sendUsb(target: PrinterTarget.Usb, payload: ByteArray) {
        val usb = context.getSystemService(UsbManager::class.java) ?: throw IOException("This device has no USB host support")
        val device = usb.deviceList.values.firstOrNull { it.vendorId == target.vendorId && it.productId == target.productId }
            ?: throw IOException("USB printer ${target.label} is not connected")
        if (!usb.hasPermission(device)) {
            PrinterDevices.requestUsbPermission(context, device)
            throw IOException("Allow this app to use the USB printer (a prompt is shown), then print again")
        }
        val (intf, out) = PrinterDevices.bulkOut(device) ?: throw IOException("USB device ${target.label} has no printer output")
        val conn = usb.openDevice(device) ?: throw IOException("Could not open USB printer ${target.label}")
        try {
            if (!conn.claimInterface(intf, true)) throw IOException("USB printer ${target.label} is busy")
            try {
                var offset = 0
                while (offset < payload.size) {
                    val len = minOf(USB_CHUNK, payload.size - offset)
                    val sent = conn.bulkTransfer(out, payload, offset, len, USB_TIMEOUT_MS)
                    if (sent <= 0) throw IOException("USB printer ${target.label} stopped accepting data")
                    offset += sent
                }
            } finally {
                conn.releaseInterface(intf)
            }
        } finally {
            conn.close()
        }
    }

    companion object {
        /** Bluetooth Serial Port Profile. */
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val USB_CHUNK = 16 * 1024
        private const val USB_TIMEOUT_MS = 5_000

        /** Time to let an SPP printer drain before the link closes: 300 ms + ~1 ms per 20 bytes, at most 3 s. */
        fun drainDelayMs(bytes: Int): Long = (300L + bytes / 20).coerceAtMost(3_000L)
    }
}

/** Finding and authorising Bluetooth / USB printers (settings screen and transports). */
object PrinterDevices {

    const val ACTION_USB_PERMISSION = "com.poscafe.pos.USB_PRINTER_PERMISSION"

    data class Found(val name: String, val target: PrinterTarget)

    /** BLUETOOTH_CONNECT on API 31+; the install-time BLUETOOTH permission before. */
    fun hasBluetoothPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** Paired (bonded) Bluetooth devices, printers first by device class. Empty without permission or Bluetooth. */
    @SuppressLint("MissingPermission") // checked just above the read
    fun pairedBluetooth(context: Context): List<Found> {
        if (!hasBluetoothPermission(context)) return emptyList()
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        return bonded
            .sortedWith(compareByDescending<android.bluetooth.BluetoothDevice> { isPrinterClass(it) }.thenBy { it.name ?: it.address })
            .map { d -> Found(d.name ?: d.address, PrinterTarget.Bluetooth(d.address, d.name)) }
    }

    @SuppressLint("MissingPermission")
    private fun isPrinterClass(d: android.bluetooth.BluetoothDevice): Boolean = runCatching {
        d.bluetoothClass?.majorDeviceClass == android.bluetooth.BluetoothClass.Device.Major.IMAGING
    }.getOrDefault(false)

    /** Attached USB devices that can take print data (a printer-class or bulk OUT interface). */
    fun attachedUsb(context: Context): List<Found> {
        val usb = context.getSystemService(UsbManager::class.java) ?: return emptyList()
        return usb.deviceList.values.filter { bulkOut(it) != null }.map { d ->
            val name = listOfNotNull(d.manufacturerName, d.productName).joinToString(" ").ifBlank { d.deviceName }
            Found(name, PrinterTarget.Usb(d.vendorId, d.productId, name))
        }
    }

    fun usbHasPermission(context: Context, target: PrinterTarget.Usb): Boolean {
        val usb = context.getSystemService(UsbManager::class.java) ?: return false
        val d = usb.deviceList.values.firstOrNull { it.vendorId == target.vendorId && it.productId == target.productId } ?: return false
        return usb.hasPermission(d)
    }

    /** Ask the system for access to [target]; the answer arrives as an [ACTION_USB_PERMISSION] broadcast. */
    fun requestUsbPermission(context: Context, target: PrinterTarget.Usb): Boolean {
        val usb = context.getSystemService(UsbManager::class.java) ?: return false
        val d = usb.deviceList.values.firstOrNull { it.vendorId == target.vendorId && it.productId == target.productId } ?: return false
        requestUsbPermission(context, d)
        return true
    }

    fun requestUsbPermission(context: Context, device: UsbDevice) {
        val usb = context.getSystemService(UsbManager::class.java) ?: return
        // Mutable: the system adds the device and the grant to the intent. Explicit (package) as API 34 requires.
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        usb.requestPermission(device, PendingIntent.getBroadcast(context, 0, intent, flags))
    }

    /**
     * The interface and bulk OUT endpoint print data goes to: the USB printer class (7) first, else the first
     * interface with a bulk OUT endpoint (many thermal printers report a vendor-specific class).
     */
    fun bulkOut(device: UsbDevice): Pair<UsbInterface, UsbEndpoint>? {
        val interfaces = (0 until device.interfaceCount).map { device.getInterface(it) }
        val ordered = interfaces.sortedByDescending { it.interfaceClass == UsbConstants.USB_CLASS_PRINTER }
        for (intf in ordered) {
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_OUT) return intf to ep
            }
        }
        return null
    }
}
