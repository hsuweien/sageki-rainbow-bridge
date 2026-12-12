package io.sageki.rainbow.core

/**
 * Rainbow-ONGEKI-2 (IO4 modded firmware) USB HID report codec.
 * Mirrors tools/rainbow_io4.py verified against rainbow-mu3io.dll.
 */
object RainbowIo4Protocol {
    const val VID = 0x0CA3
    const val PID = 0x0021

    const val INPUT_REPORT_ID = 0x01
    const val INPUT_REPORT_SIZE = 63
    const val MIN_INPUT_REPORT_SIZE = 33

    const val OUTPUT_REPORT_ID = 0x10
    const val IO4_CMD_SET_GENERAL_OUT = 0x04
    const val OUTPUT_REPORT_SIZE = 63
    const val LED_CHANNEL_COUNT = 18

    // Operator buttons (opButtons)
    const val OP_TEST = 0x01
    const val OP_SERVICE = 0x02
    const val OP_COIN = 0x04

    // Game buttons (leftButtons / rightButtons)
    const val BTN_A = 0x01
    const val BTN_B = 0x02
    const val BTN_C = 0x04
    const val BTN_SIDE = 0x08
    const val BTN_MENU = 0x10

    private data class BitSpec(
        val byteIndex: Int,
        val mask: Int,
        val activeLow: Boolean,
        val flag: Int,
    )

    private val opSpecs = arrayOf(
        BitSpec(30, 0x02, activeLow = false, OP_TEST),
        BitSpec(29, 0x40, activeLow = false, OP_SERVICE),
        BitSpec(32, 0x02, activeLow = false, OP_COIN),
    )

    private val leftSpecs = arrayOf(
        BitSpec(29, 0x01, activeLow = false, BTN_A),
        BitSpec(29, 0x20, activeLow = false, BTN_B),
        BitSpec(29, 0x10, activeLow = false, BTN_C),
        BitSpec(32, 0x80, activeLow = true, BTN_SIDE),
        BitSpec(32, 0x40, activeLow = false, BTN_MENU),
    )

    private val rightSpecs = arrayOf(
        BitSpec(29, 0x02, activeLow = false, BTN_A),
        BitSpec(31, 0x01, activeLow = false, BTN_B),
        BitSpec(30, 0x80, activeLow = false, BTN_C),
        BitSpec(30, 0x40, activeLow = true, BTN_SIDE),
        BitSpec(30, 0x20, activeLow = false, BTN_MENU),
    )

    // Exact 18-channel bit layout from rainbow-mu3io.dll (RVA 0x2950..0x2ae0)
    private val ledByteIndices = intArrayOf(
        2, 2, 2, 2, 2, 2, 2, 2,
        3, 3, 3, 3, 3, 3, 3, 3,
        4, 4,
    )

    private val ledBitPositions = intArrayOf(
        7, 4, 6, 3, 5, 2, 1, 0,
        7, 6, 5, 4, 3, 2, 1, 0,
        7, 6,
    )

    fun convertRawLever(rawLever: Int): Short {
        val diff = (0x8000 - (rawLever and 0xFFFF)) and 0xFFFF
        return diff.toShort()
    }

    fun parseInputReport(
        report: ByteArray,
        length: Int = report.size,
        strict: Boolean = true,
    ): RainbowIo4State? {
        if (length < MIN_INPUT_REPORT_SIZE || length > report.size) return null
        if (strict && (report[0].toInt() and 0xFF) != INPUT_REPORT_ID) return null

        val lo = report[1].toInt() and 0xFF
        val hi = report[2].toInt() and 0xFF
        val rawLever = lo or (hi shl 8)

        return RainbowIo4State(
            rawLever = rawLever,
            lever = convertRawLever(rawLever),
            opButtons = decodeFlags(report, opSpecs),
            leftButtons = decodeFlags(report, leftSpecs),
            rightButtons = decodeFlags(report, rightSpecs),
        )
    }

    fun encodeLedReport(channels: ByteArray): ByteArray {
        require(channels.size == LED_CHANNEL_COUNT) {
            "Expected $LED_CHANNEL_COUNT LED channels, got ${channels.size}"
        }
        val out = ByteArray(OUTPUT_REPORT_SIZE)
        out[0] = OUTPUT_REPORT_ID.toByte()
        out[1] = IO4_CMD_SET_GENERAL_OUT.toByte()
        for (i in 0 until LED_CHANNEL_COUNT) {
            if ((channels[i].toInt() and 0xFF) != 0) {
                val byteIdx = ledByteIndices[i]
                val bit = 1 shl ledBitPositions[i]
                out[byteIdx] = (out[byteIdx].toInt() or bit).toByte()
            }
        }
        return out
    }

    private fun decodeFlags(report: ByteArray, specs: Array<BitSpec>): Int {
        var result = 0
        for (spec in specs) {
            val isSet = ((report[spec.byteIndex].toInt() and 0xFF) and spec.mask) != 0
            val pressed = if (spec.activeLow) !isSet else isSet
            if (pressed) result = result or spec.flag
        }
        return result
    }
}

data class RainbowIo4State(
    val rawLever: Int,
    val lever: Short,
    val opButtons: Int,
    val leftButtons: Int,
    val rightButtons: Int,
)
