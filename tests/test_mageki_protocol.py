"""Unit and localhost TCP/UDP loopback integration tests for Mageki protocol."""

from __future__ import annotations

import socket
import threading
import time
import unittest

from tools.mageki_bridge_pc import MagekiTcpServer, MagekiUdpClient
from tools.mageki_protocol import (
    HelloFrame,
    MagekiButton,
    MessageType,
    SetLedFrame,
    SetLeverFrame,
    diff_io4_to_mageki_frames,
    diff_io4_with_hysteresis,
    encode_button_status,
    encode_hello,
    encode_move_lever,
    encode_request_values,
    encode_scan_aime_bcd,
    encode_scan_felica,
    encode_scan_idle,
    encode_service,
    encode_test,
    parse_aime_access_code,
    try_decode_game_frame,
)
from tools.rainbow_io4 import (
    GameButtons,
    OpButtons,
    RainbowIo4State,
    encode_led_report,
)


class TestMagekiCodec(unittest.TestCase):
    def test_upstream_encoders(self) -> None:
        self.assertEqual(encode_button_status(MagekiButton.L1, True), b"\x01\x00\x01")
        self.assertEqual(encode_button_status(MagekiButton.RM, False), b"\x01\x09\x00")
        with self.assertRaises(ValueError):
            encode_button_status(10, True)

        self.assertEqual(encode_move_lever(0), b"\x02\x00\x00")
        self.assertEqual(encode_move_lever(16384), b"\x02\x00\x40")
        self.assertEqual(encode_move_lever(-32768), b"\x02\x00\x80")
        self.assertEqual(encode_move_lever(32767), b"\x02\xff\x7f")

        self.assertEqual(encode_scan_idle(), b"\x03\x00")
        self.assertEqual(encode_scan_aime_bcd(b"\x01" * 10), b"\x03\x01" + b"\x01" * 10)
        self.assertEqual(encode_scan_felica(b"\xaa" * 18), b"\x03\x02" + b"\xaa" * 18)
        with self.assertRaises(ValueError):
            encode_scan_aime_bcd(b"\x01" * 9)
        with self.assertRaises(ValueError):
            encode_scan_felica(b"\xaa" * 17)

        bcd = parse_aime_access_code("0123 4567-8901 2345 6789")
        self.assertEqual(bcd, bytes.fromhex("01234567890123456789"))
        self.assertEqual(
            encode_scan_aime_bcd(bcd),
            bytes.fromhex("030101234567890123456789"),
        )
        for bad_code in ("123", "0123456789012345678A", "012345678901234567890"):
            with self.assertRaises(ValueError):
                parse_aime_access_code(bad_code)

        self.assertEqual(encode_test(True), b"\x04\x01")
        self.assertEqual(encode_test(False), b"\x04\x00")
        self.assertEqual(encode_service(True), b"\x05\x01")
        self.assertEqual(encode_request_values(), b"\x06")
        self.assertEqual(encode_hello(0x5A), b"\xff\x5a")

    def test_decode_game_frames_and_partials(self) -> None:
        self.assertIsNone(try_decode_game_frame(b""))
        self.assertIsNone(try_decode_game_frame(b"\x14" + b"\x01" * 17))
        self.assertIsNone(try_decode_game_frame(b"\x15\x00"))
        self.assertIsNone(try_decode_game_frame(b"\xff"))

        led_payload = bytes([MessageType.SET_LED]) + bytes(range(18))
        frame, consumed = try_decode_game_frame(led_payload)  # type: ignore[misc]
        self.assertEqual(consumed, 19)
        self.assertEqual(frame, SetLedFrame(channels=tuple(range(18))))

        # Concatenated TCP frames: SetLever + Hello
        stream = b"\x15\x00\xc0\xff\x2a"
        f1, n1 = try_decode_game_frame(stream)  # type: ignore[misc]
        self.assertEqual(n1, 3)
        self.assertEqual(f1, SetLeverFrame(lever=-16384))
        f2, n2 = try_decode_game_frame(stream[n1:])  # type: ignore[misc]
        self.assertEqual(n2, 2)
        self.assertEqual(f2, HelloFrame(token=0x2A))

        with self.assertRaises(ValueError):
            try_decode_game_frame(b"\x7f\x00")

    def test_diff_io4_to_mageki_frames_and_led_integration(self) -> None:
        s0 = RainbowIo4State(
            raw_lever=0x8000,
            lever=0,
            op_buttons=OpButtons.NONE,
            left_buttons=GameButtons.NONE,
            right_buttons=GameButtons.NONE,
        )
        initial = diff_io4_to_mageki_frames(None, s0)
        # 10 ButtonStatus + 1 MoveLever + 1 Test + 1 Service = 13 frames
        self.assertEqual(len(initial), 13)
        self.assertEqual(diff_io4_to_mageki_frames(s0, s0), [])

        s1 = RainbowIo4State(
            raw_lever=0x4000,
            lever=16384,
            op_buttons=OpButtons.TEST | OpButtons.SERVICE,
            left_buttons=GameButtons.A | GameButtons.SIDE,
            right_buttons=GameButtons.C | GameButtons.MENU,
        )
        diff = diff_io4_to_mageki_frames(s0, s1)
        self.assertEqual(
            diff,
            [
                encode_button_status(MagekiButton.L1, True),
                encode_button_status(MagekiButton.LS, True),
                encode_button_status(MagekiButton.R3, True),
                encode_button_status(MagekiButton.RM, True),
                encode_move_lever(16384),
                encode_test(True),
                encode_service(True),
            ],
        )

        diff_suppressed = diff_io4_to_mageki_frames(s0, s1, suppress_service=True)
        self.assertNotIn(encode_service(True), diff_suppressed)
        self.assertIn(encode_test(True), diff_suppressed)
        self.assertIn(encode_button_status(MagekiButton.L1, True), diff_suppressed)

        # Hysteresis deadband suppresses small lever jitter (< 96) without losing travel
        frames0, last_sent = diff_io4_with_hysteresis(None, s0, None, lever_deadband=96)
        self.assertEqual(last_sent, 0)
        self.assertIn(encode_move_lever(0), frames0)

        s_jit1 = RainbowIo4State(0x7FD8, 40, OpButtons.NONE, GameButtons.NONE, GameButtons.NONE)
        f_jit1, last_sent = diff_io4_with_hysteresis(s0, s_jit1, last_sent, lever_deadband=96)
        self.assertEqual(f_jit1, [])
        self.assertEqual(last_sent, 0)

        s_jit2 = RainbowIo4State(0x801E, -30, OpButtons.NONE, GameButtons.NONE, GameButtons.NONE)
        f_jit2, last_sent = diff_io4_with_hysteresis(s_jit1, s_jit2, last_sent, lever_deadband=96)
        self.assertEqual(f_jit2, [])
        self.assertEqual(last_sent, 0)

        s_move = RainbowIo4State(0x7F90, 112, OpButtons.NONE, GameButtons.NONE, GameButtons.NONE)
        f_move, last_sent = diff_io4_with_hysteresis(s_jit2, s_move, last_sent, lever_deadband=96)
        self.assertEqual(f_move, [encode_move_lever(112)])
        self.assertEqual(last_sent, 112)

        # End-to-end SetLedFrame -> Rainbow IO4 HID report
        decoded_led, _ = try_decode_game_frame(bytes([MessageType.SET_LED]) + bytes([1] + [0] * 17))  # type: ignore[misc]
        assert isinstance(decoded_led, SetLedFrame)
        hid_out = encode_led_report(decoded_led.channels)
        self.assertEqual(hid_out[0], 0x10)
        self.assertEqual(hid_out[1], 0x04)
        self.assertEqual(hid_out[2], 0x80)


class TestMagekiLoopbackIntegration(unittest.TestCase):
    def test_tcp_loopback_roundtrip(self) -> None:
        received_leds: list[SetLedFrame] = []
        server = MagekiTcpServer(
            host="127.0.0.1",
            port=0,
            on_frame=lambda f: received_leds.append(f) if isinstance(f, SetLedFrame) else None,
        )
        server.start()
        peer_received = bytearray()
        peer_done = threading.Event()

        def mock_sageki_client() -> None:
            with socket.create_connection(("127.0.0.1", server.bound_port), timeout=2.0) as sock:
                sock.settimeout(2.0)
                # 1. Expect Hello(2B) and echo it back
                hello = sock.recv(2)
                self.assertEqual(len(hello), 2)
                self.assertEqual(hello[0], MessageType.HELLO)
                sock.sendall(hello)

                # 2. Expect RequestValues(1B) and reply with SetLed(19B)
                req = sock.recv(1)
                self.assertEqual(req, b"\x06")
                sock.sendall(bytes([MessageType.SET_LED]) + bytes(range(1, 19)))

                # 3. Read ButtonStatus(3B) + MoveLever(3B)
                while len(peer_received) < 6:
                    chunk = sock.recv(64)
                    if not chunk:
                        break
                    peer_received.extend(chunk)
                peer_done.set()

        t = threading.Thread(target=mock_sageki_client, daemon=True)
        try:
            t.start()
            self.assertTrue(server.connected_event.wait(timeout=2.0))
            server.send_frames([
                encode_button_status(MagekiButton.L2, True),
                encode_move_lever(-1234),
            ])
            self.assertTrue(peer_done.wait(timeout=2.0))
            t.join(timeout=2.0)

            deadline = time.monotonic() + 1.0
            while not received_leds and time.monotonic() < deadline:
                time.sleep(0.01)

            self.assertEqual(bytes(peer_received[:6]), b"\x01\x01\x01\x02\x2e\xfb")
            self.assertEqual(len(received_leds), 1)
            self.assertEqual(received_leds[0].channels, tuple(range(1, 19)))
        finally:
            server.stop()

    def test_udp_loopback_roundtrip(self) -> None:
        received_leds: list[SetLedFrame] = []
        peer_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        peer_sock.bind(("127.0.0.1", 0))
        peer_sock.settimeout(2.0)
        port = peer_sock.getsockname()[1]

        client = MagekiUdpClient(
            host="127.0.0.1",
            port=port,
            on_frame=lambda f: received_leds.append(f) if isinstance(f, SetLedFrame) else None,
            heartbeat_interval=0.1,
        )
        peer_packets: list[bytes] = []
        peer_done = threading.Event()

        def mock_sageki_udp_server() -> None:
            try:
                hello, addr = peer_sock.recvfrom(1024)
                peer_sock.sendto(hello, addr)
                req, _ = peer_sock.recvfrom(1024)
                peer_packets.append(req)
                peer_sock.sendto(bytes([MessageType.SET_LED]) + bytes([255] * 18), addr)
                while len(peer_packets) < 3:
                    pkt, _ = peer_sock.recvfrom(1024)
                    if pkt[0] != MessageType.HELLO:
                        peer_packets.append(pkt)
                peer_done.set()
            finally:
                peer_sock.close()

        t = threading.Thread(target=mock_sageki_udp_server, daemon=True)
        try:
            t.start()
            client.start()
            self.assertTrue(client.connected_event.wait(timeout=2.0))
            client.send_frame(encode_button_status(MagekiButton.R1, True))
            client.send_frame(encode_move_lever(4096))
            self.assertTrue(peer_done.wait(timeout=2.0))
            t.join(timeout=2.0)

            deadline = time.monotonic() + 1.0
            while not received_leds and time.monotonic() < deadline:
                time.sleep(0.01)

            self.assertEqual(peer_packets[0], b"\x06")
            self.assertEqual(peer_packets[1], b"\x01\x05\x01")
            self.assertEqual(peer_packets[2], b"\x02\x00\x10")
            self.assertEqual(len(received_leds), 1)
            self.assertEqual(received_leds[0].channels, tuple([255] * 18))
        finally:
            client.stop()


if __name__ == "__main__":
    unittest.main()
