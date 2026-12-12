package io.sageki.rainbow.core

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Process
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android UsbManager HID transport for Rainbow-ONGEKI-2 (VID 0x0CA3, PID 0x0021).
 *
 * Follows KanadeDX-Oniimai's single-reader-thread `requestWait()` ownership model so
 * LED Interrupt OUT completions never steal button/lever Input Reports.
 */
class UsbIo4Transport(
    override val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val hidInterface: UsbInterface,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint?,
) : ControllerTransport {

    interface Listener {
        fun onInputReport(bytes: ByteArray, length: Int)
        fun onDisconnected(reason: String)
    }

    private class PendingOutput(val buffer: ByteBuffer) {
        val completion = CompletableFuture<Int>()
    }

    private val open = AtomicBoolean(true)
    private val outputFailed = AtomicBoolean(false)
    private val submissionLock = Any()

    private val inRequest = UsbRequest()
    private val outRequest = UsbRequest()
    private val interruptOutReady: Boolean

    @Volatile
    private var pendingOutput: PendingOutput? = null

    private var readerThread: Thread? = null

    init {
        if (!inRequest.initialize(connection, inEndpoint)) {
            throw IOException("Failed to initialize HID Interrupt IN UsbRequest")
        }
        interruptOutReady = outEndpoint != null && outRequest.initialize(connection, outEndpoint)
    }

    override fun start(listener: ControllerTransport.Listener) {
        start(object : Listener {
            override fun onInputReport(bytes: ByteArray, length: Int) {
                val state = RainbowIo4Protocol.parseInputReport(bytes, length) ?: return
                listener.onInputState(state)
            }

            override fun onDisconnected(reason: String) {
                listener.onDisconnected(reason)
            }
        })
    }

    fun start(listener: Listener) {
        if (readerThread != null) return
        val capacity = maxOf(64, inEndpoint.maxPacketSize)
        val thread = Thread({ runReaderLoop(capacity, listener) }, "Rainbow-IO4-HID")
        readerThread = thread
        thread.start()
    }

    private fun runReaderLoop(capacity: Int, listener: Listener) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buffer = ByteBuffer.allocate(capacity)
        var queued = false
        try {
            while (open.get()) {
                if (!queued) {
                    synchronized(submissionLock) {
                        if (!open.get()) return
                        buffer.clear()
                        if (!inRequest.queue(buffer)) {
                            throw IOException("Failed to queue HID IN UsbRequest")
                        }
                        queued = true
                    }
                }

                val done: UsbRequest? = try {
                    connection.requestWait(1000)
                } catch (_: TimeoutException) {
                    continue
                }
                if (!open.get()) break

                if (done === outRequest) {
                    pendingOutput?.let { out ->
                        out.completion.complete(out.buffer.position())
                    }
                    continue
                }

                if (done !== inRequest) {
                    throw IOException("HID handle closed or unexpected UsbRequest completed")
                }

                queued = false
                buffer.flip()
                val n = buffer.remaining()
                if (n > 0) {
                    val copy = ByteArray(n)
                    buffer.get(copy)
                    listener.onInputReport(copy, n)
                }
            }
        } catch (t: Throwable) {
            outputFailed.set(true)
            pendingOutput?.completion?.completeExceptionally(t)
            if (open.get()) {
                listener.onDisconnected(t.message ?: t.javaClass.simpleName)
            }
        }
    }

    override fun writeLedChannels(channels18: ByteArray) {
        if (channels18.size == RainbowIo4Protocol.LED_CHANNEL_COUNT) {
            writeLedReport(RainbowIo4Protocol.encodeLedReport(channels18))
        }
    }

    /**
     * Send a 63-byte HID LED report. Errors disable LED output on this handle without
     * interrupting button/lever input polling.
     */
    @Synchronized
    fun writeLedReport(report: ByteArray) {
        if (!open.get() || outputFailed.get()) return
        if (Thread.currentThread() === readerThread) return

        if (!interruptOutReady) {
            val sent = try {
                synchronized(submissionLock) {
                    if (!open.get()) return
                    connection.controlTransfer(
                        0x21,
                        0x09,
                        0x0200 or RainbowIo4Protocol.OUTPUT_REPORT_ID,
                        hidInterface.id,
                        report,
                        report.size,
                        300,
                    )
                }
            } catch (_: RuntimeException) {
                outputFailed.set(true)
                return
            }
            if (sent != report.size) {
                outputFailed.set(true)
            }
            return
        }

        val outBuf = ByteBuffer.allocateDirect(report.size).apply {
            put(report)
            flip()
        }
        val output = PendingOutput(outBuf)
        try {
            synchronized(submissionLock) {
                if (!open.get()) return
                pendingOutput = output
                if (!outRequest.queue(output.buffer)) {
                    throw IOException("Failed to queue HID OUT UsbRequest")
                }
            }
            val written = output.completion.get(500, TimeUnit.MILLISECONDS)
            if (written != report.size) {
                outputFailed.set(true)
            }
        } catch (_: Throwable) {
            outputFailed.set(true)
            try {
                outRequest.cancel()
            } catch (_: Throwable) {
            }
        } finally {
            if (pendingOutput === output) {
                pendingOutput = null
            }
        }
    }

    fun readFeatureReport(reportId: Int = RainbowManagerProtocol.FEATURE_REPORT_ID): ByteArray {
        if (!open.get()) throw IOException("USB transport is closed")
        val buf = ByteArray(RainbowManagerProtocol.PACKET_SIZE)
        val n = synchronized(submissionLock) {
            if (!open.get()) throw IOException("USB transport is closed")
            connection.controlTransfer(
                0xA1,
                0x01,
                0x0300 or (reportId and 0xFF),
                hidInterface.id,
                buf,
                buf.size,
                500,
            )
        }
        if (n < 44) {
            throw IOException("HID GET_FEATURE($reportId) failed (len=$n)")
        }
        return buf.copyOf(n)
    }

    fun writeFeatureReport(
        packet: ByteArray,
        reportId: Int = RainbowManagerProtocol.FEATURE_REPORT_ID,
    ) {
        if (!open.get()) throw IOException("USB transport is closed")
        val sent = synchronized(submissionLock) {
            if (!open.get()) throw IOException("USB transport is closed")
            connection.controlTransfer(
                0x21,
                0x09,
                0x0300 or (reportId and 0xFF),
                hidInterface.id,
                packet,
                packet.size,
                500,
            )
        }
        if (sent < 0) {
            throw IOException("HID SET_FEATURE($reportId) failed (rc=$sent)")
        }
    }

    override fun close() {
        if (!open.compareAndSet(true, false)) return
        pendingOutput?.completion?.cancel(true)
        try {
            inRequest.cancel()
        } catch (_: Throwable) {
        }
        try {
            outRequest.cancel()
        } catch (_: Throwable) {
        }
        try {
            connection.releaseInterface(hidInterface)
        } catch (_: Throwable) {
        }
        try {
            connection.close()
        } catch (_: Throwable) {
        }
        try {
            inRequest.close()
        } catch (_: Throwable) {
        }
        try {
            outRequest.close()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val HID_PROTOCOL_KEYBOARD = 1

        fun findRainbowDevices(usbManager: UsbManager): List<UsbDevice> =
            usbManager.deviceList.values.filter {
                it.vendorId == RainbowIo4Protocol.VID && it.productId == RainbowIo4Protocol.PID
            }

        fun findAnyRainbowVendorDevices(usbManager: UsbManager): List<UsbDevice> =
            usbManager.deviceList.values
                .filter { it.vendorId == RainbowIo4Protocol.VID }
                .sortedByDescending { it.productId == RainbowIo4Protocol.PID }

        private fun candidateHidInterfaces(device: UsbDevice): List<UsbInterface> {
            val allHid = ArrayList<UsbInterface>()
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_HID) {
                    allHid.add(intf)
                }
            }
            return allHid.sortedWith(
                compareBy<UsbInterface>(
                    { it.interfaceProtocol == HID_PROTOCOL_KEYBOARD },
                    { findIntEndpoint(it, UsbConstants.USB_DIR_IN) == null },
                ),
            )
        }

        fun readRainbowConfigDirect(usbManager: UsbManager, device: UsbDevice): RainbowManagerProtocol.RainbowManagerConfig {
            if (!usbManager.hasPermission(device)) {
                throw SecurityException("Missing USB permission for ${device.deviceName}")
            }
            val candidates = candidateHidInterfaces(device)
            if (candidates.isEmpty()) {
                throw IOException("No HID interface found on ${device.deviceName}")
            }
            val conn = usbManager.openDevice(device)
                ?: throw IOException("UsbManager.openDevice returned null")
            try {
                var lastErr: String? = null
                for (intf in candidates) {
                    if (!conn.claimInterface(intf, true)) {
                        lastErr = "claimInterface(${intf.id}) failed"
                        continue
                    }
                    try {
                        val buf = ByteArray(RainbowManagerProtocol.PACKET_SIZE)
                        val n = conn.controlTransfer(
                            0xA1,
                            0x01,
                            0x0300 or RainbowManagerProtocol.FEATURE_REPORT_ID,
                            intf.id,
                            buf,
                            buf.size,
                            500,
                        )
                        if (n >= 44) {
                            val parsed = RainbowManagerProtocol.parseFeatureReport(buf, n)
                            if (parsed != null) return parsed
                        }
                        lastErr = "GET_FEATURE(2) on if#${intf.id} returned $n"
                    } finally {
                        try {
                            conn.releaseInterface(intf)
                        } catch (_: Throwable) {
                        }
                    }
                }
                throw IOException(lastErr ?: "Failed to read Rainbow Feature Report 2")
            } finally {
                conn.close()
            }
        }

        fun writeRainbowConfigDirect(
            usbManager: UsbManager,
            device: UsbDevice,
            config: RainbowManagerProtocol.RainbowManagerConfig,
        ) {
            if (!usbManager.hasPermission(device)) {
                throw SecurityException("Missing USB permission for ${device.deviceName}")
            }
            val candidates = candidateHidInterfaces(device)
            if (candidates.isEmpty()) {
                throw IOException("No HID interface found on ${device.deviceName}")
            }
            val packet = RainbowManagerProtocol.encodeFeaturePacket(config)
            val conn = usbManager.openDevice(device)
                ?: throw IOException("UsbManager.openDevice returned null")
            try {
                var lastErr: String? = null
                for (intf in candidates) {
                    if (!conn.claimInterface(intf, true)) {
                        lastErr = "claimInterface(${intf.id}) failed"
                        continue
                    }
                    try {
                        val sent = conn.controlTransfer(
                            0x21,
                            0x09,
                            0x0300 or RainbowManagerProtocol.FEATURE_REPORT_ID,
                            intf.id,
                            packet,
                            packet.size,
                            500,
                        )
                        if (sent >= 0) return
                        lastErr = "SET_FEATURE(2) on if#${intf.id} returned $sent"
                    } finally {
                        try {
                            conn.releaseInterface(intf)
                        } catch (_: Throwable) {
                        }
                    }
                }
                throw IOException(lastErr ?: "Failed to write Rainbow Feature Report 2")
            } finally {
                conn.close()
            }
        }

        fun selectIo4Interface(device: UsbDevice): UsbInterface? {
            var fallback: UsbInterface? = null
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass != UsbConstants.USB_CLASS_HID) continue
                if (intf.interfaceProtocol == HID_PROTOCOL_KEYBOARD) continue

                if (findIntEndpoint(intf, UsbConstants.USB_DIR_IN) != null) {
                    return intf
                }
                if (fallback == null) {
                    fallback = intf
                }
            }
            return fallback
        }

        fun open(usbManager: UsbManager, device: UsbDevice): UsbIo4Transport {
            if (!usbManager.hasPermission(device)) {
                throw SecurityException("Missing USB permission for ${device.deviceName}")
            }
            val intf = selectIo4Interface(device)
                ?: throw IOException("No non-keyboard HID interface found on ${device.deviceName}")
            val inEp = findIntEndpoint(intf, UsbConstants.USB_DIR_IN)
                ?: throw IOException("No Interrupt IN endpoint on interface ${intf.id}")
            val outEp = findIntEndpoint(intf, UsbConstants.USB_DIR_OUT)

            val conn = usbManager.openDevice(device)
                ?: throw IOException("UsbManager.openDevice returned null")
            if (!conn.claimInterface(intf, true)) {
                conn.close()
                throw IOException("Failed to claim USB interface ${intf.id}")
            }
            return try {
                UsbIo4Transport(device, conn, intf, inEp, outEp)
            } catch (t: Throwable) {
                try {
                    conn.releaseInterface(intf)
                } catch (_: Throwable) {
                }
                conn.close()
                throw t
            }
        }

        private fun findIntEndpoint(intf: UsbInterface, direction: Int): UsbEndpoint? {
            for (i in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT && ep.direction == direction) {
                    return ep
                }
            }
            return null
        }
    }
}
