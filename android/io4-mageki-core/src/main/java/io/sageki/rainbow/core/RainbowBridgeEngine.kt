package io.sageki.rainbow.core

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.io.Closeable
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class BridgeSnapshot(
    val running: Boolean = false,
    val usbConnected: Boolean = false,
    val magekiConnected: Boolean = false,
    val cardReaderConnected: Boolean = false,
    val deviceName: String = "",
    val cardReaderStatus: String = "",
    val activeAimeCode: String = "",
    val lastState: RainbowIo4State? = null,
    val lastLedChannels: ByteArray = ByteArray(RainbowIo4Protocol.LED_CHANNEL_COUNT),
    val inputPackets: Long = 0L,
    val ledPackets: Long = 0L,
    val lastError: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BridgeSnapshot) return false
        return running == other.running &&
            usbConnected == other.usbConnected &&
            magekiConnected == other.magekiConnected &&
            cardReaderConnected == other.cardReaderConnected &&
            deviceName == other.deviceName &&
            cardReaderStatus == other.cardReaderStatus &&
            activeAimeCode == other.activeAimeCode &&
            lastState == other.lastState &&
            lastLedChannels.contentEquals(other.lastLedChannels) &&
            inputPackets == other.inputPackets &&
            ledPackets == other.ledPackets &&
            lastError == other.lastError
    }

    override fun hashCode(): Int {
        var result = running.hashCode()
        result = 31 * result + usbConnected.hashCode()
        result = 31 * result + magekiConnected.hashCode()
        result = 31 * result + cardReaderConnected.hashCode()
        result = 31 * result + deviceName.hashCode()
        result = 31 * result + cardReaderStatus.hashCode()
        result = 31 * result + activeAimeCode.hashCode()
        result = 31 * result + (lastState?.hashCode() ?: 0)
        result = 31 * result + lastLedChannels.contentHashCode()
        result = 31 * result + inputPackets.hashCode()
        result = 31 * result + ledPackets.hashCode()
        result = 31 * result + (lastError?.hashCode() ?: 0)
        return result
    }
}

enum class CardButtonMode {
    OFF,
    COIN,
    SERVICE,
    COIN_OR_SERVICE,
}

data class BridgeOptions(
    val controllerType: ControllerType = ControllerType.RAINBOW,
    val mageki: MagekiConfig = MagekiConfig(),
    val ledEnabled: Boolean = true,
    val invertLever: Boolean = false,
    val leverDeadband: Int = MagekiProtocol.DEFAULT_LEVER_DEADBAND,
    val aimeAccessCode: String = "",
    val cardButtonMode: CardButtonMode = CardButtonMode.COIN_OR_SERVICE,
    val cardReaderEnabled: Boolean = true,
    val onCardButtonFallback: ((Boolean) -> Unit)? = null,
)

/**
 * Coordinates USB IO4 polling, Mageki socket transport, and automatic USB reconnection.
 */
class RainbowBridgeEngine(
    private val usbManager: UsbManager,
    private val options: BridgeOptions,
    private val onSnapshot: (BridgeSnapshot) -> Unit = {},
) : Closeable {

    private val running = AtomicBoolean(false)
    private val inputCount = AtomicLong(0L)
    private val ledCount = AtomicLong(0L)
    private val stateLock = Any()

    private val scanLock = Any()
    private val cardReaderLock = Any()

    @Volatile
    private var aimeBcd: ByteArray? = MagekiProtocol.parseAimeAccessCode(options.aimeAccessCode)

    @Volatile
    private var activeScanFrameOverride: ByteArray? = null

    private val coinController = CoinButtonController(
        longPressScanEnabled = aimeBcd != null && options.cardButtonMode != CardButtonMode.OFF,
    )

    @Volatile
    private var lastFallbackPressed = false

    @Volatile
    private var pendingWakeupDeadlineMs = 0L

    @Volatile
    private var usbTransport: ControllerTransport? = null

    @Volatile
    private var cardReaderSession: UsbAimeReaderSession? = null

    @Volatile
    private var magekiTransport: MagekiTransport? = null

    @Volatile
    private var prevIo4State: RainbowIo4State? = null

    @Volatile
    private var lastSentLever: Short? = null

    @Volatile
    private var snapshot = BridgeSnapshot()

    @Volatile
    private var lastTelemetryEmitMs = 0L

    private val ledLock = ReentrantLock()
    private val ledCondition = ledLock.newCondition()

    @Volatile
    private var latestLedChannels: ByteArray? = null

    private var reconnectThread: Thread? = null
    private var ledThread: Thread? = null

    fun currentSnapshot(): BridgeSnapshot = snapshot

    fun start() {
        if (!running.compareAndSet(false, true)) return
        updateSnapshot { it.copy(running = true, lastError = null) }

        val mageki = MagekiTransport(
            options.mageki,
            object : MagekiTransport.Listener {
                override fun onConnectedChanged(connected: Boolean) {
                    if (connected) {
                        prevIo4State = null
                        lastSentLever = null
                        synchronized(scanLock) {
                            coinController.reset()
                            activeScanFrameOverride = null
                            lastFallbackPressed = false
                            pendingWakeupDeadlineMs = 0L
                        }
                    }
                    updateSnapshot { it.copy(magekiConnected = connected) }
                }

                override fun onGameFrame(frame: MagekiProtocol.GameFrame) {
                    if (frame is MagekiProtocol.GameFrame.SetLed) {
                        val total = ledCount.incrementAndGet()
                        updateSnapshot {
                            it.copy(
                                lastLedChannels = frame.channels.copyOf(),
                                ledPackets = total,
                            )
                        }
                        if (options.ledEnabled) {
                            enqueueLedChannels(frame.channels.copyOf())
                        }
                    }
                }

                override fun onError(message: String) {
                    updateSnapshot { it.copy(lastError = message) }
                }
            },
        )
        magekiTransport = mageki
        mageki.start()

        reconnectThread = Thread({
            while (running.get()) {
                if (usbTransport == null) {
                    tryOpenUsb()
                }
                if (options.controllerType == ControllerType.RAINBOW &&
                    options.cardReaderEnabled &&
                    cardReaderSession == null
                ) {
                    tryOpenCardReader()
                }
                try {
                    Thread.sleep(1000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "Rainbow-UsbSupervisor").apply { start() }

        ledThread = Thread({
            runLedWriterLoop()
        }, "Rainbow-LedWriter").apply { start() }
    }

    fun onDeviceAttachedOrPermitted(device: UsbDevice? = null) {
        if (!running.get()) return
        val tryController = device == null || when (options.controllerType) {
            ControllerType.RAINBOW ->
                device.vendorId == RainbowIo4Protocol.VID && device.productId == RainbowIo4Protocol.PID

            ControllerType.ONTROLLER ->
                device.vendorId == OntrollerProtocol.VID && device.productId == OntrollerProtocol.PID_WINUSB
        }
        val tryReader = options.controllerType == ControllerType.RAINBOW &&
            options.cardReaderEnabled &&
            (device == null || UsbSerialTransport.isCandidateSerialDevice(device))
        if (tryController) tryOpenUsb()
        if (tryReader) tryOpenCardReader()
    }

    fun onDeviceDetached(device: UsbDevice) {
        if (usbTransport?.device?.deviceName == device.deviceName) {
            closeUsb("USB device detached")
        }
        if (cardReaderSession?.device?.deviceName == device.deviceName) {
            closeCardReader("讀卡機已拔除")
        }
    }

    @Synchronized
    private fun tryOpenUsb() {
        if (!running.get() || usbTransport != null) return
        val devices = when (options.controllerType) {
            ControllerType.RAINBOW -> UsbIo4Transport.findRainbowDevices(usbManager)
            ControllerType.ONTROLLER -> UsbOntrollerTransport.findOntrollerWinUsbDevices(usbManager)
        }
        val dev = devices.firstOrNull { usbManager.hasPermission(it) }
        if (dev == null) {
            val msg = if (devices.isEmpty()) {
                when (options.controllerType) {
                    ControllerType.RAINBOW -> "Waiting for Rainbow IO4 (0CA3:0021)"
                    ControllerType.ONTROLLER -> "Waiting for ONTROLLER WinUSB (0E8F:1216)"
                }
            } else {
                "Waiting for USB permission"
            }
            updateSnapshot { it.copy(usbConnected = false, deviceName = "", lastError = msg) }
            return
        }

        try {
            val transport: ControllerTransport = when (options.controllerType) {
                ControllerType.RAINBOW -> UsbIo4Transport.open(usbManager, dev)
                ControllerType.ONTROLLER -> UsbOntrollerTransport.open(usbManager, dev)
            }
            usbTransport = transport
            prevIo4State = null
            lastSentLever = null
            transport.start(object : ControllerTransport.Listener {
                override fun onInputState(state: RainbowIo4State) {
                    val total = inputCount.incrementAndGet()
                    val diff = MagekiProtocol.diffWithHysteresis(
                        prevIo4State,
                        state,
                        lastSentLever,
                        invertLever = options.invertLever,
                        suppressService = true,
                        leverDeadband = options.leverDeadband,
                    )
                    prevIo4State = state
                    lastSentLever = diff.lastSentLever
                    if (diff.frames.isNotEmpty()) {
                        magekiTransport?.sendFrames(diff.frames)
                    }
                    handleCardButtonState(state.opButtons)
                    val now = System.currentTimeMillis()
                    if (now - lastTelemetryEmitMs >= 50L) {
                        lastTelemetryEmitMs = now
                        updateSnapshot {
                            it.copy(
                                lastState = state,
                                inputPackets = total,
                                lastError = null,
                            )
                        }
                    }
                }

                override fun onDisconnected(reason: String) {
                    closeUsb(reason)
                }
            })
            val label = dev.productName?.takeIf { it.isNotBlank() } ?: dev.deviceName
            updateSnapshot {
                it.copy(usbConnected = true, deviceName = label, lastError = null)
            }
        } catch (t: Throwable) {
            updateSnapshot {
                it.copy(usbConnected = false, lastError = t.message ?: t.javaClass.simpleName)
            }
        }
    }

    @Synchronized
    private fun closeUsb(reason: String) {
        usbTransport?.let {
            try {
                it.close()
            } catch (_: Throwable) {
            }
        }
        usbTransport = null
        prevIo4State = null
        updateSnapshot { it.copy(usbConnected = false, deviceName = "", lastError = reason) }
    }

    fun readRainbowConfig(): RainbowManagerProtocol.RainbowManagerConfig? {
        val transport = usbTransport as? UsbIo4Transport ?: return null
        val raw = transport.readFeatureReport()
        return RainbowManagerProtocol.parseFeatureReport(raw)
    }

    fun writeRainbowConfig(config: RainbowManagerProtocol.RainbowManagerConfig): Boolean {
        val transport = usbTransport as? UsbIo4Transport ?: return false
        transport.writeFeatureReport(RainbowManagerProtocol.encodeFeaturePacket(config))
        return true
    }

    fun <T> withOntrollerOptionsClient(block: (OntrollerOptionsClient) -> T): T? {
        val transport = usbTransport as? UsbOntrollerTransport ?: return null
        return transport.withOptionsClient(block)
    }

    fun triggerManualAimeScan(durationMs: Long = 1000L, overrideCode: String? = null): Boolean {
        if (!running.get()) return false
        val parsed = overrideCode?.let { MagekiProtocol.parseAimeAccessCode(it) }
        val bcd = if (parsed != null) {
            val normalized = overrideCode.filter { ch -> ch in '0'..'9' }
            synchronized(scanLock) {
                aimeBcd = parsed
                coinController.longPressScanEnabled = options.cardButtonMode != CardButtonMode.OFF
            }
            updateSnapshot { it.copy(activeAimeCode = normalized) }
            parsed
        } else {
            synchronized(scanLock) { aimeBcd }
        } ?: return false
        triggerExternalScanFrame(MagekiProtocol.encodeScanAimeBcd(bcd), durationMs)
        return true
    }

    private fun triggerExternalScanFrame(frame: ByteArray, durationMs: Long) {
        var sendResetFirst = false
        var frameToResend: ByteArray? = null
        val out = synchronized(scanLock) {
            val wasActive = coinController.isScanActive()
            activeScanFrameOverride = frame
            val result = coinController.triggerManualScan(System.currentTimeMillis(), durationMs)
            if (wasActive && !result.scanChanged && result.scanActive) {
                sendResetFirst = true
                frameToResend = frame
            }
            result
        }
        if (sendResetFirst) {
            magekiTransport?.sendFrame(MagekiProtocol.encodeScanIdle())
        }
        applyCoinOutput(out)
        frameToResend?.let { magekiTransport?.sendFrame(it) }
    }

    private fun tryOpenCardReader() {
        synchronized(cardReaderLock) {
            if (!running.get() ||
                cardReaderSession != null ||
                options.controllerType != ControllerType.RAINBOW ||
                !options.cardReaderEnabled
            ) {
                return
            }
            val candidates = UsbSerialTransport.findCandidateSerialDevices(usbManager)
            if (candidates.isEmpty()) {
                updateSnapshot { it.copy(cardReaderConnected = false, cardReaderStatus = "未偵測到讀卡機序列埠") }
                return
            }
            val dev = candidates.firstOrNull { usbManager.hasPermission(it) }
            if (dev == null) {
                updateSnapshot { it.copy(cardReaderConnected = false, cardReaderStatus = "等待讀卡機 USB 權限") }
                return
            }
            try {
                val serial = UsbSerialTransport.open(usbManager, dev, initialBaudRate = 115200)
                lateinit var session: UsbAimeReaderSession
                session = UsbAimeReaderSession(
                    serial,
                    object : UsbAimeReaderSession.Listener {
                        override fun onConnected(info: String) {
                            updateSnapshot {
                                it.copy(cardReaderConnected = true, cardReaderStatus = info)
                            }
                        }

                        override fun onAimeCardScanned(accessCode20: String, bcd10: ByteArray) {
                            synchronized(scanLock) {
                                aimeBcd = bcd10
                                coinController.longPressScanEnabled = options.cardButtonMode != CardButtonMode.OFF
                            }
                            updateSnapshot {
                                it.copy(
                                    activeAimeCode = accessCode20,
                                    cardReaderStatus = "已讀取 Aime 卡並刷卡: $accessCode20",
                                )
                            }
                            triggerExternalScanFrame(MagekiProtocol.encodeScanAimeBcd(bcd10), 1200L)
                        }

                        override fun onFeliCaCardScanned(idm: ByteArray, pmm: ByteArray, systemCode: ByteArray) {
                            updateSnapshot {
                                it.copy(
                                    cardReaderStatus = "已讀取 FeliCa 並刷卡: ${AimeReaderProtocol.formatHex(idm)}",
                                )
                            }
                            triggerExternalScanFrame(MagekiProtocol.encodeScanFeliCa(idm, pmm, systemCode), 1200L)
                        }

                        override fun onStatusMessage(message: String) {
                            updateSnapshot { it.copy(cardReaderStatus = message) }
                        }

                        override fun onDisconnected(reason: String) {
                            synchronized(cardReaderLock) {
                                if (cardReaderSession === session) {
                                    cardReaderSession = null
                                    try {
                                        session.close()
                                    } catch (_: Throwable) {
                                    }
                                    updateSnapshot {
                                        it.copy(cardReaderConnected = false, cardReaderStatus = reason)
                                    }
                                }
                            }
                        }
                    },
                )
                cardReaderSession = session
                updateSnapshot { it.copy(cardReaderStatus = "讀卡機交握中...") }
                session.start()
            } catch (t: Throwable) {
                updateSnapshot {
                    it.copy(cardReaderConnected = false, cardReaderStatus = t.message ?: t.javaClass.simpleName)
                }
            }
        }
    }

    private fun closeCardReader(reason: String) {
        val active = synchronized(cardReaderLock) {
            cardReaderSession.also { cardReaderSession = null }
        }
        active?.let {
            try {
                it.close()
            } catch (_: Throwable) {
            }
        }
        updateSnapshot {
            it.copy(
                cardReaderConnected = false,
                cardReaderStatus = if (reason.isNotEmpty()) reason else it.cardReaderStatus,
            )
        }
    }

    private fun handleCardButtonState(opButtons: Int) {
        val resolved = CoinButtonController.resolveButtons(
            options.controllerType,
            options.cardButtonMode,
            opButtons,
        )
        val out = synchronized(scanLock) {
            coinController.update(
                System.currentTimeMillis(),
                physicalService = resolved.directServiceDown,
                coinDown = resolved.scanButtonDown,
            )
        }
        applyCoinOutput(out)

        if (!coinController.longPressScanEnabled && options.cardButtonMode != CardButtonMode.OFF) {
            val fallbackDown = resolved.scanButtonDown
            if (fallbackDown != lastFallbackPressed) {
                lastFallbackPressed = fallbackDown
                options.onCardButtonFallback?.invoke(fallbackDown)
            }
        }
    }

    private fun applyCoinOutput(out: CoinButtonController.Output) {
        if (out.serviceChanged) {
            magekiTransport?.sendFrame(MagekiProtocol.encodeService(out.serviceActive))
        }
        if (out.scanChanged) {
            val frame = if (out.scanActive) {
                synchronized(scanLock) {
                    activeScanFrameOverride ?: aimeBcd?.let { MagekiProtocol.encodeScanAimeBcd(it) }
                }
            } else {
                synchronized(scanLock) { activeScanFrameOverride = null }
                MagekiProtocol.encodeScanIdle()
            }
            if (frame != null) {
                magekiTransport?.sendFrame(frame)
            }
        }
        val delayMs = out.scheduleWakeupAfterMs ?: return
        val desiredDeadline = System.currentTimeMillis() + delayMs
        val shouldSpawn = synchronized(scanLock) {
            if (pendingWakeupDeadlineMs == 0L || desiredDeadline < pendingWakeupDeadlineMs) {
                pendingWakeupDeadlineMs = desiredDeadline
                true
            } else {
                false
            }
        }
        if (shouldSpawn) {
            Thread({ runCoinWakeup(delayMs) }, "Rainbow-CoinWakeup").start()
        }
    }

    private fun runCoinWakeup(delayMs: Long) {
        try {
            Thread.sleep(delayMs)
        } catch (_: InterruptedException) {
            return
        }
        if (!running.get()) return
        val out = synchronized(scanLock) {
            pendingWakeupDeadlineMs = 0L
            coinController.tick(System.currentTimeMillis())
        }
        applyCoinOutput(out)
    }

    private fun updateSnapshot(transform: (BridgeSnapshot) -> BridgeSnapshot) {
        val next = synchronized(stateLock) {
            transform(snapshot).also { snapshot = it }
        }
        onSnapshot(next)
    }

    private fun enqueueLedChannels(channels: ByteArray) {
        ledLock.withLock {
            latestLedChannels = channels
            ledCondition.signalAll()
        }
    }

    private fun runLedWriterLoop() {
        while (running.get()) {
            val payload: ByteArray? = ledLock.withLock {
                while (running.get() && latestLedChannels == null) {
                    try {
                        ledCondition.await(250L, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
                latestLedChannels.also { latestLedChannels = null }
            }
            if (payload != null) {
                usbTransport?.writeLedChannels(payload)
            }
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        ledLock.withLock {
            latestLedChannels = null
            ledCondition.signalAll()
        }
        reconnectThread?.interrupt()
        ledThread?.interrupt()
        closeUsb("Stopped")
        closeCardReader("")
        magekiTransport?.close()
        magekiTransport = null
        updateSnapshot { it.copy(running = false, magekiConnected = false) }
    }
}
