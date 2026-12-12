package io.sageki.rainbow.core

import android.hardware.usb.UsbDevice
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Polling session for Rainbow's built-in PN532 USB-Serial Aime reader (`0xE0` SEGA protocol).
 * Reads MIFARE Classic (Aime/Bana) Block 2 access codes or FeliCa IDm/PMm, reports card taps
 * upstream, and drives reader LED feedback cleanly on a dedicated daemon thread.
 */
class UsbAimeReaderSession(
    private val serial: UsbSerialTransport,
    private val listener: Listener,
) : Closeable {

    interface Listener {
        fun onConnected(info: String)
        fun onAimeCardScanned(accessCode20: String, bcd10: ByteArray)
        fun onFeliCaCardScanned(idm: ByteArray, pmm: ByteArray, systemCode: ByteArray)
        fun onStatusMessage(message: String)
        fun onDisconnected(reason: String)
    }

    private data class MifareAuthAttempt(
        val keyCmd: Int,
        val authCmd: Int,
        val key: ByteArray,
    )

    private val authStrategies = arrayOf(
        MifareAuthAttempt(AimeReaderProtocol.CMD_MIFARE_KEY_SET_B, AimeReaderProtocol.CMD_MIFARE_AUTHORIZE_B, AimeReaderProtocol.KEY_AIME),
        MifareAuthAttempt(AimeReaderProtocol.CMD_MIFARE_KEY_SET_A, AimeReaderProtocol.CMD_MIFARE_AUTHORIZE_A, AimeReaderProtocol.KEY_AIME),
        MifareAuthAttempt(AimeReaderProtocol.CMD_MIFARE_KEY_SET_A, AimeReaderProtocol.CMD_MIFARE_AUTHORIZE_A, AimeReaderProtocol.KEY_BANA),
        MifareAuthAttempt(AimeReaderProtocol.CMD_MIFARE_KEY_SET_B, AimeReaderProtocol.CMD_MIFARE_AUTHORIZE_B, AimeReaderProtocol.KEY_BANA),
        MifareAuthAttempt(AimeReaderProtocol.CMD_MIFARE_KEY_SET_A, AimeReaderProtocol.CMD_MIFARE_AUTHORIZE_A, AimeReaderProtocol.KEY_DEFAULT),
    )

    private val open = AtomicBoolean(true)
    private val decoder = AimeReaderProtocol.FrameDecoder()
    private val readScratch = ByteArray(128)
    private var seq = 1
    private var activeCardKey: String? = null
    private var noCardStreak = 0
    private var ledRestoreAtMs = 0L
    private var workerThread: Thread? = null

    val device: UsbDevice
        get() = serial.device

    fun start() {
        if (workerThread != null) return
        val thread = Thread({ runSession() }, "Rainbow-AimeReader").apply {
            isDaemon = true
        }
        workerThread = thread
        thread.start()
    }

    private fun nextSeq(): Int {
        val current = seq and 0xFF
        seq = (current + 1) and 0xFF
        return current
    }

    private fun runSession() {
        try {
            Thread.sleep(80L)
            val info = performHandshake()
            if (info == null) {
                if (open.get()) {
                    listener.onDisconnected("讀卡機交握逾時（115200 / 38400 無回應）")
                }
                return
            }

            requestResponse(AimeReaderProtocol.CMD_START_POLLING, timeoutMs = 400L)
            sendLedRgbFireAndForget(0x00, 0x30, 0x60)
            listener.onConnected(info)

            var ioFailures = 0
            while (open.get()) {
                val now = System.currentTimeMillis()
                if (ledRestoreAtMs != 0L && now >= ledRestoreAtMs) {
                    ledRestoreAtMs = 0L
                    sendLedRgbFireAndForget(0x00, 0x30, 0x60)
                }

                val detect = requestResponse(AimeReaderProtocol.CMD_CARD_DETECT, timeoutMs = 500L)
                if (!open.get()) break
                if (detect == null) {
                    ioFailures++
                    if (ioFailures >= 5) {
                        listener.onDisconnected("讀卡機連續無回應")
                        break
                    }
                    Thread.sleep(80L)
                    continue
                }
                ioFailures = 0

                val card = if (detect.status == AimeReaderProtocol.STATUS_OK) {
                    AimeReaderProtocol.parseCardDetect(detect.payload)
                } else {
                    null
                }

                when (card) {
                    null -> {
                        noCardStreak++
                        if (noCardStreak >= 2) {
                            activeCardKey = null
                        }
                    }

                    is AimeReaderProtocol.DetectedCard.Mifare -> {
                        noCardStreak = 0
                        val key = "M:${AimeReaderProtocol.formatHex(card.uid)}"
                        if (key != activeCardKey) {
                            activeCardKey = key
                            val parsed = readAimeFromMifare(card.uid)
                            if (parsed != null) {
                                sendLedRgbFireAndForget(0x00, 0xFF, 0x00)
                                ledRestoreAtMs = System.currentTimeMillis() + 300L
                                listener.onAimeCardScanned(parsed.first, parsed.second)
                            } else {
                                listener.onStatusMessage(
                                    "非 Aime 格式 MIFARE 卡 (UID=${AimeReaderProtocol.formatHex(card.uid)})",
                                )
                            }
                        }
                    }

                    is AimeReaderProtocol.DetectedCard.FeliCa -> {
                        noCardStreak = 0
                        val key = "F:${AimeReaderProtocol.formatHex(card.idm)}"
                        if (key != activeCardKey) {
                            activeCardKey = key
                            sendLedRgbFireAndForget(0x00, 0xFF, 0x00)
                            ledRestoreAtMs = System.currentTimeMillis() + 300L
                            listener.onFeliCaCardScanned(card.idm, card.pmm, byteArrayOf(0x00, 0x03))
                        }
                    }
                }

                Thread.sleep(150L)
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            if (open.get()) {
                listener.onDisconnected(t.message ?: t.javaClass.simpleName)
            }
        }
    }

    private fun performHandshake(): String? {
        for (baud in intArrayOf(115200, 38400)) {
            if (!open.get()) return null
            serial.setBaudRate(baud)
            serial.purgeInput()
            decoder.reset()

            var fwResp: AimeReaderProtocol.ResponseFrame? = null
            for (attempt in 0 until 2) {
                fwResp = requestResponse(AimeReaderProtocol.CMD_GET_FW_VERSION, timeoutMs = 400L)
                if (fwResp != null) break
                Thread.sleep(50L)
            }
            if (fwResp == null) continue

            val hwResp = requestResponse(AimeReaderProtocol.CMD_GET_HW_VERSION, timeoutMs = 350L)
            val hwLabel = hwResp?.payload?.let { formatVersionPayload(it) }.orEmpty()
            val fwLabel = formatVersionPayload(fwResp.payload)
            return buildString {
                if (hwLabel.isNotBlank()) append(hwLabel) else append("Aime Reader")
                if (fwLabel.isNotBlank()) append(" (FW ").append(fwLabel).append(')')
                append(" @ ").append(baud)
            }
        }
        return null
    }

    private fun readAimeFromMifare(initialUid: ByteArray): Pair<String, ByteArray>? {
        var uid4 = initialUid.copyOfRange(0, 4)
        for ((idx, attempt) in authStrategies.withIndex()) {
            if (!open.get()) return null
            if (idx > 0) {
                // Re-detect after a failed MIFARE Classic auth so the tag exits HALT state.
                val redetect = requestResponse(AimeReaderProtocol.CMD_CARD_DETECT, timeoutMs = 400L) ?: return null
                val card = AimeReaderProtocol.parseCardDetect(redetect.payload) as? AimeReaderProtocol.DetectedCard.Mifare
                    ?: return null
                uid4 = card.uid.copyOfRange(0, 4)
            }

            val select = requestResponse(AimeReaderProtocol.CMD_CARD_SELECT, uid4, timeoutMs = 400L)
            if (select == null || select.status != AimeReaderProtocol.STATUS_OK) continue

            val keySet = requestResponse(attempt.keyCmd, attempt.key, timeoutMs = 400L)
            if (keySet == null || keySet.status != AimeReaderProtocol.STATUS_OK) continue

            val authPayload = AimeReaderProtocol.buildMifareUidBlockPayload(uid4, MIFARE_ACCESS_CODE_BLOCK)
            val auth = requestResponse(attempt.authCmd, authPayload, timeoutMs = 400L)
            if (auth == null || auth.status != AimeReaderProtocol.STATUS_OK) continue

            val readResp = requestResponse(
                AimeReaderProtocol.CMD_MIFARE_READ,
                AimeReaderProtocol.buildMifareUidBlockPayload(uid4, MIFARE_ACCESS_CODE_BLOCK),
                timeoutMs = 500L,
            )
            if (readResp != null && readResp.status == AimeReaderProtocol.STATUS_OK) {
                val extracted = AimeReaderProtocol.extractAimeAccessCodeFromBlock2(readResp.payload)
                if (extracted != null) return extracted
            }
        }
        return null
    }

    private fun requestResponse(
        cmd: Int,
        payload: ByteArray = ByteArray(0),
        timeoutMs: Long = 500L,
    ): AimeReaderProtocol.ResponseFrame? {
        if (!open.get()) return null
        val txSeq = nextSeq()
        val packet = AimeReaderProtocol.encodeRequest(txSeq, cmd, payload)
        val written = serial.write(packet, timeoutMs.toInt().coerceAtLeast(100))
        if (written <= 0) return null

        val deadline = System.currentTimeMillis() + timeoutMs
        while (open.get() && System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).toInt().coerceIn(20, 150)
            val n = serial.read(readScratch, remaining)
            if (n > 0) {
                val frames = decoder.feed(readScratch, n)
                for (frame in frames) {
                    if (frame.cmd == cmd) {
                        return frame
                    }
                }
            }
        }
        return null
    }

    private fun sendLedRgbFireAndForget(r: Int, g: Int, b: Int) {
        if (!open.get()) return
        val pkt = AimeReaderProtocol.encodeRequest(
            seq = nextSeq(),
            cmd = AimeReaderProtocol.CMD_EXT_BOARD_LED_RGB,
            payload = byteArrayOf(r.toByte(), g.toByte(), b.toByte()),
        )
        runCatching { serial.write(pkt, 150) }
    }

    private fun formatVersionPayload(payload: ByteArray): String {
        if (payload.isEmpty()) return ""
        val printable = payload.count { (it.toInt() and 0xFF) in 0x20..0x7E }
        return if (printable * 2 >= payload.size) {
            payload.map {
                val v = it.toInt() and 0xFF
                if (v in 0x20..0x7E) v.toChar() else ' '
            }.joinToString("").trim()
        } else {
            AimeReaderProtocol.formatHex(payload)
        }
    }

    override fun close() {
        if (!open.compareAndSet(true, false)) return
        runCatching {
            val stopPkt = AimeReaderProtocol.encodeRequest(nextSeq(), AimeReaderProtocol.CMD_STOP_POLLING)
            serial.write(stopPkt, 100)
        }
        workerThread?.interrupt()
        serial.close()
    }

    companion object {
        private const val MIFARE_ACCESS_CODE_BLOCK = 2
    }
}
