package io.sageki.rainbow.core

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight pure-Android-UsbManager USB serial transport for Rainbow's built-in PN532 reader.
 * Supports USB CDC-ACM (ESP32-S2F / STM32 / RP2040 / ATmega32U4) as well as CH340, CP210x, and FTDI bridges.
 */
class UsbSerialTransport(
    val device: UsbDevice,
    private val driverType: DriverType,
    private val connection: UsbDeviceConnection,
    private val claimedInterfaces: List<UsbInterface>,
    private val controlInterfaceId: Int,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint,
) : Closeable {

    enum class DriverType {
        CDC_ACM,
        CH340,
        CP210X,
        FTDI,
    }

    private val open = AtomicBoolean(true)
    private val writeLock = Any()
    private val readLock = Any()
    private var ftdiCarryOver = ByteArray(0)
    private var ftdiCarryOff = 0

    fun setBaudRate(baudRate: Int) {
        if (!open.get()) return
        when (driverType) {
            DriverType.CDC_ACM -> {
                val lineCoding = byteArrayOf(
                    (baudRate and 0xFF).toByte(),
                    ((baudRate ushr 8) and 0xFF).toByte(),
                    ((baudRate ushr 16) and 0xFF).toByte(),
                    ((baudRate ushr 24) and 0xFF).toByte(),
                    0x00, // 1 stop bit
                    0x00, // no parity
                    0x08, // 8 data bits
                )
                connection.controlTransfer(0x21, 0x20, 0x0000, controlInterfaceId, lineCoding, lineCoding.size, 300)
                connection.controlTransfer(0x21, 0x22, 0x0003, controlInterfaceId, null, 0, 300) // DTR | RTS
            }

            DriverType.CH340 -> {
                connection.controlTransfer(0x40, 0xA1, 0x0000, 0x0000, null, 0, 300)
                val baudIndex = when (baudRate) {
                    38400 -> 0x6483
                    115200 -> 0xCC83
                    else -> 0xCC83
                }
                connection.controlTransfer(0x40, 0x9A, 0x1312, baudIndex, null, 0, 300)
                connection.controlTransfer(0x40, 0x9A, 0x2518, 0x00C3, null, 0, 300)
                connection.controlTransfer(0x40, 0xA4, 0xFF9F, 0x0000, null, 0, 300) // DTR | RTS
            }

            DriverType.CP210X -> {
                connection.controlTransfer(0x41, 0x00, 0x0001, controlInterfaceId, null, 0, 300) // IFC_ENABLE
                connection.controlTransfer(0x41, 0x03, 0x0800, controlInterfaceId, null, 0, 300) // 8N1
                connection.controlTransfer(0x41, 0x07, 0x0303, controlInterfaceId, null, 0, 300) // DTR | RTS
                val baudLe = byteArrayOf(
                    (baudRate and 0xFF).toByte(),
                    ((baudRate ushr 8) and 0xFF).toByte(),
                    ((baudRate ushr 16) and 0xFF).toByte(),
                    ((baudRate ushr 24) and 0xFF).toByte(),
                )
                connection.controlTransfer(0x41, 0x1E, 0x0000, controlInterfaceId, baudLe, baudLe.size, 300)
            }

            DriverType.FTDI -> {
                val port = controlInterfaceId + 1
                connection.controlTransfer(0x40, 0x00, 0x0000, port, null, 0, 300) // RESET
                connection.controlTransfer(0x40, 0x04, 0x0008, port, null, 0, 300) // 8N1
                connection.controlTransfer(0x40, 0x01, 0x0303, port, null, 0, 300) // DTR | RTS
                val divisor = when (baudRate) {
                    38400 -> 0x004E
                    115200 -> 0x001A
                    else -> (3_000_000 / baudRate).coerceIn(1, 0xFFFF)
                }
                connection.controlTransfer(0x40, 0x03, divisor, port, null, 0, 300)
            }
        }
    }

    fun write(data: ByteArray, timeoutMs: Int = 500): Int {
        if (!open.get()) return -1
        synchronized(writeLock) {
            if (!open.get()) return -1
            var offset = 0
            val chunkMax = maxOf(outEndpoint.maxPacketSize, 64)
            while (offset < data.size && open.get()) {
                val len = minOf(chunkMax, data.size - offset)
                val n = connection.bulkTransfer(outEndpoint, data, offset, len, timeoutMs)
                if (n <= 0) return if (offset > 0) offset else n
                offset += n
            }
            return offset
        }
    }

    fun read(buf: ByteArray, timeoutMs: Int = 150): Int {
        if (!open.get() || buf.isEmpty()) return -1
        synchronized(readLock) {
            if (!open.get()) return -1
            if (driverType == DriverType.FTDI) {
                return readFtdiStrippingModemStatus(buf, timeoutMs)
            }
            val transferBuf = ByteArray(maxOf(buf.size, inEndpoint.maxPacketSize))
            val n = connection.bulkTransfer(inEndpoint, transferBuf, transferBuf.size, timeoutMs)
            if (n <= 0) return n
            val copyLen = minOf(n, buf.size)
            System.arraycopy(transferBuf, 0, buf, 0, copyLen)
            return copyLen
        }
    }

    private fun readFtdiStrippingModemStatus(buf: ByteArray, timeoutMs: Int): Int {
        if (ftdiCarryOff < ftdiCarryOver.size) {
            val avail = ftdiCarryOver.size - ftdiCarryOff
            val take = minOf(avail, buf.size)
            System.arraycopy(ftdiCarryOver, ftdiCarryOff, buf, 0, take)
            ftdiCarryOff += take
            return take
        }
        val maxPkt = inEndpoint.maxPacketSize.coerceIn(3, 512)
        val raw = ByteArray(maxPkt * 2)
        val n = connection.bulkTransfer(inEndpoint, raw, raw.size, timeoutMs)
        if (n <= 2) return 0
        val out = ArrayList<Byte>(n)
        var pos = 0
        while (pos < n) {
            val pktEnd = minOf(pos + maxPkt, n)
            if (pktEnd - pos > 2) {
                for (i in (pos + 2) until pktEnd) {
                    out.add(raw[i])
                }
            }
            pos = pktEnd
        }
        if (out.isEmpty()) return 0
        val bytes = out.toByteArray()
        val take = minOf(bytes.size, buf.size)
        System.arraycopy(bytes, 0, buf, 0, take)
        if (take < bytes.size) {
            ftdiCarryOver = bytes
            ftdiCarryOff = take
        }
        return take
    }

    fun purgeInput() {
        val scratch = ByteArray(256)
        for (i in 0 until 8) {
            val n = read(scratch, 25)
            if (n <= 0) break
        }
    }

    override fun close() {
        if (!open.compareAndSet(true, false)) return
        for (intf in claimedInterfaces) {
            try {
                connection.releaseInterface(intf)
            } catch (_: Throwable) {
            }
        }
        try {
            connection.close()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private data class SerialSelection(
            val driverType: DriverType,
            val controlInterface: UsbInterface,
            val dataInterface: UsbInterface,
            val inEndpoint: UsbEndpoint,
            val outEndpoint: UsbEndpoint,
        )

        private fun isExcludedController(device: UsbDevice): Boolean =
            device.vendorId == OntrollerProtocol.VID &&
                (device.productId == OntrollerProtocol.PID_WINUSB || device.productId == OntrollerProtocol.PID_BOOT)

        private fun knownBridgeDriver(vid: Int, pid: Int): DriverType? = when (vid) {
            0x1A86 -> if (pid == 0x7523 || pid == 0x5523 || pid == 0x7522) DriverType.CH340 else null
            0x10C4 -> if (pid == 0xEA60 || pid == 0xEA70 || pid == 0xEA71) DriverType.CP210X else null
            0x0403 -> if (pid == 0x6001 || pid == 0x6010 || pid == 0x6011 || pid == 0x6014 || pid == 0x6015) DriverType.FTDI else null
            else -> null
        }

        private fun findBulkEndpoints(intf: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null
            for (i in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN && inEp == null) inEp = ep
                    if (ep.direction == UsbConstants.USB_DIR_OUT && outEp == null) outEp = ep
                }
            }
            return if (inEp != null && outEp != null) inEp to outEp else null
        }

        private fun selectSerialInterfaces(device: UsbDevice): SerialSelection? {
            if (isExcludedController(device)) return null

            var commIntf: UsbInterface? = null
            var dataIntf: UsbInterface? = null
            var cdcEndpoints: Pair<UsbEndpoint, UsbEndpoint>? = null
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_COMM && commIntf == null) {
                    commIntf = intf
                }
                if (intf.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA && dataIntf == null) {
                    val eps = findBulkEndpoints(intf)
                    if (eps != null) {
                        dataIntf = intf
                        cdcEndpoints = eps
                    }
                }
            }
            if (dataIntf != null && cdcEndpoints != null) {
                return SerialSelection(
                    driverType = DriverType.CDC_ACM,
                    controlInterface = commIntf ?: dataIntf,
                    dataInterface = dataIntf,
                    inEndpoint = cdcEndpoints.first,
                    outEndpoint = cdcEndpoints.second,
                )
            }

            val known = knownBridgeDriver(device.vendorId, device.productId) ?: return null
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                val eps = findBulkEndpoints(intf)
                if (eps != null) {
                    return SerialSelection(
                        driverType = known,
                        controlInterface = intf,
                        dataInterface = intf,
                        inEndpoint = eps.first,
                        outEndpoint = eps.second,
                    )
                }
            }
            return null
        }

        fun isCandidateSerialDevice(device: UsbDevice): Boolean =
            selectSerialInterfaces(device) != null

        fun findCandidateSerialDevices(usbManager: UsbManager): List<UsbDevice> =
            usbManager.deviceList.values
                .mapNotNull { dev -> selectSerialInterfaces(dev)?.let { dev to it.driverType } }
                .sortedBy { if (it.second == DriverType.CDC_ACM) 0 else 1 }
                .map { it.first }

        fun open(
            usbManager: UsbManager,
            device: UsbDevice,
            initialBaudRate: Int = 115200,
        ): UsbSerialTransport {
            if (!usbManager.hasPermission(device)) {
                throw SecurityException("Missing USB permission for ${device.deviceName}")
            }
            val sel = selectSerialInterfaces(device)
                ?: throw IOException("No compatible USB serial interface on ${device.deviceName}")
            val conn = usbManager.openDevice(device)
                ?: throw IOException("UsbManager.openDevice returned null")

            val claimed = ArrayList<UsbInterface>(2)
            try {
                if (!conn.claimInterface(sel.controlInterface, true)) {
                    throw IOException("Failed to claim serial control interface ${sel.controlInterface.id}")
                }
                claimed.add(sel.controlInterface)
                if (sel.dataInterface.id != sel.controlInterface.id) {
                    if (!conn.claimInterface(sel.dataInterface, true)) {
                        throw IOException("Failed to claim serial data interface ${sel.dataInterface.id}")
                    }
                    claimed.add(sel.dataInterface)
                }
                return UsbSerialTransport(
                    device = device,
                    driverType = sel.driverType,
                    connection = conn,
                    claimedInterfaces = claimed,
                    controlInterfaceId = sel.controlInterface.id,
                    inEndpoint = sel.inEndpoint,
                    outEndpoint = sel.outEndpoint,
                ).apply {
                    setBaudRate(initialBaudRate)
                }
            } catch (t: Throwable) {
                for (intf in claimed) {
                    try {
                        conn.releaseInterface(intf)
                    } catch (_: Throwable) {
                    }
                }
                try {
                    conn.close()
                } catch (_: Throwable) {
                }
                throw t
            }
        }
    }
}
