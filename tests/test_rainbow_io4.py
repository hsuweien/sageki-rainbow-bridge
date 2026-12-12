"""Unit tests for tools.rainbow_io4."""

from __future__ import annotations

import struct
import sys
import unittest

from tools.rainbow_io4 import (
    INPUT_REPORT_ID,
    INPUT_REPORT_SIZE,
    IO4_CMD_SET_GENERAL_OUT,
    LED_CHANNEL_COUNT,
    OUTPUT_REPORT_ID,
    OUTPUT_REPORT_SIZE,
    GameButtons,
    OpButtons,
    convert_raw_lever,
    encode_led_report,
    parse_input_report,
)


def make_idle_report(raw_lever: int = 0x8000) -> bytearray:
    """Build a 63-byte idle Rainbow IO4 input report (active-low bits set to 1)."""
    buf = bytearray(INPUT_REPORT_SIZE)
    buf[0] = INPUT_REPORT_ID
    struct.pack_into("<H", buf, 1, raw_lever)
    # Active-low idle bits:
    # - buf[30] bit 6 (0x40): RIGHT_SIDE
    # - buf[32] bit 7 (0x80): LEFT_SIDE
    buf[29] = 0x00
    buf[30] = 0x40
    buf[32] = 0x80
    return buf


class TestRainbowIo4Lever(unittest.TestCase):
    def test_convert_raw_lever_boundaries(self) -> None:
        cases = [
            (0x8000, 0),
            (0x4000, 16384),
            (0xC000, -16384),
            (0x0000, -32768),
            (0xFFFF, -32767),
        ]
        for raw, expected in cases:
            with self.subTest(raw=hex(raw)):
                self.assertEqual(convert_raw_lever(raw), expected)

    def test_idle_report_neutral(self) -> None:
        state = parse_input_report(make_idle_report())
        self.assertEqual(state.raw_lever, 0x8000)
        self.assertEqual(state.lever, 0)
        self.assertEqual(state.op_buttons, OpButtons.NONE)
        self.assertEqual(state.left_buttons, GameButtons.NONE)
        self.assertEqual(state.right_buttons, GameButtons.NONE)


class TestRainbowIo4Buttons(unittest.TestCase):
    def test_op_buttons_individual(self) -> None:
        cases = [
            ("TEST (active-high)", 30, 0x02, False, OpButtons.TEST),
            ("SERVICE (active-high)", 29, 0x40, False, OpButtons.SERVICE),
            ("COIN (active-high)", 32, 0x02, False, OpButtons.COIN),
        ]
        for label, byte_idx, mask, active_low, expected in cases:
            with self.subTest(button=label):
                report = make_idle_report()
                if active_low:
                    report[byte_idx] &= ~mask
                else:
                    report[byte_idx] |= mask
                state = parse_input_report(report)
                self.assertEqual(state.op_buttons, expected)
                self.assertEqual(state.left_buttons, GameButtons.NONE)
                self.assertEqual(state.right_buttons, GameButtons.NONE)

    def test_left_buttons_individual(self) -> None:
        cases = [
            ("LEFT_A (active-high)", 29, 0x01, False, GameButtons.A),
            ("LEFT_B (active-high)", 29, 0x20, False, GameButtons.B),
            ("LEFT_C (active-high)", 29, 0x10, False, GameButtons.C),
            ("LEFT_SIDE (active-low)", 32, 0x80, True, GameButtons.SIDE),
            ("LEFT_MENU (active-high)", 32, 0x40, False, GameButtons.MENU),
        ]
        for label, byte_idx, mask, active_low, expected in cases:
            with self.subTest(button=label):
                report = make_idle_report()
                if active_low:
                    report[byte_idx] &= ~mask
                else:
                    report[byte_idx] |= mask
                state = parse_input_report(report)
                self.assertEqual(state.op_buttons, OpButtons.NONE)
                self.assertEqual(state.left_buttons, expected)
                self.assertEqual(state.right_buttons, GameButtons.NONE)

    def test_right_buttons_individual(self) -> None:
        cases = [
            ("RIGHT_A (active-high)", 29, 0x02, False, GameButtons.A),
            ("RIGHT_B (active-high)", 31, 0x01, False, GameButtons.B),
            ("RIGHT_C (active-high)", 30, 0x80, False, GameButtons.C),
            ("RIGHT_SIDE (active-low)", 30, 0x40, True, GameButtons.SIDE),
            ("RIGHT_MENU (active-high)", 30, 0x20, False, GameButtons.MENU),
        ]
        for label, byte_idx, mask, active_low, expected in cases:
            with self.subTest(button=label):
                report = make_idle_report()
                if active_low:
                    report[byte_idx] &= ~mask
                else:
                    report[byte_idx] |= mask
                state = parse_input_report(report)
                self.assertEqual(state.op_buttons, OpButtons.NONE)
                self.assertEqual(state.left_buttons, GameButtons.NONE)
                self.assertEqual(state.right_buttons, expected)

    def test_invalid_report_validation(self) -> None:
        with self.assertRaises(ValueError):
            parse_input_report(b"\x01" * 10)
        bad_id = make_idle_report()
        bad_id[0] = 0x02
        with self.assertRaises(ValueError):
            parse_input_report(bad_id, strict=True)
        # strict=False ignores report ID mismatch
        state = parse_input_report(bad_id, strict=False)
        self.assertEqual(state.lever, 0)


class TestRainbowIo4Led(unittest.TestCase):
    def test_encode_led_all_off(self) -> None:
        pkt = encode_led_report([0] * LED_CHANNEL_COUNT)
        self.assertEqual(len(pkt), OUTPUT_REPORT_SIZE)
        self.assertEqual(pkt[0], OUTPUT_REPORT_ID)
        self.assertEqual(pkt[1], IO4_CMD_SET_GENERAL_OUT)
        self.assertEqual(pkt[2:], b"\x00" * (OUTPUT_REPORT_SIZE - 2))

    def test_encode_led_all_on(self) -> None:
        pkt = encode_led_report([255] * LED_CHANNEL_COUNT)
        self.assertEqual(len(pkt), OUTPUT_REPORT_SIZE)
        self.assertEqual(pkt[0], OUTPUT_REPORT_ID)
        self.assertEqual(pkt[1], IO4_CMD_SET_GENERAL_OUT)
        self.assertEqual(pkt[2], 0xFF)
        self.assertEqual(pkt[3], 0xFF)
        self.assertEqual(pkt[4], 0xC0)
        self.assertEqual(pkt[5:], b"\x00" * (OUTPUT_REPORT_SIZE - 5))

    def test_encode_led_individual_channels(self) -> None:
        expected_map = [
            (2, 7),
            (2, 4),
            (2, 6),
            (2, 3),
            (2, 5),
            (2, 2),
            (2, 1),
            (2, 0),
            (3, 7),
            (3, 6),
            (3, 5),
            (3, 4),
            (3, 3),
            (3, 2),
            (3, 1),
            (3, 0),
            (4, 7),
            (4, 6),
        ]
        for ch, (byte_idx, bit_pos) in enumerate(expected_map):
            with self.subTest(channel=ch):
                channels = [0] * LED_CHANNEL_COUNT
                channels[ch] = 1
                pkt = encode_led_report(channels)
                self.assertEqual(len(pkt), OUTPUT_REPORT_SIZE)
                self.assertEqual(pkt[0], 0x10)
                self.assertEqual(pkt[1], 0x04)
                for b_idx in (2, 3, 4):
                    expected_val = (1 << bit_pos) if b_idx == byte_idx else 0
                    self.assertEqual(pkt[b_idx], expected_val)

    def test_encode_led_invalid_length(self) -> None:
        with self.assertRaises(ValueError):
            encode_led_report([0] * 17)
        with self.assertRaises(ValueError):
            encode_led_report([0] * 19)


@unittest.skipUnless(sys.platform == "win32", "Windows-only Win32 HID backend")
class TestWinHidBackend(unittest.TestCase):
    def test_enumerate_hid_devices_smoke(self) -> None:
        from tools.win_hid import HidDeviceInfo, enumerate_hid_devices

        devices = enumerate_hid_devices()
        self.assertIsInstance(devices, list)
        for dev in devices:
            self.assertIsInstance(dev, HidDeviceInfo)
            self.assertTrue(dev.path)


if __name__ == "__main__":
    unittest.main()
