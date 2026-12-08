#!/usr/bin/env python3
"""
Zero-dependency, zero-copy dual-socket client & benchmark for AI Companion.

Connects to both parallel binary TCP servers simultaneously:
  - FrameStreamServer  (127.0.0.1:18791): raw RGBA_8888 frames (pull, ROI, or push)
  - InputControlServer (127.0.0.1:18792): 8-12B async tap/swipe/touch commands (TCP_NODELAY)

Optional: install numpy in Termux (`pip install numpy` or `pkg install python-numpy`)
for zero-copy `(H, W, 4)` RGBA views via `frame.as_numpy()`.

Examples:
  python fast_client.py info
  python fast_client.py bench --width 540 --seconds 5
  python fast_client.py bench --width 540 --mode push --seconds 5
  python fast_client.py bench --width 540 --tap 500 500
"""

from __future__ import annotations

import argparse
from contextlib import contextmanager
import socket
import struct
import sys
import threading
import time
from dataclasses import dataclass
from typing import Iterable, Iterator, Optional, Tuple

try:
    import numpy as np  # type: ignore
except ImportError:
    np = None

DEFAULT_HOST = "127.0.0.1"
DEFAULT_FRAME_PORT = 18791
DEFAULT_INPUT_PORT = 18792

# FrameStreamServer protocol (! = big-endian / network byte order)
HDR_STRUCT = struct.Struct("!BBHHHHHIIQQ")
HDR_SIZE = HDR_STRUCT.size  # 36 bytes

OP_GET_FRAME = 0x01
OP_GET_ROI = 0x02
OP_CONFIGURE = 0x03
OP_START_PUSH = 0x04
OP_RELEASE = 0x05
OP_INFO = 0x06
OP_STOP_PUSH = 0x07

REQ_GET_FRAME = struct.Struct("!BQH")
REQ_GET_ROI = struct.Struct("!BQHHHHH")
REQ_CONFIGURE = struct.Struct("!BHHI")
REQ_START_PUSH = struct.Struct("!BH")

FRAME_OK = 0
FRAME_UNCHANGED = 1
FRAME_NOT_GRANTED = 2
FRAME_ERROR = 3

FLAG_GRANTED = 0x01
FLAG_WARM = 0x02
IDLE_TIMEOUT_UNCHANGED = 0xFFFFFFFF

# InputControlServer protocol
OP_TAP = 0x01
OP_SWIPE = 0x02
OP_LONG_PRESS = 0x03
OP_MULTI_TAP = 0x04
OP_TOUCH_DOWN = 0x05
OP_TOUCH_MOVE = 0x06
OP_TOUCH_UP = 0x07
OP_KEY = 0x08
OP_PING = 0x09

INPUT_FLAG_ASYNC = 0x01
INPUT_FLAG_NO_ACK = 0x02

INPUT_OK = 0
INPUT_FAILED = 1
INPUT_NO_ACCESSIBILITY = 2
INPUT_BAD_CMD = 3

REQ_POINT_DUR = struct.Struct("!BBHHH")
REQ_SWIPE = struct.Struct("!BBHHHHH")
REQ_MULTI_HDR = struct.Struct("!BBHB")
REQ_POINT = struct.Struct("!HH")
REQ_KEY = struct.Struct("!BBB")

KEY_CODES = {
    "back": 1,
    "home": 2,
    "recents": 3,
    "overview": 3,
    "notifications": 4,
    "quick_settings": 5,
    "settings": 5,
    "power": 6,
}


def _recv_exact(
    sock: socket.socket,
    view: memoryview,
    *,
    allow_idle_timeout: bool = False,
    stop_event: Optional[threading.Event] = None,
    max_stall_s: float = 10.0,
) -> bool:
    """Read exactly len(view) bytes directly into a preallocated buffer.

    When `allow_idle_timeout=True`, returns False *only* if a socket timeout occurs
    before any byte is read (`offset == 0`). Once `offset > 0` (mid-header or
    mid-payload), timeouts retry in-place preserving `offset` so TCP framing
    can never desync.
    """
    total = len(view)
    offset = 0
    stall_start: Optional[float] = None
    while offset < total:
        if stop_event is not None and stop_event.is_set():
            raise ConnectionError("Reader stopped")
        try:
            n = sock.recv_into(view[offset:])
        except socket.timeout:
            if stop_event is not None and stop_event.is_set():
                raise ConnectionError("Reader stopped")
            if allow_idle_timeout and offset == 0:
                return False
            now = time.monotonic()
            if stall_start is None:
                stall_start = now
            elif now - stall_start >= max_stall_s:
                raise
            continue
        if n == 0:
            raise ConnectionError("Socket closed by peer")
        offset += n
        stall_start = None
    return True


@dataclass
class FrameInfo:
    status: int
    fmt: int
    width: int
    height: int
    native_width: int
    native_height: int
    flags: int
    row_stride: int
    payload_len: int
    seq: int
    timestamp_ns: int

    @property
    def granted(self) -> bool:
        return (self.flags & FLAG_GRANTED) != 0

    @property
    def warm(self) -> bool:
        return (self.flags & FLAG_WARM) != 0


@dataclass
class Frame:
    seq: int
    width: int
    height: int
    native_width: int
    native_height: int
    row_stride: int
    timestamp_ns: int
    received_ns: int
    data: memoryview

    def scale_to_native(self, fx: float, fy: float) -> Tuple[int, int]:
        """Map a coordinate in captured frame pixels to physical display tap coordinates."""
        tx = int(round(fx * self.native_width / max(self.width, 1)))
        ty = int(round(fy * self.native_height / max(self.height, 1)))
        return tx, ty

    def get_pixel_rgba(self, x: int, y: int) -> Tuple[int, int, int, int]:
        """Fast single-pixel RGBA lookup without numpy."""
        off = y * self.row_stride + x * 4
        return self.data[off], self.data[off + 1], self.data[off + 2], self.data[off + 3]

    def as_numpy(self):
        """Zero-copy (height, width, 4) uint8 RGBA numpy view stripping rowStride padding."""
        if np is None:
            raise RuntimeError("numpy is not installed")
        stride_px = self.row_stride // 4
        return np.frombuffer(self.data, dtype=np.uint8).reshape(self.height, stride_px, 4)[:, : self.width, :]


class FastCompanionClient:
    """Dual-socket low-latency client: independent TCP connections for frames and input."""

    def __init__(
        self,
        host: str = DEFAULT_HOST,
        frame_port: int = DEFAULT_FRAME_PORT,
        input_port: int = DEFAULT_INPUT_PORT,
        timeout: float = 5.0,
        recv_buffer_bytes: int = 4 * 1024 * 1024,
    ) -> None:
        self.host = host
        self.frame_port = frame_port
        self.input_port = input_port
        self.timeout = timeout
        self.recv_buffer_bytes = recv_buffer_bytes

        self._frame_sock: Optional[socket.socket] = None
        self._input_sock: Optional[socket.socket] = None
        self._input_lock = threading.Lock()

        # Preallocated buffers (triple-buffered slots with refcounts for zero-tear reader handoff)
        self._hdr_buf = bytearray(HDR_SIZE)
        self._hdr_view = memoryview(self._hdr_buf)
        self._ack_buf = bytearray(2)
        self._ack_view = memoryview(self._ack_buf)
        self._frame_bufs = [bytearray(), bytearray(), bytearray()]
        self._slot_refs = [0, 0, 0]
        self._latest_slot = -1
        self._buf_idx = 0

        # Background reader state
        self._reader_stop = threading.Event()
        self._reader_thread: Optional[threading.Thread] = None
        self._latest_lock = threading.Lock()
        self._latest_frame: Optional[Frame] = None
        self._reader_error: Optional[BaseException] = None

    def connect(self, frames: bool = True, inputs: bool = True) -> "FastCompanionClient":
        if frames and self._frame_sock is None:
            s = socket.create_connection((self.host, self.frame_port), timeout=self.timeout)
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            try:
                s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, self.recv_buffer_bytes)
            except OSError:
                pass
            self._frame_sock = s

        if inputs and self._input_sock is None:
            s = socket.create_connection((self.host, self.input_port), timeout=self.timeout)
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            self._input_sock = s

        return self

    def close(self) -> None:
        self.stop_reader_thread()
        for attr in ("_frame_sock", "_input_sock"):
            sock = getattr(self, attr)
            if sock is not None:
                try:
                    sock.close()
                except OSError:
                    pass
                setattr(self, attr, None)

    def __enter__(self) -> "FastCompanionClient":
        return self.connect()

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()

    # ─── Frame Channel (:18791) ────────────────────────────────

    def _require_frame_sock(self) -> socket.socket:
        if self._frame_sock is None:
            self.connect(frames=True, inputs=False)
        assert self._frame_sock is not None
        return self._frame_sock

    def _read_header(self, sock: socket.socket) -> FrameInfo:
        _recv_exact(sock, self._hdr_view, max_stall_s=self.timeout)
        return FrameInfo(*HDR_STRUCT.unpack(self._hdr_buf))

    def _read_header_idle(
        self, sock: socket.socket, stop_event: Optional[threading.Event] = None
    ) -> Optional[FrameInfo]:
        got = _recv_exact(
            sock,
            self._hdr_view,
            allow_idle_timeout=True,
            stop_event=stop_event,
            max_stall_s=self.timeout,
        )
        if not got:
            return None
        return FrameInfo(*HDR_STRUCT.unpack(self._hdr_buf))

    def _read_frame_payload(
        self,
        sock: socket.socket,
        info: FrameInfo,
        *,
        slot_override: Optional[int] = None,
        stop_event: Optional[threading.Event] = None,
    ) -> Frame:
        if slot_override is None:
            slot = self._buf_idx
            self._buf_idx = (self._buf_idx + 1) % len(self._frame_bufs)
        else:
            slot = slot_override

        if slot >= 0:
            buf = self._frame_bufs[slot]
            if len(buf) < info.payload_len:
                buf = bytearray(info.payload_len)
                self._frame_bufs[slot] = buf
        else:
            buf = bytearray(info.payload_len)

        view = memoryview(buf)[: info.payload_len]
        _recv_exact(sock, view, stop_event=stop_event, max_stall_s=self.timeout)
        return Frame(
            seq=info.seq,
            width=info.width,
            height=info.height,
            native_width=info.native_width,
            native_height=info.native_height,
            row_stride=info.row_stride,
            timestamp_ns=info.timestamp_ns,
            received_ns=time.perf_counter_ns(),
            data=view,
        )

    def info(self) -> FrameInfo:
        sock = self._require_frame_sock()
        sock.sendall(bytes((OP_INFO,)))
        return self._read_header(sock)

    def configure(
        self,
        width: int = 0,
        height: int = 0,
        idle_timeout_ms: Optional[int] = None,
    ) -> FrameInfo:
        """Set capture resolution (0 preserves aspect ratio / native) and idle auto-teardown ms."""
        sock = self._require_frame_sock()
        timeout_val = IDLE_TIMEOUT_UNCHANGED if idle_timeout_ms is None else max(0, int(idle_timeout_ms))
        sock.sendall(REQ_CONFIGURE.pack(OP_CONFIGURE, width, height, timeout_val))
        return self._read_header(sock)

    def release_capture(self) -> FrameInfo:
        """Immediately release VirtualDisplay to stop GPU mirroring."""
        sock = self._require_frame_sock()
        sock.sendall(bytes((OP_RELEASE,)))
        return self._read_header(sock)

    def get_frame(self, after_seq: int = 0, wait_ms: int = 0) -> Optional[Frame]:
        """Pull latest raw RGBA frame. Returns None if status == UNCHANGED."""
        sock = self._require_frame_sock()
        sock.sendall(REQ_GET_FRAME.pack(OP_GET_FRAME, after_seq, wait_ms))
        info = self._read_header(sock)
        if info.status == FRAME_OK:
            return self._read_frame_payload(sock, info)
        if info.status == FRAME_UNCHANGED:
            return None
        if info.status == FRAME_NOT_GRANTED:
            raise PermissionError("Screen capture not granted in AI Companion app")
        raise RuntimeError(f"Frame capture failed (status={info.status})")

    def get_roi(
        self,
        x: int,
        y: int,
        w: int,
        h: int,
        after_seq: int = 0,
        wait_ms: int = 0,
    ) -> Optional[Frame]:
        """Pull tightly packed raw RGBA sub-rectangle (much smaller than full screen)."""
        sock = self._require_frame_sock()
        sock.sendall(REQ_GET_ROI.pack(OP_GET_ROI, after_seq, wait_ms, x, y, w, h))
        info = self._read_header(sock)
        if info.status == FRAME_OK:
            return self._read_frame_payload(sock, info)
        if info.status == FRAME_UNCHANGED:
            return None
        if info.status == FRAME_NOT_GRANTED:
            raise PermissionError("Screen capture not granted in AI Companion app")
        raise RuntimeError(f"ROI capture failed (status={info.status})")

    def start_reader_thread(self, max_fps: int = 0) -> None:
        """Continuously receive pushed frames on a background thread into a 1-slot cache."""
        if self._reader_thread is not None and self._reader_thread.is_alive():
            return
        sock = self._require_frame_sock()
        self._reader_stop.clear()
        self._reader_error = None
        sock.settimeout(1.0)
        sock.sendall(REQ_START_PUSH.pack(OP_START_PUSH, max(0, int(max_fps))))

        def _loop() -> None:
            try:
                while not self._reader_stop.is_set():
                    info = self._read_header_idle(sock, stop_event=self._reader_stop)
                    if info is None:
                        continue
                    if info.status == FRAME_OK:
                        with self._latest_lock:
                            slot = -1
                            for idx in range(len(self._frame_bufs)):
                                if idx != self._latest_slot and self._slot_refs[idx] == 0:
                                    slot = idx
                                    self._slot_refs[idx] = 1
                                    break
                        try:
                            frame = self._read_frame_payload(
                                sock, info, slot_override=slot, stop_event=self._reader_stop
                            )
                        except BaseException:
                            if slot >= 0:
                                with self._latest_lock:
                                    self._slot_refs[slot] -= 1
                            raise
                        with self._latest_lock:
                            if slot >= 0:
                                self._slot_refs[slot] -= 1
                            self._latest_slot = slot
                            self._latest_frame = frame
                    elif info.status == FRAME_NOT_GRANTED:
                        raise PermissionError("Screen capture not granted in AI Companion app")
                    elif info.status == FRAME_ERROR:
                        raise RuntimeError("Frame server signaled error during push stream")
            except BaseException as exc:
                if not self._reader_stop.is_set():
                    self._reader_error = exc

        self._reader_thread = threading.Thread(target=_loop, name="ClawFrameReader", daemon=True)
        self._reader_thread.start()

    def stop_reader_thread(self) -> None:
        self._reader_stop.set()
        if self._frame_sock is not None and self._reader_thread is not None:
            try:
                self._frame_sock.sendall(bytes((OP_STOP_PUSH,)))
            except OSError:
                pass
            try:
                self._frame_sock.close()
            except OSError:
                pass
            self._frame_sock = None
        if self._reader_thread is not None:
            self._reader_thread.join(timeout=2.0)
            self._reader_thread = None

    @contextmanager
    def checkout_latest_frame(self) -> Iterator[Optional[Frame]]:
        """Zero-copy context manager pinning the latest pushed frame against overwrites."""
        if self._reader_error is not None:
            raise self._reader_error
        with self._latest_lock:
            frame = self._latest_frame
            slot = self._latest_slot if frame is not None else -1
            if slot >= 0:
                self._slot_refs[slot] += 1
        try:
            yield frame
        finally:
            if slot >= 0:
                with self._latest_lock:
                    self._slot_refs[slot] -= 1

    @property
    def latest_frame(self) -> Optional[Frame]:
        """Return a tear-free detached copy of the latest pushed frame.

        For zero-copy access without copying bytes, use `with client.checkout_latest_frame() as f:`.
        """
        with self.checkout_latest_frame() as frame:
            if frame is None:
                return None
            return Frame(
                seq=frame.seq,
                width=frame.width,
                height=frame.height,
                native_width=frame.native_width,
                native_height=frame.native_height,
                row_stride=frame.row_stride,
                timestamp_ns=frame.timestamp_ns,
                received_ns=frame.received_ns,
                data=memoryview(bytes(frame.data)),
            )

    # ─── Input Channel (:18792) ────────────────────────────────

    def _require_input_sock(self) -> socket.socket:
        if self._input_sock is None:
            self.connect(frames=False, inputs=True)
        assert self._input_sock is not None
        return self._input_sock

    def _send_input(self, payload: bytes, no_ack: bool) -> int:
        with self._input_lock:
            sock = self._require_input_sock()
            sock.sendall(payload)
            if no_ack:
                return INPUT_OK
            _recv_exact(sock, self._ack_view)
            return self._ack_buf[1]

    @staticmethod
    def _flags(async_mode: bool, no_ack: bool) -> int:
        f = 0
        if async_mode:
            f |= INPUT_FLAG_ASYNC
        if no_ack:
            f |= INPUT_FLAG_NO_ACK
        return f

    def ping(self) -> float:
        """Measure input-socket round-trip latency in milliseconds."""
        t0 = time.perf_counter_ns()
        status = self._send_input(bytes((OP_PING,)), no_ack=False)
        dt_ms = (time.perf_counter_ns() - t0) / 1_000_000.0
        if status != INPUT_OK:
            raise RuntimeError(f"Ping failed (status={status})")
        return dt_ms

    def tap(
        self,
        x: int,
        y: int,
        duration_ms: int = 20,
        async_mode: bool = True,
        no_ack: bool = False,
    ) -> bool:
        flags = self._flags(async_mode, no_ack)
        pkt = REQ_POINT_DUR.pack(OP_TAP, flags, int(x), int(y), max(1, int(duration_ms)))
        return self._send_input(pkt, no_ack) == INPUT_OK

    def tap_frame_coords(
        self,
        fx: float,
        fy: float,
        frame: Frame,
        duration_ms: int = 20,
        async_mode: bool = True,
        no_ack: bool = False,
    ) -> bool:
        tx, ty = frame.scale_to_native(fx, fy)
        return self.tap(tx, ty, duration_ms=duration_ms, async_mode=async_mode, no_ack=no_ack)

    def swipe(
        self,
        x1: int,
        y1: int,
        x2: int,
        y2: int,
        duration_ms: int = 120,
        async_mode: bool = True,
        no_ack: bool = False,
    ) -> bool:
        flags = self._flags(async_mode, no_ack)
        pkt = REQ_SWIPE.pack(
            OP_SWIPE, flags, int(x1), int(y1), int(x2), int(y2), max(1, int(duration_ms))
        )
        return self._send_input(pkt, no_ack) == INPUT_OK

    def long_press(
        self,
        x: int,
        y: int,
        duration_ms: int = 500,
        async_mode: bool = True,
        no_ack: bool = False,
    ) -> bool:
        flags = self._flags(async_mode, no_ack)
        pkt = REQ_POINT_DUR.pack(OP_LONG_PRESS, flags, int(x), int(y), max(1, int(duration_ms)))
        return self._send_input(pkt, no_ack) == INPUT_OK

    def multi_tap(
        self,
        points: Iterable[Tuple[int, int]],
        duration_ms: int = 25,
        async_mode: bool = True,
        no_ack: bool = False,
    ) -> bool:
        pts = [(int(px), int(py)) for px, py in points]
        if not pts:
            return False
        flags = self._flags(async_mode, no_ack)
        buf = bytearray(REQ_MULTI_HDR.pack(OP_MULTI_TAP, flags, max(1, int(duration_ms)), len(pts)))
        for px, py in pts:
            buf += REQ_POINT.pack(px, py)
        return self._send_input(bytes(buf), no_ack) == INPUT_OK

    def touch_down(self, x: int, y: int, step_ms: int = 50, async_mode: bool = True, no_ack: bool = False) -> bool:
        flags = self._flags(async_mode, no_ack)
        pkt = REQ_POINT_DUR.pack(OP_TOUCH_DOWN, flags, int(x), int(y), max(1, int(step_ms)))
        return self._send_input(pkt, no_ack) == INPUT_OK

    def touch_move(self, x: int, y: int, step_ms: int = 50, async_mode: bool = True, no_ack: bool = False) -> bool:
        flags = self._flags(async_mode, no_ack)
        pkt = REQ_POINT_DUR.pack(OP_TOUCH_MOVE, flags, int(x), int(y), max(1, int(step_ms)))
        return self._send_input(pkt, no_ack) == INPUT_OK

    def touch_up(self, x: int, y: int, step_ms: int = 10, async_mode: bool = True, no_ack: bool = False) -> bool:
        flags = self._flags(async_mode, no_ack)
        pkt = REQ_POINT_DUR.pack(OP_TOUCH_UP, flags, int(x), int(y), max(1, int(step_ms)))
        return self._send_input(pkt, no_ack) == INPUT_OK

    def key(self, name: str, no_ack: bool = False) -> bool:
        code = KEY_CODES.get(name.lower())
        if code is None:
            raise ValueError(f"Unknown key {name!r}; expected one of {sorted(KEY_CODES)}")
        flags = INPUT_FLAG_NO_ACK if no_ack else 0
        return self._send_input(REQ_KEY.pack(OP_KEY, flags, code), no_ack) == INPUT_OK


def _pct(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    s = sorted(values)
    idx = min(len(s) - 1, max(0, int(round((p / 100.0) * (len(s) - 1)))))
    return s[idx]


def run_benchmark(args: argparse.Namespace) -> None:
    with FastCompanionClient(args.host, args.frame_port, args.input_port) as client:
        # 1. Input channel ping RTT
        pings = [client.ping() for _ in range(50)]
        print(
            f"[Input : {args.input_port}] PING x50  "
            f"p50={_pct(pings, 50):.2f} ms  p95={_pct(pings, 95):.2f} ms  max={max(pings):.2f} ms"
        )

        # 2. Configure capture resolution (0 = native or aspect-preserved)
        info = client.configure(args.width, args.height, idle_timeout_ms=args.idle_ms)
        print(
            f"[Frame : {args.frame_port}] Native={info.native_width}x{info.native_height}  "
            f"Target={info.width}x{info.height}  granted={info.granted}  warm={info.warm}"
        )
        if not info.granted:
            print("ERROR: Screen capture not granted. Restart service in AI Companion app.", file=sys.stderr)
            sys.exit(1)

        # Warm up first frame (measures cold-start cost separately)
        t_cold = time.perf_counter()
        first = client.get_frame(after_seq=0, wait_ms=0)
        cold_ms = (time.perf_counter() - t_cold) * 1000.0
        assert first is not None
        print(
            f"[Warmup] First frame {first.width}x{first.height} "
            f"(stride={first.row_stride}, {len(first.data) / 1024:.1f} KiB) in {cold_ms:.1f} ms"
        )

        # 3. Frame throughput & latency
        latencies_ms: list[float] = []
        total_bytes = 0
        unique_seqs = 0
        last_seq = first.seq
        t_start = time.perf_counter()
        t_end = t_start + args.seconds

        if args.mode == "pull":
            while time.perf_counter() < t_end:
                t0 = time.perf_counter_ns()
                f = client.get_frame(after_seq=last_seq if args.only_new else 0, wait_ms=args.wait_ms)
                dt = (time.perf_counter_ns() - t0) / 1_000_000.0
                if f is not None:
                    latencies_ms.append(dt)
                    total_bytes += len(f.data)
                    if f.seq != last_seq:
                        unique_seqs += 1
                        last_seq = f.seq
        elif args.mode == "roi":
            rw = min(200, first.width)
            rh = min(60, first.height)
            while time.perf_counter() < t_end:
                t0 = time.perf_counter_ns()
                f = client.get_roi(0, 0, rw, rh, after_seq=0, wait_ms=0)
                dt = (time.perf_counter_ns() - t0) / 1_000_000.0
                if f is not None:
                    latencies_ms.append(dt)
                    total_bytes += len(f.data)
                    if f.seq != last_seq:
                        unique_seqs += 1
                        last_seq = f.seq
        else:  # push
            sock = client._require_frame_sock()
            sock.settimeout(1.0)
            sock.sendall(REQ_START_PUSH.pack(OP_START_PUSH, args.max_fps))
            prev_t = time.perf_counter_ns()
            while time.perf_counter() < t_end:
                hdr = client._read_header_idle(sock)
                if hdr is None:
                    continue
                if hdr.status == FRAME_OK:
                    f = client._read_frame_payload(sock, hdr)
                    now_ns = time.perf_counter_ns()
                    latencies_ms.append((now_ns - prev_t) / 1_000_000.0)
                    prev_t = now_ns
                    total_bytes += len(f.data)
                    unique_seqs += 1
                elif hdr.status == FRAME_NOT_GRANTED:
                    print("ERROR: Screen capture permission revoked during push stream.", file=sys.stderr)
                    break
                elif hdr.status == FRAME_ERROR:
                    print("ERROR: Frame server reported an error during push stream.", file=sys.stderr)
                    break
            sock.sendall(bytes((OP_STOP_PUSH,)))
            # Close and drop push socket so any in-flight pushed frame cannot desync later commands
            try:
                sock.close()
            except OSError:
                pass
            client._frame_sock = None

        elapsed = max(time.perf_counter() - t_start, 1e-6)
        count = len(latencies_ms)
        fps = count / elapsed
        mbps = (total_bytes / (1024 * 1024)) / elapsed
        label = "inter-frame" if args.mode == "push" else "RTT"
        print(
            f"[Bench:{args.mode}] {count} frames in {elapsed:.2f}s -> {fps:.1f} FPS "
            f"({unique_seqs / elapsed:.1f} unique FPS, {mbps:.1f} MiB/s)  "
            f"{label} p50={_pct(latencies_ms, 50):.2f} ms  p95={_pct(latencies_ms, 95):.2f} ms"
        )

        # 4. Optional live async tap RTT test
        if args.tap:
            tx, ty = args.tap
            tap_rtts = []
            for _ in range(10):
                t0 = time.perf_counter_ns()
                ok = client.tap(tx, ty, duration_ms=args.tap_duration, async_mode=True)
                tap_rtts.append((time.perf_counter_ns() - t0) / 1_000_000.0)
                if not ok:
                    print("WARNING: tap returned FAILED (check Accessibility Service)", file=sys.stderr)
                    break
                time.sleep(0.05)
            if tap_rtts:
                print(
                    f"[Tap async] ({tx},{ty}) dur={args.tap_duration}ms  "
                    f"p50={_pct(tap_rtts, 50):.2f} ms  p95={_pct(tap_rtts, 95):.2f} ms"
                )

        if args.release:
            client.release_capture()
            print("[Cleanup] VirtualDisplay released.")


def main() -> None:
    parser = argparse.ArgumentParser(description="Fast dual-socket binary client for AI Companion")
    parser.add_argument("--host", default=DEFAULT_HOST)
    parser.add_argument("--frame-port", type=int, default=DEFAULT_FRAME_PORT)
    parser.add_argument("--input-port", type=int, default=DEFAULT_INPUT_PORT)

    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("info", help="Query capture status and screen dimensions")
    sub.add_parser("release", help="Release warm VirtualDisplay immediately")

    b = sub.add_parser("bench", help="Benchmark dual-socket capture and input latency")
    b.add_argument("--width", type=int, default=540, help="Capture width (0 = native; default 540)")
    b.add_argument("--height", type=int, default=0, help="Capture height (0 = preserve aspect ratio)")
    b.add_argument("--seconds", type=float, default=5.0, help="Benchmark duration in seconds")
    b.add_argument("--mode", choices=("pull", "push", "roi"), default="pull")
    b.add_argument("--only-new", action="store_true", help="Pull mode: only transfer newly rendered frames")
    b.add_argument("--wait-ms", type=int, default=50, help="Pull mode wait timeout when --only-new is set")
    b.add_argument("--max-fps", type=int, default=0, help="Push mode FPS cap (0 = uncapped)")
    b.add_argument("--idle-ms", type=int, default=10000, help="Server idle auto-release timeout (ms)")
    b.add_argument("--tap", nargs=2, type=int, metavar=("X", "Y"), help="Optionally benchmark 10 async taps at X Y")
    b.add_argument("--tap-duration", type=int, default=20, help="Tap duration in ms (default 20)")
    b.add_argument("--release", action="store_true", help="Release VirtualDisplay after benchmark")

    t = sub.add_parser("tap", help="Send a single fast binary tap")
    t.add_argument("x", type=int)
    t.add_argument("y", type=int)
    t.add_argument("--duration", type=int, default=20)
    t.add_argument("--sync", action="store_true", help="Wait for gesture completion")

    args = parser.parse_args()
    if args.cmd == "info":
        with FastCompanionClient(args.host, args.frame_port, args.input_port) as c:
            inf = c.info()
            rtt = c.ping()
            print(
                f"native={inf.native_width}x{inf.native_height} target={inf.width}x{inf.height} "
                f"granted={inf.granted} warm={inf.warm} seq={inf.seq} input_ping={rtt:.2f}ms"
            )
    elif args.cmd == "release":
        with FastCompanionClient(args.host, args.frame_port, args.input_port) as c:
            c.release_capture()
            print("Released warm VirtualDisplay.")
    elif args.cmd == "tap":
        c = FastCompanionClient(args.host, args.frame_port, args.input_port)
        try:
            c.connect(frames=False, inputs=True)
            ok = c.tap(args.x, args.y, duration_ms=args.duration, async_mode=not args.sync)
            print("OK" if ok else "FAILED")
            sys.exit(0 if ok else 1)
        finally:
            c.close()
    elif args.cmd == "bench":
        run_benchmark(args)


if __name__ == "__main__":
    main()
