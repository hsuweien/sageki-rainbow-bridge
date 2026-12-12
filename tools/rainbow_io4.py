"""Rainbow-ONGEKI-2 (IO4 modded firmware) USB HID report codec."""

from __future__ import annotations

from dataclasses import dataclass
from enum import IntFlag
import struct
from typing import Sequence

VID = 0x0CA3
PID = 0x0021

INPUT_REPORT_ID = 0x01
INPUT_REPORT_SIZE = 63
MIN_INPUT_REPORT_SIZE = 33

OUTPUT_REPORT_ID = 0x10
IO4_CMD_SET_GENERAL_OUT = 0x04
OUTPUT_REPORT_SIZE = 63
LED_CHANNEL_COUNT = 18


class OpButtons(IntFlag):
    """Operator button bitmask matching segatools mu3_io_get_opbtns."""

    NONE = 0
    TEST = 0x01
    SERVICE = 0x02
    COIN = 0x04


class GameButtons(IntFlag):
    """Player side game button bitmask matching segatools mu3_io_get_gamebtns."""

    NONE = 0
    A = 0x01
    B = 0x02
    C = 0x04
    SIDE = 0x08
    MENU = 0x10


@dataclass(frozen=True)
class RainbowIo4State:
    """Decoded state from a Rainbow IO4 HID input report."""

    raw_lever: int
    lever: int
    op_buttons: OpButtons
    left_buttons: GameButtons
    right_buttons: GameButtons


# (byte_index, mask, active_low, flag)
_OP_BUTTON_MAP: tuple[tuple[int, int, bool, OpButtons], ...] = (
    (30, 0x02, False, OpButtons.TEST),
    (29, 0x40, False, OpButtons.SERVICE),
    (32, 0x02, False, OpButtons.COIN),
)

_LEFT_BUTTON_MAP: tuple[tuple[int, int, bool, GameButtons], ...] = (
    (29, 0x01, False, GameButtons.A),
    (29, 0x20, False, GameButtons.B),
    (29, 0x10, False, GameButtons.C),
    (32, 0x80, True, GameButtons.SIDE),
    (32, 0x40, False, GameButtons.MENU),
)

_RIGHT_BUTTON_MAP: tuple[tuple[int, int, bool, GameButtons], ...] = (
    (29, 0x02, False, GameButtons.A),
    (31, 0x01, False, GameButtons.B),
    (30, 0x80, False, GameButtons.C),
    (30, 0x40, True, GameButtons.SIDE),
    (30, 0x20, False, GameButtons.MENU),
)

# Exact 18-channel bit layout from rainbow-mu3io.dll (RVA 0x2950..0x2ae0)
_LED_CHANNEL_MAP: tuple[tuple[int, int], ...] = (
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
)


def convert_raw_lever(raw_lever: int) -> int:
    """Convert unsigned 16-bit IO4 lever value to segatools signed int16."""
    val = (0x8000 - (raw_lever & 0xFFFF)) & 0xFFFF
    return val - 0x10000 if val >= 0x8000 else val


def _decode_flags(
    report: bytes | bytearray,
    mapping: tuple[tuple[int, int, bool, OpButtons | GameButtons], ...],
    initial: OpButtons | GameButtons,
):
    result = initial
    for byte_idx, mask, active_low, flag in mapping:
        bit_set = (report[byte_idx] & mask) != 0
        pressed = (not bit_set) if active_low else bit_set
        if pressed:
            result |= flag
    return result


def parse_input_report(
    report: bytes | bytearray,
    *,
    strict: bool = True,
) -> RainbowIo4State:
    """Parse a Rainbow IO4 HID input report into button flags and lever position."""
    if len(report) < MIN_INPUT_REPORT_SIZE:
        raise ValueError(
            f"Input report too short: expected >= {MIN_INPUT_REPORT_SIZE} bytes, got {len(report)}"
        )
    if strict and report[0] != INPUT_REPORT_ID:
        raise ValueError(
            f"Unexpected report ID: expected 0x{INPUT_REPORT_ID:02X}, got 0x{report[0]:02X}"
        )

    raw_lever = struct.unpack_from("<H", report, 1)[0]
    return RainbowIo4State(
        raw_lever=raw_lever,
        lever=convert_raw_lever(raw_lever),
        op_buttons=_decode_flags(report, _OP_BUTTON_MAP, OpButtons.NONE),
        left_buttons=_decode_flags(report, _LEFT_BUTTON_MAP, GameButtons.NONE),
        right_buttons=_decode_flags(report, _RIGHT_BUTTON_MAP, GameButtons.NONE),
    )


def encode_led_report(channels: Sequence[int]) -> bytes:
    """Encode 18 LED channel values (0 = off, non-zero = on) into a 63-byte IO4 HID output report."""
    if len(channels) != LED_CHANNEL_COUNT:
        raise ValueError(
            f"Expected {LED_CHANNEL_COUNT} LED channels, got {len(channels)}"
        )

    buf = bytearray(OUTPUT_REPORT_SIZE)
    buf[0] = OUTPUT_REPORT_ID
    buf[1] = IO4_CMD_SET_GENERAL_OUT

    for idx, value in enumerate(channels):
        if value:
            byte_idx, bit_pos = _LED_CHANNEL_MAP[idx]
            buf[byte_idx] |= 1 << bit_pos

    return bytes(buf)
