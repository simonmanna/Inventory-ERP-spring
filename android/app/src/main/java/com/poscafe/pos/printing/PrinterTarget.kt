package com.poscafe.pos.printing

/**
 * Where the receipt printer (and the cash drawer hanging off it) is reached. TCP 9100 is the default and what every
 * till configured before Bluetooth/USB support keeps using; Bluetooth Classic SPP and USB printer class are the other
 * two transports. Chosen in More → Receipt printer and stored in [com.poscafe.pos.data.DeviceConfig].
 */
sealed interface PrinterTarget {
    /** Short human description for the settings screen and error messages. */
    val label: String

    /** Raw TCP (ESC/POS "port 9100" / JetDirect). */
    data class Tcp(val host: String, val port: Int = DEFAULT_PORT) : PrinterTarget {
        override val label: String get() = if (port == DEFAULT_PORT) host else "$host:$port"
    }

    /** Bluetooth Classic, Serial Port Profile, to a paired printer by MAC [address]. */
    data class Bluetooth(val address: String, val name: String? = null) : PrinterTarget {
        override val label: String get() = name?.let { "$it ($address)" } ?: address
    }

    /**
     * A USB printer (host mode), matched by [vendorId]/[productId]: the kernel device name changes on every replug,
     * the ids do not. [name] is only for display.
     */
    data class Usb(val vendorId: Int, val productId: Int, val name: String? = null) : PrinterTarget {
        override val label: String get() = (name ?: "USB printer") + " (%04x:%04x)".format(vendorId, productId)
    }

    companion object {
        const val DEFAULT_PORT = 9100
        const val TRANSPORT_TCP = "tcp"
        const val TRANSPORT_BLUETOOTH = "bluetooth"
        const val TRANSPORT_USB = "usb"

        /** `host` or `host:port` (port 1–65535) → a TCP target; null when blank or malformed. */
        fun parseTcp(text: String?): Tcp? {
            val t = text?.trim().orEmpty()
            if (t.isEmpty()) return null
            val colon = t.lastIndexOf(':')
            // A bare IPv6 address has several colons and no port: treat the whole text as the host.
            if (colon <= 0 || t.count { it == ':' } > 1) return Tcp(t)
            val port = t.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val host = t.substring(0, colon).trim().takeIf { it.isNotEmpty() } ?: return null
            return Tcp(host, port)
        }
    }
}
