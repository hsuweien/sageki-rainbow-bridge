"""PC Mageki TCP/UDP bridge and simulator for testing SaGEKI over LAN or ADB.

Usage examples:
  # 1. Automated handshake + lever sweep + button pulse simulation (TCP server)
  python -m tools.mageki_bridge_pc --mode tcp --host 0.0.0.0 --port 4354 --simulate

  # 2. Live Rainbow-ONGEKI-2 USB HID -> Mageki bridge (requires `pip install hid`)
  python -m tools.mageki_bridge_pc --mode tcp --host 0.0.0.0 --port 4354 --hid
"""

from __future__ import annotations

import argparse
from collections.abc import Callable, Sequence
import math
from pathlib import Path
import random
import socket
import sys
import threading
import time

_PROJECT_ROOT = str(Path(__file__).resolve().parent.parent)
if _PROJECT_ROOT not in sys.path:
    sys.path.insert(0, _PROJECT_ROOT)

from tools.mageki_protocol import (
    DEFAULT_LEVER_DEADBAND,
    DEFAULT_MAGEKI_PORT,
    GameFrame,
    HelloFrame,
    MagekiButton,
    SetLedFrame,
    SetLeverFrame,
    diff_io4_with_hysteresis,
    encode_button_status,
    encode_hello,
    encode_move_lever,
    encode_request_values,
    encode_scan_aime_bcd,
    encode_scan_idle,
    parse_aime_access_code,
    try_decode_game_frame,
)
from tools.rainbow_io4 import (
    INPUT_REPORT_ID,
    PID,
    VID,
    OpButtons,
    RainbowIo4State,
    encode_led_report,
    parse_input_report,
)


FrameCallback = Callable[[GameFrame], None]


class MagekiUdpClient:
    """Mageki UDP client: sends Hello heartbeats to SaGEKI and receives SetLed/SetLever."""

    def __init__(
        self,
        host: str,
        port: int = DEFAULT_MAGEKI_PORT,
        *,
        on_frame: FrameCallback | None = None,
        heartbeat_interval: float = 0.4,
        disconnect_timeout: float = 1.5,
    ) -> None:
        self.host = host
        self.port = port
        self.on_frame = on_frame
        self.heartbeat_interval = heartbeat_interval
        self.disconnect_timeout = disconnect_timeout

        self._sock: socket.socket | None = None
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._rx_thread: threading.Thread | None = None
        self._hb_thread: threading.Thread | None = None
        self._token = random.randint(1, 254)
        self._last_rx = 0.0
        self.connected = False
        self.connected_event = threading.Event()

    def start(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.settimeout(0.25)
        self._sock = sock
        self._stop.clear()
        self._rx_thread = threading.Thread(target=self._rx_loop, name="MagekiUdpRx", daemon=True)
        self._hb_thread = threading.Thread(target=self._hb_loop, name="MagekiUdpHb", daemon=True)
        self._rx_thread.start()
        self._hb_thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._sock is not None:
            try:
                self._sock.close()
            except OSError:
                pass
        if self._rx_thread is not None:
            self._rx_thread.join(timeout=1.0)
        if self._hb_thread is not None:
            self._hb_thread.join(timeout=1.0)
        self.connected = False
        self.connected_event.clear()

    def send_frame(self, payload: bytes, *, allow_unconnected: bool = False) -> None:
        if not allow_unconnected and not self.connected:
            return
        with self._lock:
            if self._sock is None:
                return
            try:
                self._sock.sendto(payload, (self.host, self.port))
            except OSError:
                pass

    def send_frames(self, frames: Sequence[bytes]) -> None:
        if not frames or not self.connected:
            return
        with self._lock:
            sock = self._sock
            if sock is None:
                return
            for payload in frames:
                try:
                    sock.sendto(payload, (self.host, self.port))
                except OSError:
                    break

    def _hb_loop(self) -> None:
        while not self._stop.is_set():
            self.send_frame(encode_hello(self._token), allow_unconnected=True)
            if self.connected and (time.monotonic() - self._last_rx) > self.disconnect_timeout:
                self.connected = False
                self.connected_event.clear()
            self._stop.wait(self.heartbeat_interval)

    def _rx_loop(self) -> None:
        while not self._stop.is_set():
            sock = self._sock
            if sock is None:
                break
            try:
                data, _ = sock.recvfrom(4096)
            except socket.timeout:
                continue
            except OSError:
                break

            try:
                decoded = try_decode_game_frame(data)
            except ValueError:
                continue
            if decoded is None:
                continue

            frame, _ = decoded
            self._last_rx = time.monotonic()
            if isinstance(frame, HelloFrame) and frame.token == self._token:
                if not self.connected:
                    self.connected = True
                    self.connected_event.set()
                    self.send_frame(encode_request_values(), allow_unconnected=True)
            if self.on_frame is not None:
                self.on_frame(frame)


class MagekiTcpServer:
    """Mageki TCP server: accepts SaGEKI TCP client, exchanges Hello, streams inputs."""

    def __init__(
        self,
        host: str = "0.0.0.0",
        port: int = DEFAULT_MAGEKI_PORT,
        *,
        on_frame: FrameCallback | None = None,
        heartbeat_interval: float = 0.4,
        disconnect_timeout: float = 1.5,
    ) -> None:
        self.host = host
        self.port = port
        self.on_frame = on_frame
        self.heartbeat_interval = heartbeat_interval
        self.disconnect_timeout = disconnect_timeout

        self._server: socket.socket | None = None
        self._client: socket.socket | None = None
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._accept_thread: threading.Thread | None = None
        self._hb_thread: threading.Thread | None = None
        self._token = random.randint(1, 254)
        self._last_rx = 0.0
        self.bound_port: int = port
        self.connected = False
        self.connected_event = threading.Event()

    def start(self) -> None:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((self.host, self.port))
        srv.listen(1)
        srv.settimeout(0.25)
        self.bound_port = srv.getsockname()[1]
        self._server = srv
        self._stop.clear()
        self._accept_thread = threading.Thread(target=self._accept_loop, name="MagekiTcpAccept", daemon=True)
        self._hb_thread = threading.Thread(target=self._hb_loop, name="MagekiTcpHb", daemon=True)
        self._accept_thread.start()
        self._hb_thread.start()

    def stop(self) -> None:
        self._stop.set()
        self._drop_client()
        if self._server is not None:
            try:
                self._server.close()
            except OSError:
                pass
        if self._accept_thread is not None:
            self._accept_thread.join(timeout=1.0)
        if self._hb_thread is not None:
            self._hb_thread.join(timeout=1.0)

    def send_frame(self, payload: bytes, *, allow_unconnected: bool = False) -> None:
        if not allow_unconnected and not self.connected:
            return
        with self._lock:
            cli = self._client
            if cli is None:
                return
            try:
                cli.sendall(payload)
            except OSError:
                self._drop_client_locked()

    def send_frames(self, frames: Sequence[bytes]) -> None:
        if not frames or not self.connected:
            return
        combined = b"".join(frames)
        with self._lock:
            cli = self._client
            if cli is None:
                return
            try:
                cli.sendall(combined)
            except OSError:
                self._drop_client_locked()

    def _drop_client(self) -> None:
        with self._lock:
            self._drop_client_locked()

    def _drop_client_locked(self) -> None:
        if self._client is not None:
            try:
                self._client.close()
            except OSError:
                pass
            self._client = None
        self.connected = False
        self.connected_event.clear()

    def _hb_loop(self) -> None:
        while not self._stop.is_set():
            with self._lock:
                has_client = self._client is not None
            if has_client:
                self.send_frame(encode_hello(self._token), allow_unconnected=True)
                if self.connected and (time.monotonic() - self._last_rx) > self.disconnect_timeout:
                    self._drop_client()
            self._stop.wait(self.heartbeat_interval)

    def _accept_loop(self) -> None:
        while not self._stop.is_set():
            srv = self._server
            if srv is None:
                break
            try:
                cli, addr = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break

            cli.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            cli.settimeout(0.25)
            with self._lock:
                self._drop_client_locked()
                self._client = cli
                self._last_rx = time.monotonic()

            print(f"[MagekiTCP] Peer connected from {addr}")
            # Send initial Hello immediately so handshake completes without waiting 400ms
            self.send_frame(encode_hello(self._token), allow_unconnected=True)
            self._read_client(cli)

    def _read_client(self, cli: socket.socket) -> None:
        buf = bytearray()
        while not self._stop.is_set():
            try:
                chunk = cli.recv(1024)
            except socket.timeout:
                continue
            except OSError:
                break
            if not chunk:
                break

            buf.extend(chunk)
            self._last_rx = time.monotonic()
            while buf:
                try:
                    decoded = try_decode_game_frame(buf)
                except ValueError as exc:
                    print(f"[MagekiTCP] Protocol error, dropping byte: {exc}")
                    del buf[:1]
                    continue
                if decoded is None:
                    break
                frame, consumed = decoded
                del buf[:consumed]
                if isinstance(frame, HelloFrame) and frame.token == self._token:
                    if not self.connected:
                        self.connected = True
                        self.connected_event.set()
                        self.send_frame(encode_request_values(), allow_unconnected=True)
                if self.on_frame is not None:
                    self.on_frame(frame)

        self._drop_client()


def _format_led_summary(frame: SetLedFrame) -> str:
    groups = []
    names = ("L1", "L2", "L3", "R1", "R2", "R3")
    for idx, name in enumerate(names):
        r, g, b = frame.channels[idx * 3 : idx * 3 + 3]
        groups.append(f"{name}=({1 if r else 0},{1 if g else 0},{1 if b else 0})")
    return " ".join(groups)


def _run_simulation(transport: MagekiTcpServer | MagekiUdpClient) -> None:
    print("[SIM] NOTE: --simulate mode intentionally auto-presses L1..RM and sweeps the lever for connection testing.")
    print("[SIM] To play with your real Rainbow controller instead, use --hid.")
    print("[SIM] Waiting for SaGEKI Mageki handshake (press Ctrl+C to abort)...")
    while not transport.connected_event.wait(timeout=0.5):
        pass
    print("[SIM] Handshake OK! Running synthetic lever sweep + L1..R3 pulse test...")

    try:
        step = 0
        while True:
            lever = int(28000 * math.sin(step * 0.15))
            transport.send_frame(encode_move_lever(lever))
            if step % 15 == 0:
                btn = MagekiButton((step // 15) % 10)
                transport.send_frame(encode_button_status(btn, True))
                time.sleep(0.08)
                transport.send_frame(encode_button_status(btn, False))
            step += 1
            time.sleep(0.016)
    except KeyboardInterrupt:
        print("\n[SIM] Stopped.")


def _is_kbd_interface(path_val: object, usage_page: int = 0, usage: int = 0) -> bool:
    if usage_page == 0x01 and usage == 0x06:
        return True
    if isinstance(path_val, bytes):
        return path_val.lower().endswith(b"\\kbd")
    return str(path_val).lower().endswith("\\kbd")


def _open_rainbow_hid():
    if sys.platform == "win32":
        from tools.win_hid import WinHidDevice, enumerate_hid_devices

        all_devs = enumerate_hid_devices(VID, PID)
        candidates = [
            d for d in all_devs if not _is_kbd_interface(d.path, d.usage_page, d.usage)
        ]
        if not candidates:
            details = "\n".join(
                f"  - path={d.path} usage_page=0x{d.usage_page:04X} usage=0x{d.usage:04X} "
                f"in={d.input_report_length} out={d.output_report_length}"
                for d in all_devs
            )
            extra = f"\nDiscovered interfaces for 0x{VID:04X}:0x{PID:04X}:\n{details}" if details else ""
            raise RuntimeError(
                f"No Rainbow IO4 HID interface found (VID=0x{VID:04X}, PID=0x{PID:04X})."
                f" Ensure Rainbow is in IO4 mode and plugged in.{extra}"
            )

        target = candidates[0]
        dev = WinHidDevice(target.path)
        print(
            f"[HID] Opening {target.product_string or 'Rainbow IO4'} "
            f"(in={dev.input_report_length}B, out={dev.output_report_length}B, "
            f"writable={dev.writable}) path={target.path}"
        )
        return dev

    try:
        import hid  # type: ignore[import-not-found]
    except ImportError as exc:
        raise RuntimeError(f"Failed to import 'hid' ({exc}). Use --simulate or Windows built-in backend.") from exc

    candidates = [d for d in hid.enumerate(VID, PID) if not _is_kbd_interface(d.get("path", b""))]
    if not candidates:
        raise RuntimeError(f"No Rainbow IO4 HID interface found (VID=0x{VID:04X}, PID=0x{PID:04X}).")

    target = candidates[0]
    print(f"[HID] Opening {target.get('product_string', 'Rainbow IO4')} path={target.get('path')}")
    return hid.Device(path=target["path"])


def _run_dump() -> None:
    dev = _open_rainbow_hid()
    print("[DUMP] Reading raw HID reports (press Ctrl+C to stop). Prints on every byte change...")
    last_raw: bytes | None = None
    try:
        while True:
            raw = bytes(dev.read(64, timeout=50))
            if not raw or raw == last_raw:
                continue
            last_raw = raw
            head = raw[:5].hex(" ")
            btns = raw[28:36].hex(" ")
            if len(raw) >= 33:
                decoded = parse_input_report(raw, strict=False)
                print(
                    f"[DUMP] len={len(raw)} b[0..4]=[{head}] b[28..35]=[{btns}] | "
                    f"lever={decoded.lever} op={decoded.op_buttons!r} "
                    f"left={decoded.left_buttons!r} right={decoded.right_buttons!r}"
                )
            else:
                print(f"[DUMP] len={len(raw)} b[0..4]=[{head}] data={raw.hex(' ')}")
    except KeyboardInterrupt:
        print("\n[DUMP] Stopped.")
    finally:
        dev.close()


def _poll_console_enter() -> bool:
    if sys.platform != "win32":
        return False
    import msvcrt

    triggered = False
    while msvcrt.kbhit():
        ch = msvcrt.getwch()
        if ch in ("\r", "\n"):
            triggered = True
    return triggered


def _card_button_pressed(op_buttons: OpButtons, card_button: str) -> bool:
    if card_button == "coin":
        return bool(op_buttons & OpButtons.COIN)
    if card_button == "service":
        return bool(op_buttons & OpButtons.SERVICE)
    if card_button == "both":
        return bool(op_buttons & (OpButtons.COIN | OpButtons.SERVICE))
    return False


class HidLedWriter:
    """Coalescing async HID LED writer so slow USB writes never block Mageki RX."""

    def __init__(self, dev) -> None:
        self._dev = dev
        self._lock = threading.Lock()
        self._event = threading.Event()
        self._latest: bytes | None = None
        self._stop = False
        self._warned = False
        self._thread = threading.Thread(target=self._run, name="HidLedWriter", daemon=True)
        self._thread.start()

    def enqueue(self, report: bytes) -> None:
        with self._lock:
            self._latest = report
        self._event.set()

    def stop(self) -> None:
        self._stop = True
        self._event.set()
        self._thread.join(timeout=0.5)

    def _run(self) -> None:
        while not self._stop:
            self._event.wait(0.25)
            self._event.clear()
            while not self._stop:
                with self._lock:
                    payload = self._latest
                    self._latest = None
                if payload is None:
                    break
                try:
                    self._dev.write(payload)
                except OSError as exc:
                    if not self._warned:
                        self._warned = True
                        print(f"[HID] LED write warning: {exc}")


def _run_hid_bridge(
    transport: MagekiTcpServer | MagekiUdpClient,
    *,
    invert_lever: bool,
    aime_bcd: bytes | None,
    card_button: str,
    lever_deadband: int,
) -> None:
    dev = _open_rainbow_hid()
    led_writer = HidLedWriter(dev)

    def on_game_frame(frame: GameFrame) -> None:
        if isinstance(frame, SetLedFrame):
            led_writer.enqueue(encode_led_report(frame.channels))
        elif isinstance(frame, SetLeverFrame):
            print(f"[Mageki] SetLever={frame.lever}")

    transport.on_frame = on_game_frame
    prev_state: RainbowIo4State | None = None
    last_sent_lever: int | None = None
    was_connected = False
    printed_initial = False
    scan_enabled = aime_bcd is not None and card_button != "off"
    suppress_service = scan_enabled and card_button in ("service", "both")
    last_scan_active = False
    enter_scan_until = 0.0

    if scan_enabled:
        print(f"[HID] Card scan enabled: trigger={card_button.upper()} button or Enter key in console")
    elif card_button != "off":
        print("[HID] Tip: pass --aime-code <20 digits> to enable COIN/SERVICE/Enter card scanning.")

    print(f"[HID] Lever hysteresis deadband={lever_deadband}")
    print("[HID] Waiting for SaGEKI Mageki handshake (press Ctrl+C to stop)...")
    try:
        while True:
            is_connected = transport.connected
            if is_connected and not was_connected:
                print("[HID] SaGEKI Mageki handshake OK! Streaming controller input...")
                prev_state = None
                last_sent_lever = None
                last_scan_active = False
            was_connected = is_connected

            if scan_enabled and _poll_console_enter():
                enter_scan_until = time.monotonic() + 1.0

            raw = dev.read(64, timeout=50)
            curr: RainbowIo4State | None = None
            if raw and len(raw) >= 33 and raw[0] == INPUT_REPORT_ID:
                curr = parse_input_report(raw)
                if not printed_initial:
                    printed_initial = True
                    print(
                        f"[HID] Initial state: lever={curr.lever} op={curr.op_buttons!r} "
                        f"left={curr.left_buttons!r} right={curr.right_buttons!r}"
                    )

            if is_connected:
                if curr is not None:
                    frames, last_sent_lever = diff_io4_with_hysteresis(
                        prev_state,
                        curr,
                        last_sent_lever,
                        invert_lever=invert_lever,
                        suppress_service=suppress_service,
                        lever_deadband=lever_deadband,
                    )
                    if frames:
                        transport.send_frames(frames)
                    prev_state = curr

                if scan_enabled and aime_bcd is not None:
                    btn_pressed = (
                        _card_button_pressed(curr.op_buttons, card_button)
                        if curr is not None
                        else _card_button_pressed(prev_state.op_buttons, card_button)
                        if prev_state is not None
                        else False
                    )
                    active_scan = btn_pressed or (time.monotonic() < enter_scan_until)
                    if active_scan != last_scan_active:
                        if active_scan:
                            transport.send_frame(encode_scan_aime_bcd(aime_bcd))
                            print("[HID] Aime Scan: ON")
                        else:
                            transport.send_frame(encode_scan_idle())
                            print("[HID] Aime Scan: OFF")
                        last_scan_active = active_scan
    except KeyboardInterrupt:
        print("\n[HID] Stopped.")
    finally:
        led_writer.stop()
        dev.close()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="PC Mageki TCP/UDP bridge and simulator for SaGEKI")
    parser.add_argument("--mode", choices=("tcp", "udp"), default="tcp", help="Mageki transport mode")
    parser.add_argument("--host", default="127.0.0.1", help="Bind host (tcp) or target SaGEKI IP (udp)")
    parser.add_argument("--port", type=int, default=DEFAULT_MAGEKI_PORT, help="Mageki port (default: 4354)")
    mode_group = parser.add_mutually_exclusive_group(required=True)
    mode_group.add_argument("--simulate", action="store_true", help="Send synthetic lever sweep and button pulses")
    mode_group.add_argument("--hid", action="store_true", help="Bridge live Rainbow IO4 USB HID device")
    mode_group.add_argument("--dump", action="store_true", help="Dump raw Rainbow IO4 HID reports locally (no network)")
    parser.add_argument("--invert-lever", action="store_true", help="Invert lever polarity")
    parser.add_argument(
        "--lever-deadband",
        type=int,
        default=DEFAULT_LEVER_DEADBAND,
        help=f"Minimum lever delta before sending MoveLever (0=disable, default={DEFAULT_LEVER_DEADBAND})",
    )
    parser.add_argument(
        "--aime-code",
        default="",
        help="20-digit Aime access code to send on COIN/SERVICE/Enter in --hid mode",
    )
    parser.add_argument(
        "--card-button",
        choices=("both", "coin", "service", "off"),
        default="both",
        help="Controller button mapped to Aime scan (default: both)",
    )
    args = parser.parse_args(argv)

    aime_bcd: bytes | None = None
    if args.aime_code.strip():
        try:
            aime_bcd = parse_aime_access_code(args.aime_code)
        except ValueError as exc:
            parser.error(str(exc))

    if args.dump:
        try:
            _run_dump()
            return 0
        except RuntimeError as exc:
            print(f"Error: {exc}", file=sys.stderr)
            return 1

    def log_frame(frame: GameFrame) -> None:
        if isinstance(frame, SetLedFrame):
            print(f"[Mageki RX] SetLed: {_format_led_summary(frame)}")
        elif isinstance(frame, SetLeverFrame):
            print(f"[Mageki RX] SetLever: {frame.lever}")

    transport: MagekiTcpServer | MagekiUdpClient
    if args.mode == "tcp":
        transport = MagekiTcpServer(host=args.host, port=args.port, on_frame=log_frame)
    else:
        transport = MagekiUdpClient(host=args.host, port=args.port, on_frame=log_frame)

    transport.start()
    print(f"[Mageki] Started mode={args.mode.upper()} host={args.host} port={args.port}")
    try:
        if args.simulate:
            _run_simulation(transport)
        else:
            _run_hid_bridge(
                transport,
                invert_lever=args.invert_lever,
                aime_bcd=aime_bcd,
                card_button=args.card_button,
                lever_deadband=max(0, args.lever_deadband),
            )
    except RuntimeError as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1
    finally:
        transport.stop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
