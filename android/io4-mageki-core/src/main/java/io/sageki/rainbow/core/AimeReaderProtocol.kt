package io.sageki.rainbow.core

/**
 * SEGA 837-15396 / TN32MSEC003S / Arduino-Aime-Reader serial protocol codec.
 *
 * Pure JVM Kotlin (no Android dependencies) so framing, checksum, byte escaping,
 * and MIFARE/FeliCa card payload parsing can run in unit tests.
 */
object AimeReaderProtocol {
    const val SYNC = 0xE0
    const val ESCAPE = 0xD0

    const val CMD_GET_FW_VERSION = 0x30
    const val CMD_GET_HW_VERSION = 0x32
    const val CMD_START_POLLING = 0x40
    const val CMD_STOP_POLLING = 0x41
    const val CMD_CARD_DETECT = 0x42
    const val CMD_CARD_SELECT = 0x43
    const val CMD_CARD_HALT = 0x44
    const val CMD_MIFARE_KEY_SET_A = 0x50
    const val CMD_MIFARE_AUTHORIZE_A = 0x51
    const val CMD_MIFARE_READ = 0x52
    const val CMD_MIFARE_KEY_SET_B = 0x54
    const val CMD_MIFARE_AUTHORIZE_B = 0x55
    const val CMD_TO_NORMAL_MODE = 0x62
    const val CMD_FELICA_THROUGH = 0x71
    const val CMD_EXT_BOARD_LED_RGB = 0x81

    const val STATUS_OK = 0x00
    const val CARD_TYPE_MIFARE = 0x10
    const val CARD_TYPE_FELICA = 0x20

    val KEY_AIME = byteArrayOf(0x57, 0x43, 0x43, 0x46, 0x76, 0x32) // "WCCFv2"
    val KEY_BANA = byteArrayOf(0x60, 0x90.toByte(), 0xD0.toByte(), 0x06, 0x32, 0xF5.toByte())
    val KEY_DEFAULT = byteArrayOf(
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
    )

    data class ResponseFrame(
        val addr: Int,
        val seq: Int,
        val cmd: Int,
        val status: Int,
        val payload: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ResponseFrame) return false
            return addr == other.addr &&
                seq == other.seq &&
                cmd == other.cmd &&
                status == other.status &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = addr
            result = 31 * result + seq
            result = 31 * result + cmd
            result = 31 * result + status
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    sealed interface DetectedCard {
        data class Mifare(val uid: ByteArray) : DetectedCard {
            override fun equals(other: Any?): Boolean =
                this === other || (other is Mifare && uid.contentEquals(other.uid))

            override fun hashCode(): Int = uid.contentHashCode()
        }

        data class FeliCa(val idm: ByteArray, val pmm: ByteArray) : DetectedCard {
            override fun equals(other: Any?): Boolean =
                this === other || (other is FeliCa && idm.contentEquals(other.idm) && pmm.contentEquals(other.pmm))

            override fun hashCode(): Int = 31 * idm.contentHashCode() + pmm.contentHashCode()
        }
    }

    fun encodeRequest(
        seq: Int,
        cmd: Int,
        payload: ByteArray = ByteArray(0),
        addr: Int = 0,
    ): ByteArray {
        require(payload.size <= 122) { "Payload too large: ${payload.size}" }
        val frameLen = 5 + payload.size
        val logical = ByteArray(frameLen + 1)
        logical[0] = frameLen.toByte()
        logical[1] = (addr and 0xFF).toByte()
        logical[2] = (seq and 0xFF).toByte()
        logical[3] = (cmd and 0xFF).toByte()
        logical[4] = (payload.size and 0xFF).toByte()
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, logical, 5, payload.size)
        }
        var sum = 0
        for (i in 0 until frameLen) {
            sum = (sum + (logical[i].toInt() and 0xFF)) and 0xFF
        }
        logical[frameLen] = sum.toByte()

        val wire = ArrayList<Byte>(logical.size + 4)
        wire.add(SYNC.toByte())
        for (raw in logical) {
            val v = raw.toInt() and 0xFF
            if (v == SYNC || v == ESCAPE) {
                wire.add(ESCAPE.toByte())
                wire.add(((v - 1) and 0xFF).toByte())
            } else {
                wire.add(v.toByte())
            }
        }
        return wire.toByteArray()
    }

    class FrameDecoder {
        private val buf = ByteArray(128)
        private var inFrame = false
        private var haveLength = false
        private var escape = false
        private var frameLen = 0
        private var pos = 0
        private var checksum = 0

        fun reset() {
            inFrame = false
            haveLength = false
            escape = false
            frameLen = 0
            pos = 0
            checksum = 0
        }

        fun feed(bytes: ByteArray, length: Int = bytes.size): List<ResponseFrame> {
            val out = ArrayList<ResponseFrame>()
            val limit = minOf(length, bytes.size)
            for (i in 0 until limit) {
                feedByte(bytes[i].toInt() and 0xFF)?.let { out.add(it) }
            }
            return out
        }

        fun feedByte(rawByte: Int): ResponseFrame? {
            val b0 = rawByte and 0xFF
            if (b0 == SYNC) {
                inFrame = true
                haveLength = false
                escape = false
                frameLen = 0
                pos = 0
                checksum = 0
                return null
            }
            if (!inFrame) return null

            if (b0 == ESCAPE) {
                escape = true
                return null
            }
            val b = if (escape) {
                escape = false
                (b0 + 1) and 0xFF
            } else {
                b0
            }

            if (!haveLength) {
                if (b !in 6..127) {
                    reset()
                    return null
                }
                frameLen = b
                buf[0] = b.toByte()
                checksum = b
                pos = 0
                haveLength = true
                return null
            }

            pos++
            if (pos >= buf.size) {
                reset()
                return null
            }
            if (pos == frameLen) {
                val expectedSum = checksum and 0xFF
                val expectedPayloadLen = frameLen - 6
                val payloadLen = buf[5].toInt() and 0xFF
                val frame = if (expectedSum == b && payloadLen == expectedPayloadLen) {
                    ResponseFrame(
                        addr = buf[1].toInt() and 0xFF,
                        seq = buf[2].toInt() and 0xFF,
                        cmd = buf[3].toInt() and 0xFF,
                        status = buf[4].toInt() and 0xFF,
                        payload = buf.copyOfRange(6, 6 + payloadLen),
                    )
                } else {
                    null
                }
                reset()
                return frame
            }

            buf[pos] = b.toByte()
            checksum = (checksum + b) and 0xFF
            return null
        }
    }

    fun parseCardDetect(payload: ByteArray): DetectedCard? {
        if (payload.isEmpty()) return null
        val count = payload[0].toInt() and 0xFF
        if (count == 0 || payload.size < 3) return null
        val type = payload[1].toInt() and 0xFF
        val idLen = payload[2].toInt() and 0xFF
        if (payload.size < 3 + idLen) return null
        return when (type) {
            CARD_TYPE_MIFARE -> {
                if (idLen < 4) null else DetectedCard.Mifare(payload.copyOfRange(3, 3 + idLen))
            }
            CARD_TYPE_FELICA -> {
                if (idLen < 16 || payload.size < 19) null
                else DetectedCard.FeliCa(payload.copyOfRange(3, 11), payload.copyOfRange(11, 19))
            }
            else -> null
        }
    }

    fun bcdToAccessCodeString(bcd10: ByteArray): String? {
        if (bcd10.size != 10) return null
        val sb = StringBuilder(20)
        var nonZero = false
        for (raw in bcd10) {
            val v = raw.toInt() and 0xFF
            val hi = (v ushr 4) and 0xF
            val lo = v and 0xF
            if (hi > 9 || lo > 9) return null
            if (hi != 0 || lo != 0) nonZero = true
            sb.append(('0'.code + hi).toChar())
            sb.append(('0'.code + lo).toChar())
        }
        return if (nonZero) sb.toString() else null
    }

    fun extractAimeAccessCodeFromBlock2(block16: ByteArray): Pair<String, ByteArray>? {
        if (block16.size < 16) return null
        val bcd = block16.copyOfRange(6, 16)
        val code = bcdToAccessCodeString(bcd) ?: return null
        return code to bcd
    }

    fun buildMifareUidBlockPayload(uid: ByteArray, blockNo: Int): ByteArray {
        require(uid.size >= 4) { "MIFARE UID must be at least 4 bytes" }
        return byteArrayOf(uid[0], uid[1], uid[2], uid[3], (blockNo and 0xFF).toByte())
    }

    fun formatHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
}
