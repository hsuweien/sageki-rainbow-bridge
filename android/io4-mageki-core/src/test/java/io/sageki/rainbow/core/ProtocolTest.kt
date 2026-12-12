package io.sageki.rainbow.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {

    private fun makeIdleReport(rawLever: Int = 0x8000): ByteArray {
        val buf = ByteArray(RainbowIo4Protocol.INPUT_REPORT_SIZE)
        buf[0] = RainbowIo4Protocol.INPUT_REPORT_ID.toByte()
        buf[1] = (rawLever and 0xFF).toByte()
        buf[2] = ((rawLever ushr 8) and 0xFF).toByte()
        // Active-low idle bits set to 1 (RIGHT_SIDE + LEFT_SIDE)
        buf[29] = 0x00
        buf[30] = 0x40
        buf[32] = 0x80.toByte()
        return buf
    }

    @Test
    fun leverBoundariesMatchSegatools() {
        assertEquals(0.toShort(), RainbowIo4Protocol.convertRawLever(0x8000))
        assertEquals(16384.toShort(), RainbowIo4Protocol.convertRawLever(0x4000))
        assertEquals((-16384).toShort(), RainbowIo4Protocol.convertRawLever(0xC000))
        assertEquals((-32768).toShort(), RainbowIo4Protocol.convertRawLever(0x0000))
        assertEquals((-32767).toShort(), RainbowIo4Protocol.convertRawLever(0xFFFF))
    }

    @Test
    fun allButtonsMatchPolarityAndBitmasks() {
        val idle = RainbowIo4Protocol.parseInputReport(makeIdleReport())
        assertNotNull(idle)
        assertEquals(0, idle!!.opButtons)
        assertEquals(0, idle.leftButtons)
        assertEquals(0, idle.rightButtons)

        data class Case(val byteIdx: Int, val mask: Int, val activeLow: Boolean, val kind: String, val flag: Int)
        val cases = listOf(
            Case(30, 0x02, false, "op", RainbowIo4Protocol.OP_TEST),
            Case(29, 0x40, false, "op", RainbowIo4Protocol.OP_SERVICE),
            Case(32, 0x02, false, "op", RainbowIo4Protocol.OP_COIN),
            Case(29, 0x01, false, "left", RainbowIo4Protocol.BTN_A),
            Case(29, 0x20, false, "left", RainbowIo4Protocol.BTN_B),
            Case(29, 0x10, false, "left", RainbowIo4Protocol.BTN_C),
            Case(32, 0x80, true, "left", RainbowIo4Protocol.BTN_SIDE),
            Case(32, 0x40, false, "left", RainbowIo4Protocol.BTN_MENU),
            Case(29, 0x02, false, "right", RainbowIo4Protocol.BTN_A),
            Case(31, 0x01, false, "right", RainbowIo4Protocol.BTN_B),
            Case(30, 0x80, false, "right", RainbowIo4Protocol.BTN_C),
            Case(30, 0x40, true, "right", RainbowIo4Protocol.BTN_SIDE),
            Case(30, 0x20, false, "right", RainbowIo4Protocol.BTN_MENU),
        )

        for (c in cases) {
            val report = makeIdleReport()
            val cur = report[c.byteIdx].toInt() and 0xFF
            report[c.byteIdx] = (if (c.activeLow) (cur and c.mask.inv()) else (cur or c.mask)).toByte()
            val parsed = RainbowIo4Protocol.parseInputReport(report)!!
            when (c.kind) {
                "op" -> assertEquals(c.flag, parsed.opButtons)
                "left" -> assertEquals(c.flag, parsed.leftButtons)
                "right" -> assertEquals(c.flag, parsed.rightButtons)
            }
        }
    }

    @Test
    fun ledReportMapsAll18Channels() {
        val expected = listOf(
            2 to 7, 2 to 4, 2 to 6, 2 to 3, 2 to 5, 2 to 2, 2 to 1, 2 to 0,
            3 to 7, 3 to 6, 3 to 5, 3 to 4, 3 to 3, 3 to 2, 3 to 1, 3 to 0,
            4 to 7, 4 to 6,
        )
        for ((ch, target) in expected.withIndex()) {
            val channels = ByteArray(18)
            channels[ch] = 1
            val pkt = RainbowIo4Protocol.encodeLedReport(channels)
            assertEquals(63, pkt.size)
            assertEquals(0x10.toByte(), pkt[0])
            assertEquals(0x04.toByte(), pkt[1])
            for (b in 2..4) {
                val want = if (b == target.first) (1 shl target.second) else 0
                assertEquals(want, pkt[b].toInt() and 0xFF)
            }
        }
    }

    @Test
    fun magekiCodecAndDiff() {
        assertArrayEquals(byteArrayOf(1, 0, 1), MagekiProtocol.encodeButtonStatus(0, true))
        assertArrayEquals(byteArrayOf(2, 0x00, 0x80.toByte()), MagekiProtocol.encodeMoveLever(Short.MIN_VALUE))

        val setLed = ByteArray(19)
        setLed[0] = MagekiProtocol.MSG_SET_LED.toByte()
        setLed[1] = 1
        setLed[18] = 255.toByte()
        val decoded = MagekiProtocol.tryDecodeFrame(setLed)
        assertNotNull(decoded)
        assertEquals(19, decoded!!.consumed)
        val ledFrame = decoded.frame as MagekiProtocol.GameFrame.SetLed
        assertEquals(1, ledFrame.channels[0].toInt() and 0xFF)
        assertEquals(255, ledFrame.channels[17].toInt() and 0xFF)

        assertNull(MagekiProtocol.tryDecodeFrame(byteArrayOf(MagekiProtocol.MSG_SET_LED.toByte(), 1, 2)))

        val s0 = RainbowIo4State(0x8000, 0, 0, 0, 0)
        val s1 = RainbowIo4State(0x4000, 16384, RainbowIo4Protocol.OP_TEST, RainbowIo4Protocol.BTN_A, RainbowIo4Protocol.BTN_C)
        val diff = MagekiProtocol.diffToFrames(s0, s1)
        assertEquals(4, diff.size)
        assertArrayEquals(MagekiProtocol.encodeButtonStatus(MagekiProtocol.BTN_L1, true), diff[0])
        assertArrayEquals(MagekiProtocol.encodeButtonStatus(MagekiProtocol.BTN_R3, true), diff[1])
        assertArrayEquals(MagekiProtocol.encodeMoveLever(16384), diff[2])
        assertArrayEquals(MagekiProtocol.encodeTest(true), diff[3])

        val bcd = MagekiProtocol.parseAimeAccessCode("0123 4567-8901 2345 6789")
        assertNotNull(bcd)
        assertArrayEquals(
            byteArrayOf(
                0x03, 0x01, 0x01, 0x23, 0x45, 0x67,
                0x89.toByte(), 0x01, 0x23, 0x45, 0x67, 0x89.toByte(),
            ),
            MagekiProtocol.encodeScanAimeBcd(bcd!!),
        )
        assertNull(MagekiProtocol.parseAimeAccessCode("12345"))

        val sService = RainbowIo4State(0x8000, 0, RainbowIo4Protocol.OP_SERVICE, 0, 0)
        val suppressed = MagekiProtocol.diffToFrames(RainbowIo4State(0x8000, 0, 0, 0, 0), sService, suppressService = true)
        assertEquals(0, suppressed.size)

        val d0 = MagekiProtocol.diffWithHysteresis(null, RainbowIo4State(0x8000, 0, 0, 0, 0), null, leverDeadband = 96)
        assertEquals(0.toShort(), d0.lastSentLever)
        val d1 = MagekiProtocol.diffWithHysteresis(
            RainbowIo4State(0x8000, 0, 0, 0, 0),
            RainbowIo4State(0x7FD8, 40, 0, 0, 0),
            d0.lastSentLever,
            leverDeadband = 96,
        )
        assertEquals(0, d1.frames.size)
        assertEquals(0.toShort(), d1.lastSentLever)
        val d2 = MagekiProtocol.diffWithHysteresis(
            RainbowIo4State(0x7FD8, 40, 0, 0, 0),
            RainbowIo4State(0x7F90, 112, 0, 0, 0),
            d1.lastSentLever,
            leverDeadband = 96,
        )
        assertEquals(1, d2.frames.size)
        assertEquals(112.toShort(), d2.lastSentLever)
    }

    @Test
    fun rainbowManagerFeatureReportRoundTrip() {
        val colors = List(RainbowManagerProtocol.COLOR_ZONE_COUNT) { idx ->
            RainbowManagerProtocol.RgbColor((idx * 17) and 0xFF, (idx * 31) and 0xFF, (255 - idx * 20) and 0xFF)
        }
        val cfg = RainbowManagerProtocol.RainbowManagerConfig(
            deviceMode = RainbowManagerProtocol.MODE_IO4,
            liveEncoder = 0,
            leftValue = 0x1234,
            rightValue = 0x5678,
            sideLedLeftMode = RainbowManagerProtocol.STRIP_MODE_RAINBOW,
            sideLedRightMode = RainbowManagerProtocol.STRIP_MODE_PLAIN,
            centerLedMode = RainbowManagerProtocol.STRIP_MODE_OFF,
            buttonLedMode = RainbowManagerProtocol.BTN_LED_ALWAYS_ON,
            colors = colors,
        )

        val packet = RainbowManagerProtocol.encodeFeaturePacket(cfg)
        assertEquals(64, packet.size)
        assertEquals(2.toByte(), packet[0])

        val parsedWithId = RainbowManagerProtocol.parseFeatureReport(packet)!!
        assertEquals(cfg, parsedWithId)

        val payloadOnly = RainbowManagerProtocol.encodeFeaturePayload(cfg)
        assertEquals(63, payloadOnly.size)
        // Simulate encoder bytes [1..2] coming back from device
        payloadOnly[1] = 0x80.toByte()
        payloadOnly[2] = 0x12.toByte()
        val parsedPayload = RainbowManagerProtocol.parseFeatureReport(payloadOnly)!!
        assertEquals(0x8012, parsedPayload.liveEncoder)
        assertEquals(0x1234, parsedPayload.leftValue)
        assertEquals(0x5678, parsedPayload.rightValue)
        assertEquals(colors, parsedPayload.colors)

        assertEquals(false, RainbowManagerProtocol.isCalibrationValid(1000, 1400))
        assertEquals(true, RainbowManagerProtocol.isCalibrationValid(1000, 1401))
        assertEquals("#ff0a00", RainbowManagerProtocol.RgbColor(255, 10, 0).toHex())
        assertEquals(RainbowManagerProtocol.RgbColor(255, 17, 34), RainbowManagerProtocol.RgbColor.fromHex("#F12"))
    }

    @Test
    fun coinShortPressCreditAndLongPressScan() {
        val ctrl = CoinButtonController(longPressScanEnabled = true)

        // 1. Short press COIN (< 500ms) -> credit pulse on release, no scan
        var o = ctrl.update(1000L, physicalService = false, coinDown = true)
        assertEquals(false, o.serviceActive)
        assertEquals(false, o.scanActive)
        o = ctrl.update(1150L, physicalService = false, coinDown = false)
        assertEquals(true, o.serviceChanged)
        assertEquals(true, o.serviceActive)
        assertEquals(false, o.scanActive)
        o = ctrl.tick(1235L)
        assertEquals(true, o.serviceChanged)
        assertEquals(false, o.serviceActive)

        // 2. Long press COIN (>= 500ms) -> scan starts at 500ms, held >= 1000ms, no credit on release
        o = ctrl.update(2000L, physicalService = false, coinDown = true)
        assertEquals(false, o.scanActive)
        o = ctrl.update(2500L, physicalService = false, coinDown = true)
        assertEquals(true, o.scanChanged)
        assertEquals(true, o.scanActive)
        assertEquals(false, o.serviceActive)
        o = ctrl.update(2600L, physicalService = false, coinDown = false)
        assertEquals(false, o.serviceActive)
        assertEquals(true, o.scanActive)
        o = ctrl.tick(3499L)
        assertEquals(true, o.scanActive)
        o = ctrl.tick(3500L)
        assertEquals(true, o.scanChanged)
        assertEquals(false, o.scanActive)

        // 3. Physical SERVICE passthrough during COIN short press
        o = ctrl.update(4000L, physicalService = true, coinDown = false)
        assertEquals(true, o.serviceActive)
        o = ctrl.update(4050L, physicalService = true, coinDown = true)
        o = ctrl.update(4100L, physicalService = false, coinDown = false)
        assertEquals(true, o.serviceActive)
        o = ctrl.tick(4185L)
        assertEquals(false, o.serviceActive)

        // 4. Passthrough mode when longPressScanEnabled = false
        val pass = CoinButtonController(longPressScanEnabled = false)
        assertEquals(true, pass.update(5000L, physicalService = false, coinDown = true).serviceActive)
        assertEquals(false, pass.update(5100L, physicalService = false, coinDown = false).serviceActive)
    }

    @Test
    fun ontrollerProtocolInputAndLed() {
        val liveIdle = byteArrayOf(0x44, 0x44, 0x54, 0x40, 0x00, 0x83.toByte(), 0xC0.toByte())
        val parsedIdle = OntrollerProtocol.parseInputReport(liveIdle)
        assertNotNull(parsedIdle)
        assertEquals(0x83C0, parsedIdle!!.rawLever)
        assertEquals((0x7FFF - 0x83C0).toShort(), parsedIdle.lever)
        assertEquals(0, parsedIdle.opButtons)
        assertEquals(0, parsedIdle.leftButtons)
        assertEquals(0, parsedIdle.rightButtons)

        assertNull(OntrollerProtocol.parseInputReport(byteArrayOf(0x00, 0x44, 0x54, 0, 0, 0, 0)))
        assertNull(OntrollerProtocol.parseInputReport(byteArrayOf(0x44, 0x44, 0x54, 0, 0, 0)))

        val allPressed = byteArrayOf(0x44, 0x44, 0x54, 0x3F, 0xFC.toByte(), 0x7F, 0xFF.toByte())
        val parsedAll = OntrollerProtocol.parseInputReport(allPressed)!!
        assertEquals(0.toShort(), parsedAll.lever)
        assertEquals(
            RainbowIo4Protocol.BTN_A or RainbowIo4Protocol.BTN_B or RainbowIo4Protocol.BTN_C or
                RainbowIo4Protocol.BTN_SIDE or RainbowIo4Protocol.BTN_MENU,
            parsedAll.leftButtons,
        )
        assertEquals(
            RainbowIo4Protocol.BTN_A or RainbowIo4Protocol.BTN_B or RainbowIo4Protocol.BTN_C or
                RainbowIo4Protocol.BTN_SIDE or RainbowIo4Protocol.BTN_MENU,
            parsedAll.rightButtons,
        )
        assertEquals(RainbowIo4Protocol.OP_TEST or RainbowIo4Protocol.OP_COIN, parsedAll.opButtons)

        val expectedIdleSide = byteArrayOf(
            0xFF.toByte(), 0x00, 145.toByte(),
            0xFF.toByte(), 0x00, 145.toByte(),
            0xFF.toByte(), 0x00, 145.toByte(),
            0xFF.toByte(), 0x00, 145.toByte(),
        )
        val digitalChannels = ByteArray(18) { i -> if (i % 2 == 0) 1 else 0 }
        val digitalLedPkt = OntrollerProtocol.encodeLedReport(digitalChannels)
        assertEquals(33, digitalLedPkt.size)
        assertEquals('D'.code.toByte(), digitalLedPkt[0])
        assertEquals('L'.code.toByte(), digitalLedPkt[1])
        assertEquals(1.toByte(), digitalLedPkt[2])
        for (i in 0 until 18) {
            val want = if (i % 2 == 0) 0xFF.toByte() else 0.toByte()
            assertEquals(want, digitalLedPkt[3 + i])
        }
        assertArrayEquals(expectedIdleSide, digitalLedPkt.copyOfRange(21, 33))

        val channels = ByteArray(18) { (it + 10).toByte() }
        val ledPkt = OntrollerProtocol.encodeLedReport(channels)
        assertEquals(33, ledPkt.size)
        assertArrayEquals(channels, ledPkt.copyOfRange(3, 21))
        assertArrayEquals(expectedIdleSide, ledPkt.copyOfRange(21, 33))

        val leftFlashPkt = OntrollerProtocol.encodeLedReport(channels, leftSidePressed = true, rightSidePressed = false)
        assertArrayEquals(
            byteArrayOf(
                0xFF.toByte(), 160.toByte(), 0xFF.toByte(),
                0xFF.toByte(), 160.toByte(), 0xFF.toByte(),
                0xFF.toByte(), 0x00, 145.toByte(),
                0xFF.toByte(), 0x00, 145.toByte(),
            ),
            leftFlashPkt.copyOfRange(21, 33),
        )

        val rightFlashPkt = OntrollerProtocol.encodeLedReport(channels, leftSidePressed = false, rightSidePressed = true)
        assertArrayEquals(
            byteArrayOf(
                0xFF.toByte(), 0x00, 145.toByte(),
                0xFF.toByte(), 0x00, 145.toByte(),
                0xFF.toByte(), 160.toByte(), 0xFF.toByte(),
                0xFF.toByte(), 160.toByte(), 0xFF.toByte(),
            ),
            rightFlashPkt.copyOfRange(21, 33),
        )
    }

    @Test
    fun ontrollerOptionsProtocolCodec() {
        val req = OntrollerOptionsProtocol.buildRequestPacket(
            OntrollerOptionsProtocol.CMD_MODE,
            0x2A,
            byteArrayOf(0x02, OntrollerOptionsProtocol.MODE_WINUSB.toByte()),
        )
        assertEquals(64, req.size)
        assertEquals(4.toByte(), req[0])
        assertEquals(OntrollerOptionsProtocol.CMD_MODE.toByte(), req[1])
        assertEquals(0x2A.toByte(), req[2])
        val parsedPayload = OntrollerOptionsProtocol.parseResponsePacket(req, OntrollerOptionsProtocol.CMD_MODE, 0x2A)!!
        assertArrayEquals(byteArrayOf(0x02, 0x00), parsedPayload)

        val liveGlobal = byteArrayOf(0x01, 0x00, 0x64, 0x64, 0x00, 0x00, 0x01)
        val g = OntrollerOptionsProtocol.parseGlobalConfig(liveGlobal)!!
        assertEquals(true, g.outputLight)
        assertEquals(false, g.bulbsEffect)
        assertEquals(100, g.buttonBrightness)
        assertEquals(100, g.wadBrightness)
        assertEquals(0, g.wadLightMode)
        assertEquals(0, g.buttonLightMode)
        assertEquals(1, g.menuProtectionSec)
        assertArrayEquals(liveGlobal, OntrollerOptionsProtocol.encodeGlobalConfig(g))

        val calib = OntrollerOptionsProtocol.parseLeverCalibration(byteArrayOf(0x02, 0xF8.toByte(), 0x04, 0xEC.toByte()))!!
        assertEquals(0x02F8, calib.min)
        assertEquals(0x04EC, calib.max)

        val livePollBytes = ByteArray(32)
        livePollBytes[18] = 0x83.toByte()
        livePollBytes[19] = 0xC0.toByte()
        val poll = OntrollerOptionsProtocol.parseLivePoll(livePollBytes)!!
        assertEquals(0x83C0, poll.rawLever)

        val colors = listOf(
            RainbowManagerProtocol.RgbColor(255, 0, 0),
            RainbowManagerProtocol.RgbColor(0, 255, 0),
            RainbowManagerProtocol.RgbColor(0, 0, 255),
            RainbowManagerProtocol.RgbColor(255, 255, 255),
        )
        val encodedColors = OntrollerOptionsProtocol.encodeColorGroup4(colors)
        assertEquals(48, encodedColors.size)
        val decodedColors = OntrollerOptionsProtocol.parseColorGroup4(encodedColors)!!
        assertEquals(colors, decodedColors)

        val lightTestRed = OntrollerOptionsProtocol.encodeLightTestPayload(OntrollerOptionsProtocol.LightTestColor.RED)
        assertEquals(33, lightTestRed.size)
        assertEquals('D'.code.toByte(), lightTestRed[0])
        assertEquals('L'.code.toByte(), lightTestRed[1])
        assertEquals(1.toByte(), lightTestRed[2])
        assertEquals(0xFF.toByte(), lightTestRed[3])
        assertEquals(0.toByte(), lightTestRed[4])
        assertEquals(0.toByte(), lightTestRed[5])

        assertEquals("S", OntrollerOptionsProtocol.hidKeyLabel(0x16))
        assertEquals("Enter", OntrollerOptionsProtocol.hidKeyLabel(0x28))
    }

    @Test
    fun rainbowServiceBitTriggersLongPressCardScan() {
        val rSvc = CoinButtonController.resolveButtons(
            ControllerType.RAINBOW,
            CardButtonMode.COIN,
            RainbowIo4Protocol.OP_SERVICE,
        )
        assertEquals(
            CoinButtonController.ResolvedButtons(directServiceDown = false, scanButtonDown = true),
            rSvc,
        )

        val ctrl = CoinButtonController(longPressScanEnabled = true)
        var out = ctrl.update(1000L, physicalService = rSvc.directServiceDown, coinDown = rSvc.scanButtonDown)
        assertEquals(false, out.serviceActive)
        assertEquals(false, out.scanActive)
        val rRelease = CoinButtonController.resolveButtons(ControllerType.RAINBOW, CardButtonMode.COIN, 0)
        out = ctrl.update(1150L, physicalService = rRelease.directServiceDown, coinDown = rRelease.scanButtonDown)
        assertEquals(true, out.serviceActive)
        assertEquals(false, out.scanActive)
        out = ctrl.tick(1235L)
        assertEquals(false, out.serviceActive)

        out = ctrl.update(2000L, physicalService = rSvc.directServiceDown, coinDown = rSvc.scanButtonDown)
        assertEquals(false, out.scanActive)
        out = ctrl.update(2500L, physicalService = rSvc.directServiceDown, coinDown = rSvc.scanButtonDown)
        assertEquals(true, out.scanActive)
        assertEquals(false, out.serviceActive)
        out = ctrl.update(2600L, physicalService = rRelease.directServiceDown, coinDown = rRelease.scanButtonDown)
        assertEquals(false, out.serviceActive)
        assertEquals(true, out.scanActive)

        assertEquals(
            CoinButtonController.ResolvedButtons(directServiceDown = false, scanButtonDown = true),
            CoinButtonController.resolveButtons(
                ControllerType.RAINBOW,
                CardButtonMode.COIN,
                RainbowIo4Protocol.OP_COIN,
            ),
        )
        assertEquals(
            CoinButtonController.ResolvedButtons(directServiceDown = true, scanButtonDown = false),
            CoinButtonController.resolveButtons(
                ControllerType.RAINBOW,
                CardButtonMode.OFF,
                RainbowIo4Protocol.OP_SERVICE,
            ),
        )

        assertEquals(
            CoinButtonController.ResolvedButtons(directServiceDown = false, scanButtonDown = true),
            CoinButtonController.resolveButtons(
                ControllerType.ONTROLLER,
                CardButtonMode.COIN,
                RainbowIo4Protocol.OP_COIN,
            ),
        )
        assertEquals(
            CoinButtonController.ResolvedButtons(directServiceDown = true, scanButtonDown = false),
            CoinButtonController.resolveButtons(
                ControllerType.ONTROLLER,
                CardButtonMode.COIN,
                RainbowIo4Protocol.OP_SERVICE,
            ),
        )

        assertEquals(
            CoinButtonController.ResolvedButtons(directServiceDown = true, scanButtonDown = true),
            CoinButtonController.resolveButtons(
                ControllerType.ONTROLLER,
                CardButtonMode.SERVICE,
                RainbowIo4Protocol.OP_COIN or RainbowIo4Protocol.OP_SERVICE,
            ),
        )
        assertEquals(
            CoinButtonController.ResolvedButtons(directServiceDown = false, scanButtonDown = true),
            CoinButtonController.resolveButtons(
                ControllerType.ONTROLLER,
                CardButtonMode.COIN_OR_SERVICE,
                RainbowIo4Protocol.OP_SERVICE,
            ),
        )
    }

    @Test
    fun aimeReaderProtocolAndFeliCaScan() {
        // 1. Request encoding with 0xE0/0xD0 escaping
        val req = AimeReaderProtocol.encodeRequest(
            seq = 0xE0,
            cmd = AimeReaderProtocol.CMD_MIFARE_KEY_SET_A,
            payload = byteArrayOf(0xD0.toByte(), 0x57, 0xE0.toByte()),
        )
        assertEquals(0xE0.toByte(), req[0])
        assertTrue(req.count { it == 0xE0.toByte() } == 1)

        // 2. Response decoding: normal + escaped (0xD0 0xDF -> 0xE0, 0xD0 0xCF -> 0xD0) + fragmented chunks
        fun encodeTestResponse(seq: Int, cmd: Int, status: Int, payload: ByteArray): ByteArray {
            val frameLen = 6 + payload.size
            val logical = ByteArray(frameLen + 1)
            logical[0] = frameLen.toByte()
            logical[1] = 0x00
            logical[2] = (seq and 0xFF).toByte()
            logical[3] = (cmd and 0xFF).toByte()
            logical[4] = (status and 0xFF).toByte()
            logical[5] = payload.size.toByte()
            System.arraycopy(payload, 0, logical, 6, payload.size)
            var sum = 0
            for (i in 0 until frameLen) sum = (sum + (logical[i].toInt() and 0xFF)) and 0xFF
            logical[frameLen] = sum.toByte()
            val out = ArrayList<Byte>(logical.size + 4)
            out.add(AimeReaderProtocol.SYNC.toByte())
            for (raw in logical) {
                val v = raw.toInt() and 0xFF
                if (v == 0xE0 || v == 0xD0) {
                    out.add(0xD0.toByte())
                    out.add(((v - 1) and 0xFF).toByte())
                } else {
                    out.add(v.toByte())
                }
            }
            return out.toByteArray()
        }

        val decoder = AimeReaderProtocol.FrameDecoder()
        val escapedPayload = byteArrayOf(0x01, 0x10, 0x04, 0xE0.toByte(), 0xD0.toByte(), 0x12, 0x34)
        val wireResp = encodeTestResponse(seq = 0xE0, cmd = AimeReaderProtocol.CMD_CARD_DETECT, status = 0, payload = escapedPayload)
        val part1 = wireResp.copyOfRange(0, wireResp.size / 2)
        val part2 = wireResp.copyOfRange(wireResp.size / 2, wireResp.size)
        assertEquals(0, decoder.feed(part1).size)
        val decodedList = decoder.feed(part2)
        assertEquals(1, decodedList.size)
        assertEquals(0xE0, decodedList[0].seq)
        assertEquals(AimeReaderProtocol.CMD_CARD_DETECT, decodedList[0].cmd)
        assertArrayEquals(escapedPayload, decodedList[0].payload)

        val mifareDetected = AimeReaderProtocol.parseCardDetect(decodedList[0].payload)
        assertTrue(mifareDetected is AimeReaderProtocol.DetectedCard.Mifare)
        assertArrayEquals(
            byteArrayOf(0xE0.toByte(), 0xD0.toByte(), 0x12, 0x34),
            (mifareDetected as AimeReaderProtocol.DetectedCard.Mifare).uid,
        )

        // Bad checksum rejected
        val badWire = wireResp.copyOf()
        badWire[badWire.size - 1] = (badWire[badWire.size - 1].toInt() xor 0x01).toByte()
        assertEquals(0, decoder.feed(badWire).size)

        // Empty & FeliCa card detection
        assertNull(AimeReaderProtocol.parseCardDetect(byteArrayOf(0x00)))
        val idm = byteArrayOf(0x01, 0x2E, 0x45, 0x67, 0x89.toByte(), 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte())
        val pmm = byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x80.toByte())
        val felicaPayload = byteArrayOf(0x01, 0x20, 0x10) + idm + pmm
        val felicaDetected = AimeReaderProtocol.parseCardDetect(felicaPayload)
        assertTrue(felicaDetected is AimeReaderProtocol.DetectedCard.FeliCa)
        assertArrayEquals(idm, (felicaDetected as AimeReaderProtocol.DetectedCard.FeliCa).idm)
        assertArrayEquals(pmm, felicaDetected.pmm)

        // MIFARE Block 2 BCD parsing (bytes 6..15)
        val validBlock2 = byteArrayOf(
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x50, 0x18, 0x88.toByte(), 0x70, 0x86.toByte(), 0x89.toByte(), 0x21, 0x10, 0x52, 0x11,
        )
        val extracted = AimeReaderProtocol.extractAimeAccessCodeFromBlock2(validBlock2)
        assertNotNull(extracted)
        assertEquals("50188870868921105211", extracted!!.first)
        assertArrayEquals(validBlock2.copyOfRange(6, 16), extracted.second)

        val nonBcdBlock = validBlock2.copyOf().apply { this[10] = 0xAB.toByte() }
        assertNull(AimeReaderProtocol.extractAimeAccessCodeFromBlock2(nonBcdBlock))
        assertNull(AimeReaderProtocol.extractAimeAccessCodeFromBlock2(ByteArray(16)))

        // Mageki FeliCa 20-byte scan packet
        val felicaFrame = MagekiProtocol.encodeScanFeliCa(idm, pmm, byteArrayOf(0x88.toByte(), 0xB4.toByte()))
        assertEquals(20, felicaFrame.size)
        assertEquals(MagekiProtocol.MSG_SCAN.toByte(), felicaFrame[0])
        assertEquals(2.toByte(), felicaFrame[1])
        assertArrayEquals(idm, felicaFrame.copyOfRange(2, 10))
        assertArrayEquals(pmm, felicaFrame.copyOfRange(10, 18))
        assertArrayEquals(byteArrayOf(0x88.toByte(), 0xB4.toByte()), felicaFrame.copyOfRange(18, 20))
    }
}
