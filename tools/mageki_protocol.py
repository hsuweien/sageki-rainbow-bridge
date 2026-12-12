"""Mageki TCP/UDP wire protocol codec and Rainbow IO4 state diffing."""

from __future__ import annotations

from dataclasses import dataclass
from enum import IntEnum
import struct

from tools.rainbow_io4 import GameButtons, OpButtons, RainbowIo4State

DEFAULT_MAGEKI_PORT = 4354
MAGEKI_LED_CHANNEL_COUNT = 18
MAGEKI_BUTTON_COUNT = 10
DEFAULT_LEVER_DEADBAND = 96


class MessageType(IntEnum):
    """Mageki protocol opcodes shared by TCP and UDP transports."""

    BUTTON_STATUS = 1
    MOVE_LEVER = 2
    SCAN = 3
    TEST = 4
    SERVICE = 5
    REQUEST_VALUES = 6
    SET_LED = 20
    SET_LEVER = 21
    HELLO = 255


class MagekiButton(IntEnum):
    """Button index ordering expected by Mageki ButtonStatusMessage."""

    L1 = 0
    L2 = 1
    L3 = 2
    LS = 3
    LM = 4
    R1 = 5
    R2 = 6
    R3 = 7
    RS = 8
    RM = 9


@dataclass(frozen=True)
class SetLedFrame:
    """Game -> controller 18-channel LED update (6 buttons x RGB)."""

    channels: tuple[int, ...]


@dataclass(frozen=True)
class SetLeverFrame:
    """Game -> controller lever position update."""

    lever: int


@dataclass(frozen=True)
class HelloFrame:
    """Heartbeat / handshake echo frame."""

    token: int


GameFrame = SetLedFrame | SetLeverFrame | HelloFrame


def _clamp_int16(value: int) -> int:
    if value < -32768:
        return -32768
    if value > 32767:
        return 32767
    return value


def encode_button_status(button: MagekiButton | int, pressed: bool | int) -> bytes:
    """Encode a 3-byte ButtonStatus frame."""
    idx = int(button)
    if not 0 <= idx < MAGEKI_BUTTON_COUNT:
        raise ValueError(f"Button index out of range 0..9: {idx}")
    val = 1 if pressed else 0
    return bytes((MessageType.BUTTON_STATUS, idx, val))


def encode_move_lever(lever: int) -> bytes:
    """Encode a 3-byte MoveLever frame (signed int16 little-endian)."""
    return struct.pack("<Bh", MessageType.MOVE_LEVER, _clamp_int16(lever))


def encode_scan_idle() -> bytes:
    """Encode a 2-byte idle Scan frame (no card present)."""
    return bytes((MessageType.SCAN, 0))


def parse_aime_access_code(code: str) -> bytes:
    """Parse a 20-digit Aime access code (spaces/dashes allowed) into 10 BCD bytes."""
    digits = "".join(ch for ch in code if ch not in " -\t\r\n")
    if len(digits) != 20 or not digits.isascii() or not digits.isdigit():
        raise ValueError(
            f"Aime access code must contain exactly 20 decimal digits (got {len(digits)} chars)"
        )
    return bytes(int(digits[i : i + 2], 16) for i in range(0, 20, 2))


def encode_scan_aime_bcd(bcd_access_code: bytes | bytearray) -> bytes:
    """Encode a 12-byte Scan frame with a 10-byte BCD Aime access code."""
    if len(bcd_access_code) != 10:
        raise ValueError(f"Expected 10-byte BCD access code, got {len(bcd_access_code)}")
    return bytes((MessageType.SCAN, 1)) + bytes(bcd_access_code)


def encode_scan_felica(felica_payload: bytes | bytearray) -> bytes:
    """Encode a 20-byte Scan frame with 18-byte FeliCa IDm+PMm+SystemCode."""
    if len(felica_payload) != 18:
        raise ValueError(f"Expected 18-byte FeliCa payload, got {len(felica_payload)}")
    return bytes((MessageType.SCAN, 2)) + bytes(felica_payload)


def encode_test(pressed: bool | int) -> bytes:
    """Encode a 2-byte Test switch frame."""
    return bytes((MessageType.TEST, 1 if pressed else 0))


def encode_service(pressed: bool | int) -> bytes:
    """Encode a 2-byte Service switch frame."""
    return bytes((MessageType.SERVICE, 1 if pressed else 0))


def encode_request_values() -> bytes:
    """Encode a 1-byte RequestValues frame."""
    return bytes((MessageType.REQUEST_VALUES,))


def encode_hello(token: int) -> bytes:
    """Encode a 2-byte Hello heartbeat frame."""
    return bytes((MessageType.HELLO, token & 0xFF))


def try_decode_game_frame(buf: bytes | bytearray | memoryview) -> tuple[GameFrame, int] | None:
    """Decode one game -> controller frame from a buffer.

    Returns (frame, bytes_consumed), or None if more bytes are needed.
    Raises ValueError on an unknown opcode.
    """
    if len(buf) == 0:
        return None

    opcode = buf[0]
    if opcode == MessageType.SET_LED:
        if len(buf) < 1 + MAGEKI_LED_CHANNEL_COUNT:
            return None
        channels = tuple(int(b) for b in buf[1 : 1 + MAGEKI_LED_CHANNEL_COUNT])
        return SetLedFrame(channels=channels), 1 + MAGEKI_LED_CHANNEL_COUNT

    if opcode == MessageType.SET_LEVER:
        if len(buf) < 3:
            return None
        (lever,) = struct.unpack_from("<h", buf, 1)
        return SetLeverFrame(lever=lever), 3

    if opcode == MessageType.HELLO:
        if len(buf) < 2:
            return None
        return HelloFrame(token=int(buf[1])), 2

    raise ValueError(f"Unknown Mageki downstream opcode: 0x{opcode:02X}")


def io4_to_mageki_buttons(state: RainbowIo4State) -> tuple[int, ...]:
    """Convert RainbowIo4State left/right game buttons to 10 Mageki button states."""
    left = state.left_buttons
    right = state.right_buttons
    return (
        1 if (left & GameButtons.A) else 0,
        1 if (left & GameButtons.B) else 0,
        1 if (left & GameButtons.C) else 0,
        1 if (left & GameButtons.SIDE) else 0,
        1 if (left & GameButtons.MENU) else 0,
        1 if (right & GameButtons.A) else 0,
        1 if (right & GameButtons.B) else 0,
        1 if (right & GameButtons.C) else 0,
        1 if (right & GameButtons.SIDE) else 0,
        1 if (right & GameButtons.MENU) else 0,
    )


def _lever_value(state: RainbowIo4State, *, invert_lever: bool) -> int:
    if not invert_lever:
        return state.lever
    if state.lever == -32768:
        return 32767
    return -state.lever


def diff_io4_with_hysteresis(
    prev: RainbowIo4State | None,
    curr: RainbowIo4State,
    last_sent_lever: int | None,
    *,
    invert_lever: bool = False,
    suppress_service: bool = False,
    lever_deadband: int = DEFAULT_LEVER_DEADBAND,
) -> tuple[list[bytes], int]:
    """Produce Mageki upstream frames with hysteresis deadband on the analog lever."""
    frames: list[bytes] = []
    curr_buttons = io4_to_mageki_buttons(curr)
    prev_buttons = io4_to_mageki_buttons(prev) if prev is not None else None

    for idx, val in enumerate(curr_buttons):
        if prev_buttons is None or val != prev_buttons[idx]:
            frames.append(encode_button_status(idx, val))

    curr_lever = _lever_value(curr, invert_lever=invert_lever)
    if (
        last_sent_lever is None
        or lever_deadband <= 0
        or abs(curr_lever - last_sent_lever) >= lever_deadband
    ):
        if last_sent_lever is None or curr_lever != last_sent_lever:
            frames.append(encode_move_lever(curr_lever))
        new_last_sent_lever = curr_lever
    else:
        new_last_sent_lever = last_sent_lever

    curr_test = bool(curr.op_buttons & OpButtons.TEST)
    prev_test = bool(prev.op_buttons & OpButtons.TEST) if prev is not None else None
    if prev_test is None or curr_test != prev_test:
        frames.append(encode_test(curr_test))

    if not suppress_service:
        curr_service = bool(curr.op_buttons & OpButtons.SERVICE)
        prev_service = bool(prev.op_buttons & OpButtons.SERVICE) if prev is not None else None
        if prev_service is None or curr_service != prev_service:
            frames.append(encode_service(curr_service))

    return frames, new_last_sent_lever


def diff_io4_to_mageki_frames(
    prev: RainbowIo4State | None,
    curr: RainbowIo4State,
    *,
    invert_lever: bool = False,
    suppress_service: bool = False,
    last_sent_lever: int | None = None,
    lever_deadband: int = 0,
) -> list[bytes]:
    """Produce minimal Mageki upstream frames for a RainbowIo4State update."""
    effective_last = last_sent_lever
    if effective_last is None and prev is not None:
        effective_last = _lever_value(prev, invert_lever=invert_lever)
    frames, _ = diff_io4_with_hysteresis(
        prev,
        curr,
        effective_last,
        invert_lever=invert_lever,
        suppress_service=suppress_service,
        lever_deadband=lever_deadband,
    )
    return frames
