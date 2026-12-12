package io.sageki.rainbow.core

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Process
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Android UsbManager transport for ONTROLLER WinUSB (`VID 0x0E8F / PID 0x1216`).
 *
 * Uses `MI_00` (`0x84` Interrupt IN 7B, `0x03` Bulk OUT 33B) for arcade IO,
 * and allows synchronized access to `MI_01` (`0x82`/`0x01`) for `OntrollerOptionsClient`.
 */
class UsbOntrollerTransport(
    override val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val winUsbInterface: UsbInterface,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint?,
) : ControllerTransport {

    private val open = AtomicBoolean(true)
    private val submissionLock = Any()
    private val optionsLock = Any()
    private val ledLock = ReentrantLock()
    private val ledCondition = ledLock.newCondition()

    @Volatile
    private var latestLedPacket: ByteArray? = null
    private var lastChannels18: ByteArray? = null
    private var leftSidePressed = false
    private var rightSidePressed = false
    private var ledDirty = false

    private val inRequest = UsbRequest()
    private var readerThread: Thread? = null
    private var ledThread: Thread? = null

    init {
        if (!inRequest.initialize(connection, inEndpoint)) {
            throw IOException("Failed to initialize ONTROLLER IN UsbRequest")
        }
    }

    override fun start(listener: ControllerTransport.Listener) {
        if (readerThread != null) return
        val capacity = maxOf(OntrollerProtocol.INPUT_PACKET_SIZE, inEndpoint.maxPacketSize)
        val thread = Thread({ runReaderLoop(capacity, listener) }, "ONTROLLER-WinUSB-IN")
        readerThread = thread
        thread.start()
        if (outEndpoint != null && ledThread == null) {
            val outThread = Thread({ runLedLoop(outEndpoint) }, "ONTROLLER-WinUSB-OUT")
            ledThread = outThread
            outThread.start()
        }
    }

    private fun runReaderLoop(capacity: Int, listener: ControllerTransport.Listener) {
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
                            throw IOException("Failed to queue ONTROLLER IN UsbRequest")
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

                if (done !== inRequest) {
                    throw IOException("ONTROLLER USB handle closed or unexpected UsbRequest completed")
                }

                queued = false
                buffer.flip()
                val n = buffer.remaining()
                if (n >= OntrollerProtocol.INPUT_PACKET_SIZE) {
                    val copy = ByteArray(n)
                    buffer.get(copy)
                    val state = OntrollerProtocol.parseInputReport(copy, n)
                    if (state != null) {
                        updateSidePressed(
                            leftSide = (state.leftButtons and RainbowIo4Protocol.BTN_SIDE) != 0,
                            rightSide = (state.rightButtons and RainbowIo4Protocol.BTN_SIDE) != 0,
                        )
                        listener.onInputState(state)
                    }
                }
            }
        } catch (t: Throwable) {
            if (open.get()) {
                listener.onDisconnected(t.message ?: t.javaClass.simpleName)
            }
        }
    }

    override fun writeLedChannels(channels18: ByteArray) {
        if (!open.get() || outEndpoint == null) return
        val snapshot = channels18.copyOf()
        ledLock.withLock {
            lastChannels18 = snapshot
            latestLedPacket = OntrollerProtocol.encodeLedReport(
                channels18 = snapshot,
                leftSidePressed = leftSidePressed,
                rightSidePressed = rightSidePressed,
            )
            ledDirty = true
            ledCondition.signalAll()
        }
    }

    private fun updateSidePressed(leftSide: Boolean, rightSide: Boolean) {
        if (!open.get() || outEndpoint == null) return
        ledLock.withLock {
            if (leftSide == leftSidePressed && rightSide == rightSidePressed) return
            leftSidePressed = leftSide
            rightSidePressed = rightSide
            val channels = lastChannels18 ?: return
            latestLedPacket = OntrollerProtocol.encodeLedReport(
                channels18 = channels,
                leftSidePressed = leftSide,
                rightSidePressed = rightSide,
            )
            ledDirty = true
            ledCondition.signalAll()
        }
    }

    private fun runLedLoop(ep: UsbEndpoint) {
        while (open.get()) {
            val pkt: ByteArray? = ledLock.withLock {
                if (open.get() && !ledDirty) {
                    val waitMs = if (latestLedPacket == null) 250L else 20L
                    try {
                        ledCondition.await(waitMs, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
                ledDirty = false
                latestLedPacket
            }
            if (!open.get()) break
            if (pkt != null) {
                try {
                    connection.bulkTransfer(ep, pkt, pkt.size, 200)
                } catch (_: Throwable) {
                    // Recover on the next 20ms refresh tick
                }
            }
        }
    }

    fun <T> withOptionsClient(block: (OntrollerOptionsClient) -> T): T {
        synchronized(optionsLock) {
            if (!open.get()) throw IOException("ONTROLLER transport is closed")
            val optIntf = selectOptionsInterface(device)
                ?: throw IOException("No ONTROLLER config interface (MI_01) found")
            val inEp = findEndpoint(optIntf, UsbConstants.USB_DIR_IN, OntrollerOptionsClientInHint)
                ?: throw IOException("No IN endpoint on ONTROLLER config interface")
            val outEp = findEndpoint(optIntf, UsbConstants.USB_DIR_OUT, OntrollerOptionsClientOutHint)
                ?: throw IOException("No OUT endpoint on ONTROLLER config interface")
            if (!connection.claimInterface(optIntf, true)) {
                throw IOException("Failed to claim ONTROLLER config interface ${optIntf.id}")
            }
            return OntrollerOptionsClient(
                connection = connection,
                usbInterface = optIntf,
                inEndpoint = inEp,
                outEndpoint = outEp,
                closeConnectionOnClose = false,
            ).use(block)
        }
    }

    override fun close() {
        if (!open.compareAndSet(true, false)) return
        ledLock.withLock {
            latestLedPacket = null
            lastChannels18 = null
            leftSidePressed = false
            rightSidePressed = false
            ledDirty = false
            ledCondition.signalAll()
        }
        ledThread?.interrupt()
        try {
            inRequest.cancel()
        } catch (_: Throwable) {
        }
        try {
            connection.releaseInterface(winUsbInterface)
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
    }

    companion object {
        private const val OntrollerOptionsClientInHint = 0x82
        private const val OntrollerOptionsClientOutHint = 0x01

        fun findOntrollerWinUsbDevices(usbManager: UsbManager): List<UsbDevice> =
            usbManager.deviceList.values.filter {
                it.vendorId == OntrollerProtocol.VID && it.productId == OntrollerProtocol.PID_WINUSB
            }

        fun findAnyOntrollerDevices(usbManager: UsbManager): List<UsbDevice> =
            usbManager.deviceList.values
                .filter { it.vendorId == OntrollerProtocol.VID }
                .sortedByDescending { it.productId == OntrollerProtocol.PID_WINUSB }

        fun selectWinUsbInterface(device: UsbDevice): UsbInterface? {
            var fallback: UsbInterface? = null
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                val inEp = findEndpoint(intf, UsbConstants.USB_DIR_IN, OntrollerProtocol.INPUT_EP_ADDR)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC && inEp != null) {
                    return intf
                }
                if (fallback == null && intf.id == 0 && inEp != null) {
                    fallback = intf
                }
            }
            return fallback
        }

        fun selectOptionsInterface(device: UsbDevice): UsbInterface? {
            var fallback: UsbInterface? = null
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                val inEp = findEndpoint(intf, UsbConstants.USB_DIR_IN, OntrollerOptionsClientInHint)
                val outEp = findEndpoint(intf, UsbConstants.USB_DIR_OUT, OntrollerOptionsClientOutHint)
                if (inEp == null || outEp == null) continue
                if (inEp.maxPacketSize < OntrollerOptionsProtocol.PACKET_SIZE ||
                    outEp.maxPacketSize < OntrollerOptionsProtocol.PACKET_SIZE
                ) {
                    continue
                }
                if (intf.id == 1 || intf.interfaceClass == UsbConstants.USB_CLASS_HID) {
                    return intf
                }
                if (fallback == null) {
                    fallback = intf
                }
            }
            return fallback
        }

        fun open(usbManager: UsbManager, device: UsbDevice): UsbOntrollerTransport {
            if (!usbManager.hasPermission(device)) {
                throw SecurityException("Missing USB permission for ${device.deviceName}")
            }
            val intf = selectWinUsbInterface(device)
                ?: throw IOException("No WinUSB IO interface found on ${device.deviceName} (請確認已切換為 WINUSB 模式)")
            val inEp = findEndpoint(intf, UsbConstants.USB_DIR_IN, OntrollerProtocol.INPUT_EP_ADDR)
                ?: throw IOException("No IN endpoint on ONTROLLER interface ${intf.id}")
            val outEp = findEndpoint(intf, UsbConstants.USB_DIR_OUT, OntrollerProtocol.OUTPUT_EP_ADDR)

            val conn = usbManager.openDevice(device)
                ?: throw IOException("UsbManager.openDevice returned null")
            if (!conn.claimInterface(intf, true)) {
                conn.close()
                throw IOException("Failed to claim ONTROLLER interface ${intf.id}")
            }
            return try {
                UsbOntrollerTransport(device, conn, intf, inEp, outEp)
            } catch (t: Throwable) {
                try {
                    conn.releaseInterface(intf)
                } catch (_: Throwable) {
                }
                conn.close()
                throw t
            }
        }

        fun openOptionsClientDirect(usbManager: UsbManager, device: UsbDevice): OntrollerOptionsClient {
            if (!usbManager.hasPermission(device)) {
                throw SecurityException("Missing USB permission for ${device.deviceName}")
            }
            val intf = selectOptionsInterface(device)
                ?: throw IOException("No ONTROLLER options interface found on ${device.deviceName}")
            val inEp = findEndpoint(intf, UsbConstants.USB_DIR_IN, OntrollerOptionsClientInHint)
                ?: throw IOException("No IN endpoint on ONTROLLER options interface ${intf.id}")
            val outEp = findEndpoint(intf, UsbConstants.USB_DIR_OUT, OntrollerOptionsClientOutHint)
                ?: throw IOException("No OUT endpoint on ONTROLLER options interface ${intf.id}")

            val conn = usbManager.openDevice(device)
                ?: throw IOException("UsbManager.openDevice returned null")
            if (!conn.claimInterface(intf, true)) {
                conn.close()
                throw IOException("Failed to claim ONTROLLER options interface ${intf.id}")
            }
            return OntrollerOptionsClient(
                connection = conn,
                usbInterface = intf,
                inEndpoint = inEp,
                outEndpoint = outEp,
                closeConnectionOnClose = true,
            )
        }

        private fun findEndpoint(
            intf: UsbInterface,
            direction: Int,
            preferredAddress: Int,
        ): UsbEndpoint? {
            var fallback: UsbEndpoint? = null
            for (i in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(i)
                if (ep.direction != direction) continue
                if (ep.address == preferredAddress) return ep
                if (fallback == null) fallback = ep
            }
            return fallback
        }
    }
}
