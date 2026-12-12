package io.sageki.rainbow.core

import io.sageki.rainbow.core.RainbowManagerProtocol.RgbColor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure Kotlin codec for the ONTROLLER-options-V2.1 HID configuration protocol (`VID 0x0E8F / PID 0x1216 MI_01`).
 */
object OntrollerOptionsProtocol {
    const val PACKET_SIZE = 64

    const val CMD_HANDSHAKE = 0x01
    const val CMD_GET_VERSION = 0x02
    const val CMD_CALIB_START = 0x07
    const val CMD_CALIB_SAVE = 0x08
    const val CMD_SET_GLOBAL = 0x0B
    const val CMD_GET_GLOBAL = 0x0C
    const val CMD_GET_CALIB = 0x0D
    const val CMD_LIGHT_TEST = 0x0E
    const val CMD_LIVE_POLL = 0x0F
    const val CMD_GET_KEYS = 0x11
    const val CMD_SET_KEYS = 0x12
    const val CMD_GET_PRESS_COLOR_1 = 0x13
    const val CMD_GET_PRESS_COLOR_2 = 0x14
    const val CMD_SET_PRESS_COLOR_1 = 0x15
    const val CMD_SET_PRESS_COLOR_2 = 0x16
    const val CMD_GET_RELEASE_COLOR_1 = 0x17
    const val CMD_GET_RELEASE_COLOR_2 = 0x18
    const val CMD_SET_RELEASE_COLOR_1 = 0x19
    const val CMD_SET_RELEASE_COLOR_2 = 0x1A
    const val CMD_GET_DEADZONE = 0x1B
    const val CMD_SET_DEADZONE = 0x1C
    const val CMD_MODE = 0x1D

    const val MODE_WINUSB = 0
    const val MODE_KEYBOARD = 1
    const val MODE_HID = 2

    const val LIGHT_MODE_SOLID = 0
    const val LIGHT_MODE_RAINBOW = 1

    const val DEADZONE_MIN = 20
    const val DEADZONE_MAX = 200

    const val BUTTON_COLOR_COUNT = 8
    const val KEY_MAP_COUNT = 14

    val MASTER_AES_KEY = byteArrayOf(
        0x07, 0x08, 0x0C, 0x43,
        0x36, 0x57, 0x59, 0x36,
        0x20, 0x0C, 0x09, 0x00,
        0x00, 0x00, 0x00, 0x00,
    )

    val COLOR_BUTTON_LABELS = arrayOf(
        "L1 按鍵",
        "L2 按鍵",
        "L3 按鍵",
        "R1 按鍵",
        "R2 按鍵",
        "R3 按鍵",
        "L-SIDE 側鍵",
        "R-SIDE 側鍵",
    )

    val KEY_MAP_LABELS = arrayOf(
        "L1",
        "L2",
        "L3",
        "R1",
        "R2",
        "R3",
        "L-SIDE",
        "R-SIDE",
        "L-MENU",
        "R-MENU",
        "FN1 (WinUSB=TEST)",
        "FN2 (WinUSB=COIN)",
        "LEVER 左",
        "LEVER 右",
    )

    data class HidKeyOption(val usageId: Int, val label: String)

    val STANDARD_HID_KEYS: List<HidKeyOption> = buildList {
        add(HidKeyOption(0x00, "無 (None)"))
        for (i in 0..25) {
            val ch = ('A' + i)
            add(HidKeyOption(0x04 + i, ch.toString()))
        }
        val digits = charArrayOf('1', '2', '3', '4', '5', '6', '7', '8', '9', '0')
        for (i in digits.indices) {
            add(HidKeyOption(0x1E + i, digits[i].toString()))
        }
        add(HidKeyOption(0x28, "Enter"))
        add(HidKeyOption(0x29, "Esc"))
        add(HidKeyOption(0x2A, "Backspace"))
        add(HidKeyOption(0x2B, "Tab"))
        add(HidKeyOption(0x2C, "Space"))
        for (i in 1..12) {
            add(HidKeyOption(0x39 + i, "F$i"))
        }
        add(HidKeyOption(0x4F, "Right Arrow"))
        add(HidKeyOption(0x50, "Left Arrow"))
        add(HidKeyOption(0x51, "Down Arrow"))
        add(HidKeyOption(0x52, "Up Arrow"))
        add(HidKeyOption(0xE0, "Left Ctrl"))
        add(HidKeyOption(0xE1, "Left Shift"))
        add(HidKeyOption(0xE2, "Left Alt"))
        add(HidKeyOption(0xE4, "Right Ctrl"))
        add(HidKeyOption(0xE5, "Right Shift"))
        add(HidKeyOption(0xE6, "Right Alt"))
    }

    private val keyLabelByUsage = STANDARD_HID_KEYS.associate { it.usageId to it.label }

    fun hidKeyLabel(usageId: Int): String {
        val u = usageId and 0xFF
        return keyLabelByUsage[u] ?: String.format("HID 0x%02X", u)
    }

    data class GlobalConfig(
        val outputLight: Boolean = true,
        val bulbsEffect: Boolean = false,
        val buttonBrightness: Int = 100,
        val wadBrightness: Int = 100,
        val wadLightMode: Int = LIGHT_MODE_SOLID,
        val buttonLightMode: Int = LIGHT_MODE_SOLID,
        val menuProtectionSec: Int = 1,
    )

    data class LeverCalibration(
        val min: Int = 0,
        val max: Int = 0,
    )

    data class OntrollerConfig(
        val firmwareVersion: String = "",
        val deviceMode: Int = MODE_WINUSB,
        val global: GlobalConfig = GlobalConfig(),
        val calibration: LeverCalibration = LeverCalibration(),
        val deadzone: Int = 100,
        val keyMaps: ByteArray = ByteArray(KEY_MAP_COUNT),
        val pressColors: List<RgbColor> = List(BUTTON_COLOR_COUNT) { RgbColor(255, 0, 0) },
        val releaseColors: List<RgbColor> = List(BUTTON_COLOR_COUNT) { RgbColor(0, 255, 0) },
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is OntrollerConfig) return false
            return firmwareVersion == other.firmwareVersion &&
                deviceMode == other.deviceMode &&
                global == other.global &&
                calibration == other.calibration &&
                deadzone == other.deadzone &&
                keyMaps.contentEquals(other.keyMaps) &&
                pressColors == other.pressColors &&
                releaseColors == other.releaseColors
        }

        override fun hashCode(): Int {
            var result = firmwareVersion.hashCode()
            result = 31 * result + deviceMode
            result = 31 * result + global.hashCode()
            result = 31 * result + calibration.hashCode()
            result = 31 * result + deadzone
            result = 31 * result + keyMaps.contentHashCode()
            result = 31 * result + pressColors.hashCode()
            result = 31 * result + releaseColors.hashCode()
            return result
        }
    }

    data class LivePollState(
        val buttons: BooleanArray,
        val rawLever: Int,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is LivePollState) return false
            return buttons.contentEquals(other.buttons) && rawLever == other.rawLever
        }

        override fun hashCode(): Int = 31 * buttons.contentHashCode() + rawLever
    }

    enum class LightTestColor {
        RED,
        GREEN,
        BLUE,
        WHITE,
        OFF,
    }

    fun checksum(data: ByteArray, offset: Int, length: Int): Byte {
        var sum = 0
        for (i in 0 until length) {
            sum = (sum + (data[offset + i].toInt() and 0xFF)) and 0xFF
        }
        return sum.toByte()
    }

    fun buildRequestPacket(
        cmd: Int,
        seq: Int,
        payload: ByteArray = ByteArray(0),
    ): ByteArray {
        require(payload.size <= 60) { "Payload too large: ${payload.size}" }
        val totalLen = 2 + payload.size
        val pkt = ByteArray(PACKET_SIZE)
        pkt[0] = totalLen.toByte()
        pkt[1] = (cmd and 0xFF).toByte()
        pkt[2] = (seq and 0xFF).toByte()
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, pkt, 3, payload.size)
        }
        pkt[PACKET_SIZE - 1] = checksum(pkt, 1, totalLen)
        return pkt
    }

    fun parseResponsePacket(
        packet: ByteArray,
        expectedCmd: Int,
        expectedSeq: Int? = null,
    ): ByteArray? {
        if (packet.size < PACKET_SIZE) return null
        val len = packet[0].toInt() and 0xFF
        if (len < 2 || len > PACKET_SIZE - 2) return null
        val cmd = packet[1].toInt() and 0xFF
        if (cmd != (expectedCmd and 0xFF)) return null
        if (expectedSeq != null && (packet[2].toInt() and 0xFF) != (expectedSeq and 0xFF)) {
            return null
        }
        return packet.copyOfRange(3, 3 + (len - 2))
    }

    fun parseGlobalConfig(payload: ByteArray): GlobalConfig? {
        if (payload.size < 6) return null
        return GlobalConfig(
            outputLight = (payload[0].toInt() and 0xFF) != 0,
            bulbsEffect = (payload[1].toInt() and 0xFF) != 0,
            buttonBrightness = (payload[2].toInt() and 0xFF).coerceIn(0, 100),
            wadBrightness = (payload[3].toInt() and 0xFF).coerceIn(0, 100),
            wadLightMode = (payload[4].toInt() and 0xFF).coerceIn(0, 1),
            buttonLightMode = (payload[5].toInt() and 0xFF).coerceIn(0, 1),
            menuProtectionSec = if (payload.size >= 7) {
                (payload[6].toInt() and 0xFF).coerceIn(0, 5)
            } else {
                1
            },
        )
    }

    fun encodeGlobalConfig(cfg: GlobalConfig): ByteArray = byteArrayOf(
        if (cfg.outputLight) 1 else 0,
        if (cfg.bulbsEffect) 1 else 0,
        cfg.buttonBrightness.coerceIn(0, 100).toByte(),
        cfg.wadBrightness.coerceIn(0, 100).toByte(),
        cfg.wadLightMode.coerceIn(0, 1).toByte(),
        cfg.buttonLightMode.coerceIn(0, 1).toByte(),
        cfg.menuProtectionSec.coerceIn(0, 5).toByte(),
    )

    fun parseLeverCalibration(payload: ByteArray): LeverCalibration? {
        if (payload.size < 4) return null
        val minVal = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        val maxVal = ((payload[2].toInt() and 0xFF) shl 8) or (payload[3].toInt() and 0xFF)
        return LeverCalibration(min = minVal, max = maxVal)
    }

    fun parseLivePoll(payload: ByteArray): LivePollState? {
        if (payload.size < 20) return null
        val buttons = BooleanArray(8) { i -> (payload[i].toInt() and 0xFF) != 0 }
        val rawLever = ((payload[18].toInt() and 0xFF) shl 8) or (payload[19].toInt() and 0xFF)
        return LivePollState(buttons = buttons, rawLever = rawLever)
    }

    fun rgbToHsvFloats(color: RgbColor): FloatArray {
        val r = color.red / 255f
        val g = color.green / 255f
        val b = color.blue / 255f
        val cMax = max(r, max(g, b))
        val cMin = min(r, min(g, b))
        val delta = cMax - cMin

        val h = when {
            delta <= 1e-6f -> 0f
            cMax == r -> 60f * (((g - b) / delta) % 6f)
            cMax == g -> 60f * (((b - r) / delta) + 2f)
            else -> 60f * (((r - g) / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }

        val s = if (cMax <= 1e-6f) 0f else delta / cMax
        val v = cMax
        return floatArrayOf(h, s, v)
    }

    fun hsvFloatsToRgb(h: Float, s: Float, v: Float): RgbColor {
        val hh = ((h % 360f) + 360f) % 360f
        val ss = s.coerceIn(0f, 1f)
        val vv = v.coerceIn(0f, 1f)
        val c = vv * ss
        val x = c * (1f - abs((hh / 60f) % 2f - 1f))
        val m = vv - c
        val (rf, gf, bf) = when {
            hh < 60f -> Triple(c, x, 0f)
            hh < 120f -> Triple(x, c, 0f)
            hh < 180f -> Triple(0f, c, x)
            hh < 240f -> Triple(0f, x, c)
            hh < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        return RgbColor(
            ((rf + m) * 255f).roundToInt().coerceIn(0, 255),
            ((gf + m) * 255f).roundToInt().coerceIn(0, 255),
            ((bf + m) * 255f).roundToInt().coerceIn(0, 255),
        )
    }

    fun parseColorGroup4(payload: ByteArray): List<RgbColor>? {
        if (payload.size < 48) return null
        val out = ArrayList<RgbColor>(4)
        for (i in 0 until 4) {
            val base = i * 12
            val h = readFloatLe(payload, base)
            val s = readFloatLe(payload, base + 4)
            val v = readFloatLe(payload, base + 8)
            out.add(hsvFloatsToRgb(h, s, v))
        }
        return out
    }

    fun encodeColorGroup4(colors: List<RgbColor>): ByteArray {
        val out = ByteArray(48)
        for (i in 0 until 4) {
            val c = colors.getOrNull(i) ?: RgbColor(0, 0, 0)
            val hsv = rgbToHsvFloats(c)
            val base = i * 12
            writeFloatLe(out, base, hsv[0])
            writeFloatLe(out, base + 4, hsv[1])
            writeFloatLe(out, base + 8, hsv[2])
        }
        return out
    }

    fun encodeLightTestPayload(color: LightTestColor): ByteArray {
        val out = ByteArray(OntrollerProtocol.OUTPUT_PACKET_SIZE)
        out[0] = 0x44.toByte() // 'D'
        out[1] = 0x4C.toByte() // 'L'
        out[2] = 0x01
        val (r, g, b) = when (color) {
            LightTestColor.RED -> Triple(0xFF.toByte(), 0.toByte(), 0.toByte())
            LightTestColor.GREEN -> Triple(0.toByte(), 0xFF.toByte(), 0.toByte())
            LightTestColor.BLUE -> Triple(0.toByte(), 0.toByte(), 0xFF.toByte())
            LightTestColor.WHITE -> Triple(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
            LightTestColor.OFF -> Triple(0.toByte(), 0.toByte(), 0.toByte())
        }
        var off = 3
        while (off + 2 < out.size) {
            out[off] = r
            out[off + 1] = g
            out[off + 2] = b
            off += 3
        }
        return out
    }

    private fun readFloatLe(buf: ByteArray, offset: Int): Float {
        val bits = (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)
        return java.lang.Float.intBitsToFloat(bits)
    }

    private fun writeFloatLe(buf: ByteArray, offset: Int, value: Float) {
        val bits = java.lang.Float.floatToIntBits(value)
        buf[offset] = (bits and 0xFF).toByte()
        buf[offset + 1] = ((bits ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((bits ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((bits ushr 24) and 0xFF).toByte()
    }
}
