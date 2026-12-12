package io.sageki.rainbow.core

/**
 * Pure JVM parser & key constants for physical Aime / Banapassport (MIFARE Classic)
 * and Amusement IC (FeliCa) cards.
 */
object AimeCardParser {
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

    fun formatHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
}
