package io.sageki.rainbow.core

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import io.sageki.rainbow.core.OntrollerOptionsProtocol.BUTTON_COLOR_COUNT
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_CALIB_SAVE
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_CALIB_START
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_GET_CALIB
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_GET_DEADZONE
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_GET_GLOBAL
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_GET_KEYS
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_GET_PRESS_COLOR_1
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_GET_PRESS_COLOR_2
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_GET_RELEASE_COLOR_1
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_GET_RELEASE_COLOR_2
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_GET_VERSION
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_HANDSHAKE
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_LIGHT_TEST
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_LIVE_POLL
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_MODE
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_SET_DEADZONE
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_SET_GLOBAL
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_SET_KEYS
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_SET_PRESS_COLOR_1
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_SET_PRESS_COLOR_2
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_SET_RELEASE_COLOR_1
import io.sageki.rainbow.core.OntrollerOptionsProtocol.CMD_SET_RELEASE_COLOR_2
import io.sageki.rainbow.core.OntrollerOptionsProtocol.GlobalConfig
import io.sageki.rainbow.core.OntrollerOptionsProtocol.KEY_MAP_COUNT
import io.sageki.rainbow.core.OntrollerOptionsProtocol.LeverCalibration
import io.sageki.rainbow.core.OntrollerOptionsProtocol.LightTestColor
import io.sageki.rainbow.core.OntrollerOptionsProtocol.LivePollState
import io.sageki.rainbow.core.OntrollerOptionsProtocol.MASTER_AES_KEY
import io.sageki.rainbow.core.OntrollerOptionsProtocol.OntrollerConfig
import io.sageki.rainbow.core.OntrollerOptionsProtocol.PACKET_SIZE
import io.sageki.rainbow.core.RainbowManagerProtocol.RgbColor
import java.io.Closeable
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * USB Interrupt IN/OUT configuration client for ONTROLLER-options-V2.1 (`MI_01` HID interface).
 * Automatically uses plaintext on SS530 firmware (`V043`+) and falls back to AES-128 handshake if needed.
 */
class OntrollerOptionsClient(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint,
    private val closeConnectionOnClose: Boolean,
) : Closeable {

    private val seqGen = AtomicInteger(0x10)
    private val random = SecureRandom()

    @Volatile
    private var encrypted: Boolean = false

    @Volatile
    private var sessionReady: Boolean = false

    private var sessionKey: ByteArray? = null

    private fun nextSeq(): Int = (seqGen.incrementAndGet() and 0x7F) + 1

    fun ensureSession() {
        if (sessionReady) return
        // Try plaintext first (verified on SS530_ONG_APP_RC_V043_20250327)
        encrypted = false
        try {
            val ver = sendCommand(CMD_GET_VERSION)
            if (ver.isNotEmpty()) {
                sessionReady = true
                return
            }
        } catch (_: Throwable) {
        }

        // Fall back to AES-128 handshake (mode 0x01)
        val seq = nextSeq()
        val seed = ByteArray(16).also { random.nextBytes(it) }
        val payload = ByteArray(18)
        payload[0] = 0x01
        payload[1] = seq.toByte()
        System.arraycopy(seed, 0, payload, 2, 16)

        val derivedKey = aes128Ecb(Cipher.ENCRYPT_MODE, MASTER_AES_KEY, seed)
        val pkt = ByteArray(PACKET_SIZE)
        pkt[0] = 18.toByte()
        System.arraycopy(payload, 0, pkt, 1, 18)
        pkt[PACKET_SIZE - 1] = OntrollerOptionsProtocol.checksum(pkt, 1, 18)

        val resp = rawExchange(pkt)
        val dec = aes128Ecb(Cipher.DECRYPT_MODE, derivedKey, resp)
        val parsed = OntrollerOptionsProtocol.parseResponsePacket(dec, CMD_HANDSHAKE, seq)
            ?: throw IOException("ONTROLLER handshake failed")
        if (parsed.isEmpty() || (parsed[0].toInt() and 0xFF) != 0x01) {
            throw IOException("ONTROLLER rejected AES handshake")
        }
        sessionKey = derivedKey
        encrypted = true
        sessionReady = true
    }

    @Synchronized
    fun sendCommand(cmd: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val seq = nextSeq()
        val req = OntrollerOptionsProtocol.buildRequestPacket(cmd, seq, payload)
        val wireOut = if (encrypted) {
            val key = sessionKey ?: throw IOException("Missing ONTROLLER AES session key")
            aes128Ecb(Cipher.ENCRYPT_MODE, key, req)
        } else {
            req
        }

        val rawResp = rawExchange(wireOut)
        val plainResp = if (encrypted) {
            val key = sessionKey ?: throw IOException("Missing ONTROLLER AES session key")
            aes128Ecb(Cipher.DECRYPT_MODE, key, rawResp)
        } else {
            rawResp
        }
        return OntrollerOptionsProtocol.parseResponsePacket(plainResp, cmd, seq)
            ?: throw IOException(String.format("Unexpected ONTROLLER response for cmd=0x%02X", cmd))
    }

    private fun rawExchange(out64: ByteArray): ByteArray {
        val sent = connection.bulkTransfer(outEndpoint, out64, PACKET_SIZE, 1000)
        if (sent != PACKET_SIZE) {
            throw IOException("ONTROLLER options write failed (rc=$sent)")
        }
        val inBuf = ByteArray(PACKET_SIZE)
        val read = connection.bulkTransfer(inEndpoint, inBuf, PACKET_SIZE, 1500)
        if (read < PACKET_SIZE) {
            throw IOException("ONTROLLER options read failed (rc=$read)")
        }
        return inBuf
    }

    fun readFullConfig(): OntrollerConfig {
        ensureSession()
        val verBytes = sendCommand(CMD_GET_VERSION)
        val firmware = verBytes.takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.US_ASCII)

        val modeResp = sendCommand(CMD_MODE, byteArrayOf(0x01))
        val mode = if (modeResp.size >= 2) (modeResp[1].toInt() and 0xFF) else OntrollerOptionsProtocol.MODE_WINUSB

        val globalResp = sendCommand(CMD_GET_GLOBAL)
        val global = OntrollerOptionsProtocol.parseGlobalConfig(globalResp)
            ?: throw IOException("Invalid global config length=${globalResp.size}")

        val calibResp = sendCommand(CMD_GET_CALIB)
        val calib = OntrollerOptionsProtocol.parseLeverCalibration(calibResp)
            ?: LeverCalibration()

        val deadzoneResp = sendCommand(CMD_GET_DEADZONE)
        val deadzone = if (deadzoneResp.isNotEmpty()) {
            (deadzoneResp[0].toInt() and 0xFF).coerceIn(
                OntrollerOptionsProtocol.DEADZONE_MIN,
                OntrollerOptionsProtocol.DEADZONE_MAX,
            )
        } else {
            100
        }

        val keysResp = sendCommand(CMD_GET_KEYS)
        val keyMaps = ByteArray(KEY_MAP_COUNT)
        System.arraycopy(keysResp, 0, keyMaps, 0, minOf(KEY_MAP_COUNT, keysResp.size))

        val press1 = OntrollerOptionsProtocol.parseColorGroup4(sendCommand(CMD_GET_PRESS_COLOR_1))
            ?: List(4) { RgbColor(255, 0, 0) }
        val press2 = OntrollerOptionsProtocol.parseColorGroup4(sendCommand(CMD_GET_PRESS_COLOR_2))
            ?: List(4) { RgbColor(255, 0, 0) }
        val rel1 = OntrollerOptionsProtocol.parseColorGroup4(sendCommand(CMD_GET_RELEASE_COLOR_1))
            ?: List(4) { RgbColor(0, 255, 0) }
        val rel2 = OntrollerOptionsProtocol.parseColorGroup4(sendCommand(CMD_GET_RELEASE_COLOR_2))
            ?: List(4) { RgbColor(0, 255, 0) }

        return OntrollerConfig(
            firmwareVersion = firmware,
            deviceMode = mode,
            global = global,
            calibration = calib,
            deadzone = deadzone,
            keyMaps = keyMaps,
            pressColors = (press1 + press2).take(BUTTON_COLOR_COUNT),
            releaseColors = (rel1 + rel2).take(BUTTON_COLOR_COUNT),
        )
    }

    fun writeGlobalConfig(cfg: GlobalConfig) {
        ensureSession()
        sendCommand(CMD_SET_GLOBAL, OntrollerOptionsProtocol.encodeGlobalConfig(cfg))
    }

    fun switchMode(mode: Int) {
        ensureSession()
        sendCommand(CMD_MODE, byteArrayOf(0x02, (mode and 0xFF).toByte()))
    }

    fun sendLightTest(color: LightTestColor) {
        ensureSession()
        sendCommand(CMD_LIGHT_TEST, OntrollerOptionsProtocol.encodeLightTestPayload(color))
    }

    fun startLeverCalibration() {
        ensureSession()
        sendCommand(CMD_CALIB_START)
    }

    fun saveLeverCalibration(): LeverCalibration {
        ensureSession()
        sendCommand(CMD_CALIB_SAVE)
        val calibResp = sendCommand(CMD_GET_CALIB)
        return OntrollerOptionsProtocol.parseLeverCalibration(calibResp) ?: LeverCalibration()
    }

    fun pollLiveState(): LivePollState? {
        ensureSession()
        val resp = sendCommand(CMD_LIVE_POLL)
        return OntrollerOptionsProtocol.parseLivePoll(resp)
    }

    fun writeDeadzone(deadzone: Int) {
        ensureSession()
        val clamped = deadzone.coerceIn(OntrollerOptionsProtocol.DEADZONE_MIN, OntrollerOptionsProtocol.DEADZONE_MAX)
        sendCommand(CMD_SET_DEADZONE, byteArrayOf(clamped.toByte()))
    }

    fun writeKeyMaps(keyMaps: ByteArray) {
        ensureSession()
        val buf = ByteArray(KEY_MAP_COUNT)
        System.arraycopy(keyMaps, 0, buf, 0, minOf(KEY_MAP_COUNT, keyMaps.size))
        sendCommand(CMD_SET_KEYS, buf)
    }

    fun writePressColors(colors8: List<RgbColor>) {
        ensureSession()
        sendCommand(CMD_SET_PRESS_COLOR_1, OntrollerOptionsProtocol.encodeColorGroup4(colors8.take(4)))
        sendCommand(CMD_SET_PRESS_COLOR_2, OntrollerOptionsProtocol.encodeColorGroup4(colors8.drop(4).take(4)))
    }

    fun writeReleaseColors(colors8: List<RgbColor>) {
        ensureSession()
        sendCommand(CMD_SET_RELEASE_COLOR_1, OntrollerOptionsProtocol.encodeColorGroup4(colors8.take(4)))
        sendCommand(CMD_SET_RELEASE_COLOR_2, OntrollerOptionsProtocol.encodeColorGroup4(colors8.drop(4).take(4)))
    }

    override fun close() {
        try {
            connection.releaseInterface(usbInterface)
        } catch (_: Throwable) {
        }
        if (closeConnectionOnClose) {
            try {
                connection.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun aes128Ecb(cipherMode: Int, key: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(cipherMode, SecretKeySpec(key, "AES"))
        return cipher.doFinal(data)
    }
}
