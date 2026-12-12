package io.sageki.rainbow.core

import kotlin.math.abs

/**
 * Mageki TCP/UDP wire protocol codec compatible with SaGEKI MU3.MagekiControllerService.
 */
object MagekiProtocol {
    const val DEFAULT_PORT = 4354
    const val BUTTON_COUNT = 10
    const val LED_CHANNEL_COUNT = 18
    const val DEFAULT_LEVER_DEADBAND = 96

    const val MSG_BUTTON_STATUS = 1
    const val MSG_MOVE_LEVER = 2
    const val MSG_SCAN = 3
    const val MSG_TEST = 4
    const val MSG_SERVICE = 5
    const val MSG_REQUEST_VALUES = 6
    const val MSG_SET_LED = 20
    const val MSG_SET_LEVER = 21
    const val MSG_HELLO = 255

    const val BTN_L1 = 0
    const val BTN_L2 = 1
    const val BTN_L3 = 2
    const val BTN_LS = 3
    const val BTN_LM = 4
    const val BTN_R1 = 5
    const val BTN_R2 = 6
    const val BTN_R3 = 7
    const val BTN_RS = 8
    const val BTN_RM = 9

    sealed interface GameFrame {
        data class SetLed(val channels: ByteArray) : GameFrame {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is SetLed) return false
                return channels.contentEquals(other.channels)
            }

            override fun hashCode(): Int = channels.contentHashCode()
        }

        data class SetLever(val lever: Short) : GameFrame

        data class Hello(val token: Int) : GameFrame
    }

    data class DecodeResult(val frame: GameFrame, val consumed: Int)

    fun encodeButtonStatus(index: Int, pressed: Boolean): ByteArray {
        require(index in 0 until BUTTON_COUNT) { "Button index out of range: $index" }
        return byteArrayOf(MSG_BUTTON_STATUS.toByte(), index.toByte(), if (pressed) 1 else 0)
    }

    fun encodeMoveLever(lever: Short): ByteArray {
        val v = lever.toInt()
        return byteArrayOf(
            MSG_MOVE_LEVER.toByte(),
            (v and 0xFF).toByte(),
            ((v ushr 8) and 0xFF).toByte(),
        )
    }

    fun encodeScanIdle(): ByteArray = byteArrayOf(MSG_SCAN.toByte(), 0)

    fun parseAimeAccessCode(code: String): ByteArray? {
        val digits = buildString(20) {
            for (ch in code) {
                if (ch in '0'..'9') append(ch)
                else if (ch != ' ' && ch != '-' && ch != '\t' && ch != '\r' && ch != '\n') return null
            }
        }
        if (digits.length != 20) return null
        return ByteArray(10) { i ->
            val hi = digits[i * 2] - '0'
            val lo = digits[i * 2 + 1] - '0'
            ((hi shl 4) or lo).toByte()
        }
    }

    fun encodeScanAimeBcd(bcdAccessCode: ByteArray): ByteArray {
        require(bcdAccessCode.size == 10) { "Aime BCD access code must be 10 bytes" }
        return ByteArray(12).apply {
            this[0] = MSG_SCAN.toByte()
            this[1] = 1
            System.arraycopy(bcdAccessCode, 0, this, 2, 10)
        }
    }

    fun encodeScanFeliCa(
        idm: ByteArray,
        pmm: ByteArray,
        systemCode: ByteArray = byteArrayOf(0x00, 0x03),
    ): ByteArray {
        require(idm.size == 8) { "FeliCa IDm must be 8 bytes" }
        require(pmm.size == 8) { "FeliCa PMm must be 8 bytes" }
        require(systemCode.size == 2) { "FeliCa SystemCode must be 2 bytes" }
        return ByteArray(20).apply {
            this[0] = MSG_SCAN.toByte()
            this[1] = 2
            System.arraycopy(idm, 0, this, 2, 8)
            System.arraycopy(pmm, 0, this, 10, 8)
            System.arraycopy(systemCode, 0, this, 18, 2)
        }
    }

    fun encodeTest(pressed: Boolean): ByteArray =
        byteArrayOf(MSG_TEST.toByte(), if (pressed) 1 else 0)

    fun encodeService(pressed: Boolean): ByteArray =
        byteArrayOf(MSG_SERVICE.toByte(), if (pressed) 1 else 0)

    fun encodeRequestValues(): ByteArray = byteArrayOf(MSG_REQUEST_VALUES.toByte())

    fun encodeHello(token: Int): ByteArray =
        byteArrayOf(MSG_HELLO.toByte(), (token and 0xFF).toByte())

    fun tryDecodeFrame(buf: ByteArray, offset: Int = 0, available: Int = buf.size - offset): DecodeResult? {
        if (available <= 0) return null
        val opcode = buf[offset].toInt() and 0xFF
        return when (opcode) {
            MSG_SET_LED -> {
                val needed = 1 + LED_CHANNEL_COUNT
                if (available < needed) return null
                val channels = buf.copyOfRange(offset + 1, offset + needed)
                DecodeResult(GameFrame.SetLed(channels), needed)
            }

            MSG_SET_LEVER -> {
                if (available < 3) return null
                val lo = buf[offset + 1].toInt() and 0xFF
                val hi = buf[offset + 2].toInt() and 0xFF
                val lever = (lo or (hi shl 8)).toShort()
                DecodeResult(GameFrame.SetLever(lever), 3)
            }

            MSG_HELLO -> {
                if (available < 2) return null
                val token = buf[offset + 1].toInt() and 0xFF
                DecodeResult(GameFrame.Hello(token), 2)
            }

            else -> throw IllegalArgumentException("Unknown Mageki downstream opcode: 0x${opcode.toString(16)}")
        }
    }

    fun toButtonFlags(state: RainbowIo4State): BooleanArray = booleanArrayOf(
        (state.leftButtons and RainbowIo4Protocol.BTN_A) != 0,
        (state.leftButtons and RainbowIo4Protocol.BTN_B) != 0,
        (state.leftButtons and RainbowIo4Protocol.BTN_C) != 0,
        (state.leftButtons and RainbowIo4Protocol.BTN_SIDE) != 0,
        (state.leftButtons and RainbowIo4Protocol.BTN_MENU) != 0,
        (state.rightButtons and RainbowIo4Protocol.BTN_A) != 0,
        (state.rightButtons and RainbowIo4Protocol.BTN_B) != 0,
        (state.rightButtons and RainbowIo4Protocol.BTN_C) != 0,
        (state.rightButtons and RainbowIo4Protocol.BTN_SIDE) != 0,
        (state.rightButtons and RainbowIo4Protocol.BTN_MENU) != 0,
    )

    fun effectiveLever(lever: Short, invertLever: Boolean): Short {
        if (!invertLever) return lever
        val v = lever.toInt()
        return if (v == -32768) 32767.toShort() else (-v).toShort()
    }

    data class DiffResult(val frames: List<ByteArray>, val lastSentLever: Short)

    fun diffWithHysteresis(
        prev: RainbowIo4State?,
        curr: RainbowIo4State,
        lastSentLever: Short?,
        invertLever: Boolean = false,
        suppressService: Boolean = false,
        leverDeadband: Int = DEFAULT_LEVER_DEADBAND,
    ): DiffResult {
        val frames = ArrayList<ByteArray>(13)
        val currBtns = toButtonFlags(curr)
        val prevBtns = prev?.let { toButtonFlags(it) }

        for (i in 0 until BUTTON_COUNT) {
            if (prevBtns == null || currBtns[i] != prevBtns[i]) {
                frames.add(encodeButtonStatus(i, currBtns[i]))
            }
        }

        val currLever = effectiveLever(curr.lever, invertLever)
        val newLastSentLever: Short = if (
            lastSentLever == null ||
            leverDeadband <= 0 ||
            abs(currLever.toInt() - lastSentLever.toInt()) >= leverDeadband
        ) {
            if (lastSentLever == null || currLever != lastSentLever) {
                frames.add(encodeMoveLever(currLever))
            }
            currLever
        } else {
            lastSentLever
        }

        val currTest = (curr.opButtons and RainbowIo4Protocol.OP_TEST) != 0
        val prevTest = prev?.let { (it.opButtons and RainbowIo4Protocol.OP_TEST) != 0 }
        if (prevTest == null || currTest != prevTest) {
            frames.add(encodeTest(currTest))
        }

        if (!suppressService) {
            val currService = (curr.opButtons and RainbowIo4Protocol.OP_SERVICE) != 0
            val prevService = prev?.let { (it.opButtons and RainbowIo4Protocol.OP_SERVICE) != 0 }
            if (prevService == null || currService != prevService) {
                frames.add(encodeService(currService))
            }
        }

        return DiffResult(frames, newLastSentLever)
    }

    fun diffToFrames(
        prev: RainbowIo4State?,
        curr: RainbowIo4State,
        invertLever: Boolean = false,
        suppressService: Boolean = false,
    ): List<ByteArray> {
        val effectiveLast = prev?.let { effectiveLever(it.lever, invertLever) }
        return diffWithHysteresis(
            prev,
            curr,
            effectiveLast,
            invertLever = invertLever,
            suppressService = suppressService,
            leverDeadband = 0,
        ).frames
    }
}
