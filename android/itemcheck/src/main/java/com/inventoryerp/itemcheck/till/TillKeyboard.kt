package com.inventoryerp.itemcheck.till

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Where the phone stands as a scanner for the till's computer. */
sealed interface Link {
    /** This phone cannot do it, whatever is set. */
    data object NotPossible : Link
    data object BluetoothOff : Link
    data object NotAllowed : Link
    data object Starting : Link
    /** The computer may be chosen now. */
    data object Ready : Link
    data class Connecting(val name: String) : Link
    data class Connected(val name: String) : Link
}

/** The keys of an English keyboard that a barcode needs. */
object Keys {
    private const val SHIFT = 0x02
    const val ENTER = 0x28

    /** Shift or not, and the key; null for a character no barcode of a shop has. */
    fun of(c: Char): Pair<Int, Int>? = when (c) {
        in '1'..'9' -> 0 to 0x1E + (c - '1')
        '0' -> 0 to 0x27
        in 'a'..'z' -> 0 to 0x04 + (c - 'a')
        in 'A'..'Z' -> SHIFT to 0x04 + (c - 'A')
        '-' -> 0 to 0x2D
        '.' -> 0 to 0x37
        '/' -> 0 to 0x38
        ' ' -> 0 to 0x2C
        else -> null
    }

    /** What a keyboard sends when a key goes down; all zeros mean that every key is up. */
    fun down(shift: Int, key: Int) = byteArrayOf(shift.toByte(), 0, key.toByte(), 0, 0, 0, 0, 0)
    val up = ByteArray(8)

    /** A keyboard, in the language of the Bluetooth and USB standard for input devices (report 1: eight modifier bits, a spare byte, six keys). */
    val DESCRIPTOR: ByteArray = intArrayOf(
        0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, 0x01,
        0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
        0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00,
        0xC0,
    ).map(Int::toByte).toByteArray()
}

/**
 * The phone as a barcode scanner for the till's computer: over Bluetooth it is a keyboard that types the code and presses Enter,
 * which is all a hand scanner does. Whether a phone may do this is up to its maker, so the trial finds out.
 */
@SuppressLint("MissingPermission") // asked for in [start]; a right taken away meanwhile is caught
@RequiresApi(Build.VERSION_CODES.P)
class TillKeyboard(private val context: Context) {
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private var registered = false
    private val _link = MutableStateFlow<Link>(Link.Starting)
    val link: StateFlow<Link> = _link

    private val events = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(device: BluetoothDevice?, registered: Boolean) {
            // The phone takes it back whenever another app covers this one; [start] then asks for it again
            this@TillKeyboard.registered = registered
            _link.value = if (registered) Link.Ready else Link.Starting
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> { host = device; _link.value = Link.Connected(name(device)) }
                BluetoothProfile.STATE_CONNECTING -> _link.value = Link.Connecting(name(device))
                BluetoothProfile.STATE_DISCONNECTED -> { host = null; _link.value = Link.Ready }
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            hid?.replyReport(device, type, id, Keys.up)
        }
    }

    private val service = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            hid = proxy as BluetoothHidDevice
            register(proxy)
        }

        override fun onServiceDisconnected(profile: Int) { hid = null; _link.value = Link.NotPossible }
    }

    private fun register(proxy: BluetoothHidDevice) {
        val about = BluetoothHidDeviceAppSdpSettings("AXEN Item Check", "Barcode scanner", "AXEN", BluetoothHidDevice.SUBCLASS1_KEYBOARD, Keys.DESCRIPTOR)
        if (!proxy.registerApp(about, null, null, Runnable::run, events)) _link.value = Link.NotPossible
    }

    /** Called whenever the page comes to the front. */
    fun start() {
        if (registered) return
        hid?.takeIf { missing(context).isEmpty() && adapter?.isEnabled == true }?.let { return register(it) }
        val on = adapter
        _link.value = when {
            on == null -> Link.NotPossible
            missing(context).isNotEmpty() -> Link.NotAllowed
            !on.isEnabled -> Link.BluetoothOff
            // A phone without this service says so at once
            on.getProfileProxy(context, service, BluetoothProfile.HID_DEVICE) -> Link.Starting
            else -> Link.NotPossible
        }
    }

    /** The computers this phone is paired with. */
    fun paired(): List<Pair<String, String>> = runCatching { adapter?.bondedDevices.orEmpty().map { name(it) to it.address }.sortedBy { it.first } }.getOrDefault(emptyList())

    fun connect(address: String) {
        val device = adapter?.bondedDevices?.firstOrNull { it.address == address } ?: return
        _link.value = if (hid?.connect(device) == true) Link.Connecting(name(device)) else Link.Ready
    }

    /** Types the code and presses Enter. False when nobody listens. */
    suspend fun type(code: String): Boolean {
        val to = host ?: return false
        val keys = code.mapNotNull(Keys::of) + (0 to Keys.ENTER)
        for ((shift, key) in keys) for (report in listOf(Keys.down(shift, key), Keys.up)) {
            if (hid?.sendReport(to, 1, report) != true) return false
            delay(8)
        }
        return true
    }

    fun stop() {
        runCatching {
            host?.let { hid?.disconnect(it) }
            hid?.unregisterApp()
            hid?.let { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it) }
        }
        hid = null
        host = null
        registered = false
    }

    private fun name(device: BluetoothDevice) = runCatching { device.name }.getOrNull() ?: device.address

    companion object {
        /** The rights the person has to give first. */
        fun missing(context: Context): List<String> =
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE) else emptyList())
                .filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
    }
}
