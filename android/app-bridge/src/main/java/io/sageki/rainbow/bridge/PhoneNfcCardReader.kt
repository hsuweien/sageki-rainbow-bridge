package io.sageki.rainbow.bridge

import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.MifareClassic
import android.nfc.tech.NfcA
import android.nfc.tech.NfcF
import io.sageki.rainbow.core.AimeCardParser
import java.io.IOException

/**
 * Android built-in NFC reader helper for Aime / Banapassport (MIFARE Classic)
 * and Amusement IC / Suica (FeliCa / NFC-F) cards.
 */
object PhoneNfcCardReader {

    const val READER_FLAGS =
        NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_F or
            NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK

    private data class KeyAttempt(
        val useKeyB: Boolean,
        val key: ByteArray,
    )

    private val authAttempts = arrayOf(
        KeyAttempt(useKeyB = true, key = AimeCardParser.KEY_AIME),
        KeyAttempt(useKeyB = false, key = AimeCardParser.KEY_AIME),
        KeyAttempt(useKeyB = false, key = AimeCardParser.KEY_BANA),
        KeyAttempt(useKeyB = true, key = AimeCardParser.KEY_BANA),
        KeyAttempt(useKeyB = false, key = AimeCardParser.KEY_DEFAULT),
    )

    sealed interface ScanResult {
        data class AimeMifare(
            val accessCode20: String,
            val bcd10: ByteArray,
            val uidHex: String,
        ) : ScanResult

        data class FeliCa(
            val idm: ByteArray,
            val pmm: ByteArray,
            val systemCode: ByteArray,
        ) : ScanResult

        data class UnsupportedMifareChip(val uidHex: String) : ScanResult

        data class UnreadableCard(val message: String) : ScanResult
    }

    fun readTag(tag: Tag): ScanResult {
        val uidBytes = tag.id ?: ByteArray(0)
        val uidHex = if (uidBytes.isNotEmpty()) AimeCardParser.formatHex(uidBytes) else "UNKNOWN"

        val nfcF = NfcF.get(tag)
        if (nfcF != null && uidBytes.size == 8) {
            val rawPmm = nfcF.manufacturer ?: ByteArray(0)
            if (rawPmm.size == 8) {
                val rawSys = nfcF.systemCode ?: ByteArray(0)
                val sys = if (rawSys.size == 2) rawSys.copyOf() else byteArrayOf(0x00, 0x03)
                return ScanResult.FeliCa(
                    idm = uidBytes.copyOf(),
                    pmm = rawPmm.copyOf(),
                    systemCode = sys,
                )
            }
        }

        val mc = MifareClassic.get(tag)
        if (mc != null) {
            try {
                if (mc.sectorCount < 1) {
                    return ScanResult.UnreadableCard("MIFARE 磁區數不足 (UID=$uidHex)")
                }
                for (attempt in authAttempts) {
                    val authed = try {
                        if (!mc.isConnected) {
                            mc.connect()
                        }
                        if (attempt.useKeyB) {
                            mc.authenticateSectorWithKeyB(0, attempt.key)
                        } else {
                            mc.authenticateSectorWithKeyA(0, attempt.key)
                        }
                    } catch (_: Throwable) {
                        closeQuietly(mc)
                        false
                    }
                    if (!authed) {
                        closeQuietly(mc)
                        continue
                    }
                    val block2 = try {
                        mc.readBlock(2)
                    } catch (_: IOException) {
                        closeQuietly(mc)
                        continue
                    }
                    val extracted = AimeCardParser.extractAimeAccessCodeFromBlock2(block2)
                    if (extracted != null) {
                        return ScanResult.AimeMifare(extracted.first, extracted.second, uidHex)
                    }
                    return ScanResult.UnreadableCard("非 Aime 格式 MIFARE 卡 (UID=$uidHex)")
                }
                return ScanResult.UnreadableCard("MIFARE 金鑰驗證失敗 (UID=$uidHex)")
            } catch (t: Throwable) {
                return ScanResult.UnreadableCard("讀取 MIFARE 失敗: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                closeQuietly(mc)
            }
        }

        val nfcA = NfcA.get(tag)
        if (nfcA != null) {
            val sak = nfcA.sak.toInt() and 0xFF
            if (sak == 0x08 || sak == 0x18) {
                return ScanResult.UnsupportedMifareChip(uidHex)
            }
        }
        return ScanResult.UnreadableCard("不支援的 NFC 卡片 (UID=$uidHex)")
    }

    private fun closeQuietly(mc: MifareClassic) {
        try {
            mc.close()
        } catch (_: Throwable) {
        }
    }
}
