package io.sageki.rainbow.core

/**
 * Rainbow-ONGEKI-2 Configuration Center protocol (USB HID Feature Report ID 2).
 *
 * Verified byte-for-byte against RainbowManagerJS (app.607b0d03.js):
 * - Feature Report ID 2: 63-byte payload (64 bytes on wire when prefixed with report ID 0x02).
 * - Multi-byte encoder/calibration values use Big-Endian (256 * hi + lo).
 */
object RainbowManagerProtocol {
    const val FEATURE_REPORT_ID = 2
    const val PAYLOAD_SIZE = 63
    const val PACKET_SIZE = 64
    const val COLOR_ZONE_COUNT = 11
    const val MIN_CALIBRATION_SPAN = 400

    const val MODE_KEYBOARD = 0
    const val MODE_IO4 = 1

    const val STRIP_MODE_OFF = 0
    const val STRIP_MODE_RAINBOW = 1
    const val STRIP_MODE_PLAIN = 2

    const val BTN_LED_OFF = 0
    const val BTN_LED_WHEN_PRESSED = 1
    const val BTN_LED_ALWAYS_ON = 2

    val COLOR_ZONE_LABELS = arrayOf(
        "左側燈條 (Left Strip)",
        "右側燈條 (Right Strip)",
        "中央燈條 (Center Strip)",
        "左側按鍵 (Left Side)",
        "右側按鍵 (Right Side)",
        "L1 按鍵",
        "L2 按鍵",
        "L3 按鍵",
        "R1 按鍵",
        "R2 按鍵",
        "R3 按鍵",
    )

    data class RgbColor(val r: Int, val g: Int, val b: Int) {
        val red: Int get() = r.coerceIn(0, 255)
        val green: Int get() = g.coerceIn(0, 255)
        val blue: Int get() = b.coerceIn(0, 255)

        fun toHex(): String = String.format("#%02x%02x%02x", red, green, blue)

        fun toArgbInt(): Int =
            (0xFF shl 24) or (red shl 16) or (green shl 8) or blue

        companion object {
            fun fromHex(hex: String): RgbColor? {
                val s = hex.trim().lowercase()
                val raw = if (s.startsWith("#")) s.substring(1) else s
                return when (raw.length) {
                    3 -> {
                        val r = raw.substring(0, 1).repeat(2).toIntOrNull(16) ?: return null
                        val g = raw.substring(1, 2).repeat(2).toIntOrNull(16) ?: return null
                        val b = raw.substring(2, 3).repeat(2).toIntOrNull(16) ?: return null
                        RgbColor(r, g, b)
                    }

                    6 -> {
                        val r = raw.substring(0, 2).toIntOrNull(16) ?: return null
                        val g = raw.substring(2, 4).toIntOrNull(16) ?: return null
                        val b = raw.substring(4, 6).toIntOrNull(16) ?: return null
                        RgbColor(r, g, b)
                    }

                    else -> null
                }
            }
        }
    }

    data class RainbowManagerConfig(
        val deviceMode: Int = MODE_IO4,
        val liveEncoder: Int = 0,
        val leftValue: Int = 0,
        val rightValue: Int = 0,
        val sideLedLeftMode: Int = STRIP_MODE_OFF,
        val sideLedRightMode: Int = STRIP_MODE_OFF,
        val centerLedMode: Int = STRIP_MODE_OFF,
        val buttonLedMode: Int = BTN_LED_OFF,
        val colors: List<RgbColor> = List(COLOR_ZONE_COUNT) { RgbColor(255, 255, 255) },
    ) {
        fun withColor(index: Int, color: RgbColor): RainbowManagerConfig {
            val updated = colors.toMutableList()
            while (updated.size < COLOR_ZONE_COUNT) updated.add(RgbColor(0, 0, 0))
            updated[index] = color
            return copy(colors = updated)
        }
    }

    fun isCalibrationValid(leftValue: Int, rightValue: Int): Boolean =
        (rightValue - leftValue) > MIN_CALIBRATION_SPAN

    fun parseFeatureReport(raw: ByteArray, length: Int = raw.size): RainbowManagerConfig? {
        if (length <= 0 || length > raw.size) return null
        val offset = if (length >= PACKET_SIZE && (raw[0].toInt() and 0xFF) == FEATURE_REPORT_ID) {
            1
        } else {
            0
        }
        if (length - offset < 44) return null

        fun u8(idx: Int): Int = raw[offset + idx].toInt() and 0xFF
        fun u16Be(hiIdx: Int): Int = (u8(hiIdx) shl 8) or u8(hiIdx + 1)

        val colors = ArrayList<RgbColor>(COLOR_ZONE_COUNT)
        for (i in 0 until COLOR_ZONE_COUNT) {
            val base = 11 + i * 3
            colors.add(RgbColor(u8(base), u8(base + 1), u8(base + 2)))
        }

        return RainbowManagerConfig(
            deviceMode = u8(0),
            liveEncoder = u16Be(1),
            leftValue = u16Be(3),
            rightValue = u16Be(5),
            sideLedLeftMode = u8(7),
            sideLedRightMode = u8(8),
            centerLedMode = u8(9),
            buttonLedMode = u8(10),
            colors = colors,
        )
    }

    fun encodeFeaturePayload(cfg: RainbowManagerConfig): ByteArray {
        val out = ByteArray(PAYLOAD_SIZE)
        out[0] = (cfg.deviceMode and 0xFF).toByte()
        out[3] = ((cfg.leftValue ushr 8) and 0xFF).toByte()
        out[4] = (cfg.leftValue and 0xFF).toByte()
        out[5] = ((cfg.rightValue ushr 8) and 0xFF).toByte()
        out[6] = (cfg.rightValue and 0xFF).toByte()
        out[7] = (cfg.sideLedLeftMode and 0xFF).toByte()
        out[8] = (cfg.sideLedRightMode and 0xFF).toByte()
        out[9] = (cfg.centerLedMode and 0xFF).toByte()
        out[10] = (cfg.buttonLedMode and 0xFF).toByte()
        for (i in 0 until COLOR_ZONE_COUNT) {
            val c = cfg.colors.getOrNull(i) ?: RgbColor(0, 0, 0)
            val base = 11 + i * 3
            out[base] = c.red.toByte()
            out[base + 1] = c.green.toByte()
            out[base + 2] = c.blue.toByte()
        }
        return out
    }

    fun encodeFeaturePacket(cfg: RainbowManagerConfig): ByteArray {
        val payload = encodeFeaturePayload(cfg)
        return ByteArray(PACKET_SIZE).apply {
            this[0] = FEATURE_REPORT_ID.toByte()
            System.arraycopy(payload, 0, this, 1, PAYLOAD_SIZE)
        }
    }
}
