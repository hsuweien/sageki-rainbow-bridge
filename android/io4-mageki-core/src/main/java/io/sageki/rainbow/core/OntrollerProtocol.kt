package io.sageki.rainbow.core

/**
 * DJDAO / Gamo2 ONTROLLER WinUSB protocol codec.
 *
 * Verified against `ontroller-io_winusb.dll` and live hardware (`VID 0x0E8F / PID 0x1216`, `MI_00`):
 * - Interrupt IN EP `0x84`: 7-byte packet `'D','D','T'`, buttons in bytes 3..4, Big-Endian uint16 lever in 5..6.
 * - Bulk OUT EP `0x03`: 33-byte packet `'D','L',0x01`, 18-byte button RGB at offsets 3..20, 12-byte side/wall RGB at 21..32.
 * - Default operator mapping: `FN1 -> OP_TEST`, `FN2 -> OP_COIN` (short press = Service/coin credit, long press >= 0.5s = Aime scan).
 */
object OntrollerProtocol {
    const val VID = 0x0E8F
    const val PID_WINUSB = 0x1216
    const val PID_BOOT = 0x1217

    const val INPUT_EP_ADDR = 0x84
    const val OUTPUT_EP_ADDR = 0x03
    const val INPUT_PACKET_SIZE = 7
    const val OUTPUT_PACKET_SIZE = 33

    // Factory Side LED magenta preset (H=326°, S=1, V=1) and active press highlight
    const val SIDE_IDLE_R = 255
    const val SIDE_IDLE_G = 0
    const val SIDE_IDLE_B = 145
    const val SIDE_PRESS_R = 255
    const val SIDE_PRESS_G = 160
    const val SIDE_PRESS_B = 255

    fun convertRawLever(rawLever: Int): Short =
        ((0x7FFF - (rawLever and 0xFFFF)) and 0xFFFF).toShort()

    fun parseInputReport(
        bytes: ByteArray,
        length: Int = bytes.size,
    ): RainbowIo4State? {
        if (length < INPUT_PACKET_SIZE || length > bytes.size) return null
        if (bytes[0] != 0x44.toByte() || bytes[1] != 0x44.toByte() || bytes[2] != 0x54.toByte()) {
            return null
        }

        val b3 = bytes[3].toInt() and 0xFF
        val b4 = bytes[4].toInt() and 0xFF

        var left = 0
        if ((b3 and 0x20) != 0) left = left or RainbowIo4Protocol.BTN_A
        if ((b3 and 0x10) != 0) left = left or RainbowIo4Protocol.BTN_B
        if ((b3 and 0x08) != 0) left = left or RainbowIo4Protocol.BTN_C
        if ((b4 and 0x80) != 0) left = left or RainbowIo4Protocol.BTN_SIDE
        if ((b4 and 0x20) != 0) left = left or RainbowIo4Protocol.BTN_MENU

        var right = 0
        if ((b3 and 0x04) != 0) right = right or RainbowIo4Protocol.BTN_A
        if ((b3 and 0x02) != 0) right = right or RainbowIo4Protocol.BTN_B
        if ((b3 and 0x01) != 0) right = right or RainbowIo4Protocol.BTN_C
        if ((b4 and 0x40) != 0) right = right or RainbowIo4Protocol.BTN_SIDE
        if ((b4 and 0x10) != 0) right = right or RainbowIo4Protocol.BTN_MENU

        var op = 0
        if ((b4 and 0x08) != 0) op = op or RainbowIo4Protocol.OP_TEST
        if ((b4 and 0x04) != 0) op = op or RainbowIo4Protocol.OP_COIN

        val rawLever = ((bytes[5].toInt() and 0xFF) shl 8) or (bytes[6].toInt() and 0xFF)
        return RainbowIo4State(
            rawLever = rawLever,
            lever = convertRawLever(rawLever),
            opButtons = op,
            leftButtons = left,
            rightButtons = right,
        )
    }

    fun encodeLedReport(
        channels18: ByteArray,
        leftSidePressed: Boolean = false,
        rightSidePressed: Boolean = false,
    ): ByteArray {
        val out = ByteArray(OUTPUT_PACKET_SIZE)
        out[0] = 0x44.toByte() // 'D'
        out[1] = 0x4C.toByte() // 'L'
        out[2] = 0x01
        val count = minOf(RainbowIo4Protocol.LED_CHANNEL_COUNT, channels18.size)
        for (i in 0 until count) {
            val v = channels18[i].toInt() and 0xFF
            // SaGEKI PublishOutput outputs digital 0 or 1; scale 1 -> 0xFF for 8-bit PWM RGB LEDs
            out[3 + i] = when (v) {
                0 -> 0
                1 -> 0xFF.toByte()
                else -> v.toByte()
            }
        }
        writeSideColor(out, 21, leftSidePressed)
        writeSideColor(out, 24, leftSidePressed)
        writeSideColor(out, 27, rightSidePressed)
        writeSideColor(out, 30, rightSidePressed)
        return out
    }

    private fun writeSideColor(out: ByteArray, offset: Int, pressed: Boolean) {
        out[offset] = (if (pressed) SIDE_PRESS_R else SIDE_IDLE_R).toByte()
        out[offset + 1] = (if (pressed) SIDE_PRESS_G else SIDE_IDLE_G).toByte()
        out[offset + 2] = (if (pressed) SIDE_PRESS_B else SIDE_IDLE_B).toByte()
    }
}
