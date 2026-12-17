from __future__ import annotations

import asyncio
import base64
import hashlib
import os
import struct
from collections.abc import Awaitable, Callable
from urllib.parse import urlparse

_WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
_DEFAULT_MAX_SIZE = 4 * 1024 * 1024


class WebSocketClosed(Exception):
    """Raised when a WebSocket peer closes cleanly or unexpectedly."""


def _unmask_or_mask(payload: bytes, mask_key: bytes) -> bytes:
    if not payload:
        return b""
    buf = bytearray(payload)
    m0, m1, m2, m3 = mask_key[0], mask_key[1], mask_key[2], mask_key[3]
    buf[0::4] = bytes(b ^ m0 for b in buf[0::4])
    if len(buf) > 1:
        buf[1::4] = bytes(b ^ m1 for b in buf[1::4])
    if len(buf) > 2:
        buf[2::4] = bytes(b ^ m2 for b in buf[2::4])
    if len(buf) > 3:
        buf[3::4] = bytes(b ^ m3 for b in buf[3::4])
    return bytes(buf)


def compute_accept_key(sec_websocket_key: str) -> str:
    digest = hashlib.sha1((sec_websocket_key.strip() + _WS_GUID).encode("ascii")).digest()
    return base64.b64encode(digest).decode("ascii")


class CompatWebSocket:
    """Minimal RFC 6455 asyncio WebSocket connection (pure stdlib)."""

    def __init__(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
        *,
        client_mode: bool = False,
        max_size: int = _DEFAULT_MAX_SIZE,
    ) -> None:
        self._reader = reader
        self._writer = writer
        self._client_mode = client_mode
        self._max_size = max_size
        self._send_lock = asyncio.Lock()
        self._closed = False
        self._close_sent = False
        self.remote_address = writer.get_extra_info("peername")

    @property
    def closed(self) -> bool:
        return self._closed

    async def send(self, message: str | bytes) -> None:
        if self._closed:
            raise WebSocketClosed("WebSocket connection is closed")
        if isinstance(message, str):
            opcode = 0x1
            payload = message.encode("utf-8")
        elif isinstance(message, (bytes, bytearray)):
            opcode = 0x2
            payload = bytes(message)
        else:
            raise TypeError(f"Unsupported payload type: {type(message).__name__}")
        await self._write_frame(opcode, payload)

    async def ping(self, data: bytes = b"") -> None:
        if not self._closed:
            await self._write_frame(0x9, data[:125])

    async def close(self, code: int = 1000, reason: str = "") -> None:
        if not self._close_sent:
            payload = struct.pack("!H", code) + reason.encode("utf-8")[:123]
            try:
                self._close_sent = True
                if not self._writer.is_closing():
                    await asyncio.wait_for(self._write_frame(0x8, payload), timeout=1.0)
            except Exception:
                pass
        self._closed = True
        try:
            if not self._writer.is_closing():
                self._writer.close()
            await asyncio.wait_for(self._writer.wait_closed(), timeout=1.0)
        except Exception:
            try:
                transport = getattr(self._writer, "transport", None)
                if transport is not None:
                    transport.abort()
            except Exception:
                pass

    async def recv(self) -> str | bytes:
        msg_opcode: int | None = None
        fragments: list[bytes] = []
        total_len = 0

        while True:
            fin, opcode, payload = await self._read_frame()

            if opcode == 0x8:  # Close
                if not self._close_sent:
                    reply = payload[:2] if len(payload) >= 2 else struct.pack("!H", 1000)
                    try:
                        self._close_sent = True
                        await self._write_frame(0x8, reply)
                    except Exception:
                        pass
                self._closed = True
                raise WebSocketClosed("Peer closed WebSocket")

            if opcode == 0x9:  # Ping -> Pong
                await self._write_frame(0xA, payload[:125])
                continue

            if opcode == 0xA:  # Pong
                continue

            if opcode in (0x1, 0x2):
                msg_opcode = opcode
                fragments = [payload]
                total_len = len(payload)
            elif opcode == 0x0:
                if msg_opcode is None:
                    raise ValueError("Received continuation frame without starting frame")
                total_len += len(payload)
                if total_len > self._max_size:
                    await self.close(1009, "Message too big")
                    raise ValueError("WebSocket message exceeded max_size")
                fragments.append(payload)
            else:
                await self.close(1002, f"Unsupported opcode {opcode}")
                raise ValueError(f"Unsupported WebSocket opcode: {opcode}")

            if fin:
                full_payload = b"".join(fragments)
                if msg_opcode == 0x1:
                    return full_payload.decode("utf-8", errors="replace")
                return full_payload

    def __aiter__(self) -> CompatWebSocket:
        return self

    async def __anext__(self) -> str | bytes:
        try:
            return await self.recv()
        except (WebSocketClosed, EOFError, asyncio.IncompleteReadError, ConnectionError):
            self._closed = True
            raise StopAsyncIteration

    async def __aenter__(self) -> CompatWebSocket:
        return self

    async def __aexit__(self, exc_type, exc, tb) -> None:
        await self.close()

    async def _read_frame(self) -> tuple[bool, int, bytes]:
        try:
            header = await self._reader.readexactly(2)
        except asyncio.IncompleteReadError as exc:
            self._closed = True
            raise WebSocketClosed("Connection closed") from exc

        b1, b2 = header[0], header[1]
        fin = (b1 & 0x80) != 0
        opcode = b1 & 0x0F
        masked = (b2 & 0x80) != 0
        length = b2 & 0x7F

        if length == 126:
            length = struct.unpack("!H", await self._reader.readexactly(2))[0]
        elif length == 127:
            length = struct.unpack("!Q", await self._reader.readexactly(8))[0]

        if length > self._max_size:
            await self.close(1009, "Frame too large")
            raise ValueError(f"WebSocket frame size {length} exceeds max_size={self._max_size}")

        mask_key = b""
        if masked:
            mask_key = await self._reader.readexactly(4)

        payload = await self._reader.readexactly(length) if length > 0 else b""
        if masked:
            payload = _unmask_or_mask(payload, mask_key)
        return fin, opcode, payload

    async def _write_frame(self, opcode: int, payload: bytes) -> None:
        async with self._send_lock:
            if self._writer.is_closing():
                raise WebSocketClosed("Writer is closing")
            first_byte = 0x80 | (opcode & 0x0F)
            mask_bit = 0x80 if self._client_mode else 0x00
            length = len(payload)
            frame = bytearray()
            frame.append(first_byte)
            if length < 126:
                frame.append(mask_bit | length)
            elif length <= 0xFFFF:
                frame.append(mask_bit | 126)
                frame.extend(struct.pack("!H", length))
            else:
                frame.append(mask_bit | 127)
                frame.extend(struct.pack("!Q", length))

            if self._client_mode:
                mask_key = os.urandom(4)
                frame.extend(mask_key)
                frame.extend(_unmask_or_mask(payload, mask_key))
            else:
                frame.extend(payload)

            self._writer.write(bytes(frame))
            await self._writer.drain()


class CompatWebSocketServer:
    """Async context manager wrapping asyncio.Server for pure-stdlib WebSocket serving."""

    def __init__(
        self,
        handler: Callable[[CompatWebSocket], Awaitable[None]],
        host: str,
        port: int,
        *,
        max_size: int = _DEFAULT_MAX_SIZE,
    ) -> None:
        self._handler = handler
        self._host = host
        self._requested_port = port
        self._max_size = max_size
        self._server: asyncio.AbstractServer | None = None
        self._connections: set[CompatWebSocket] = set()
        self._tasks: set[asyncio.Task[None]] = set()
        self.port: int = port

    async def start(self) -> CompatWebSocketServer:
        self._server = await asyncio.start_server(
            self._accept_client,
            host=self._host,
            port=self._requested_port,
        )
        if self._server.sockets:
            self.port = int(self._server.sockets[0].getsockname()[1])
        return self

    async def _accept_client(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> None:
        task = asyncio.current_task()
        if task is not None:
            self._tasks.add(task)
        ws: CompatWebSocket | None = None
        try:
            raw_headers = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=10.0)
            lines = raw_headers.decode("latin1").split("\r\n")
            headers: dict[str, str] = {}
            for line in lines[1:]:
                if ":" in line:
                    k, v = line.split(":", 1)
                    headers[k.strip().lower()] = v.strip()

            sec_key = headers.get("sec-websocket-key", "")
            upgrade = headers.get("upgrade", "").lower()
            if not sec_key or upgrade != "websocket":
                writer.write(b"HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n")
                await writer.drain()
                writer.close()
                return

            accept = compute_accept_key(sec_key)
            resp = (
                "HTTP/1.1 101 Switching Protocols\r\n"
                "Upgrade: websocket\r\n"
                "Connection: Upgrade\r\n"
                f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
            )
            writer.write(resp.encode("ascii"))
            await writer.drain()

            ws = CompatWebSocket(reader, writer, client_mode=False, max_size=self._max_size)
            self._connections.add(ws)
            await self._handler(ws)
        except Exception:
            try:
                writer.close()
            except Exception:
                pass
        finally:
            if ws is not None:
                self._connections.discard(ws)
                await ws.close()
            if task is not None:
                self._tasks.discard(task)

    def close(self) -> None:
        if self._server is not None:
            self._server.close()
            if hasattr(self._server, "close_clients"):
                self._server.close_clients()

    async def wait_closed(self) -> None:
        for ws in list(self._connections):
            await ws.close()
        for task in list(self._tasks):
            if not task.done():
                task.cancel()
        if self._tasks:
            await asyncio.gather(*self._tasks, return_exceptions=True)
        if self._server is not None:
            try:
                await asyncio.wait_for(self._server.wait_closed(), timeout=2.0)
            except asyncio.TimeoutError:
                if hasattr(self._server, "abort_clients"):
                    self._server.abort_clients()

    async def __aenter__(self) -> CompatWebSocketServer:
        return await self.start()

    async def __aexit__(self, exc_type, exc, tb) -> None:
        self.close()
        await self.wait_closed()


def serve_ws(
    handler: Callable[[CompatWebSocket], Awaitable[None]],
    host: str,
    port: int,
    *,
    max_size: int = _DEFAULT_MAX_SIZE,
) -> CompatWebSocketServer:
    return CompatWebSocketServer(handler, host, port, max_size=max_size)


async def connect_ws(
    uri: str,
    *,
    max_size: int = _DEFAULT_MAX_SIZE,
    timeout: float = 10.0,
) -> CompatWebSocket:
    parsed = urlparse(uri)
    if parsed.scheme != "ws" or not parsed.hostname:
        raise ValueError(f"Unsupported WebSocket URI: {uri}")
    host = parsed.hostname
    port = parsed.port or 80
    path = parsed.path or "/"
    if parsed.query:
        path = f"{path}?{parsed.query}"

    reader, writer = await asyncio.wait_for(asyncio.open_connection(host, port), timeout=timeout)
    key = base64.b64encode(os.urandom(16)).decode("ascii")
    req = (
        f"GET {path} HTTP/1.1\r\n"
        f"Host: {host}:{port}\r\n"
        "Upgrade: websocket\r\n"
        "Connection: Upgrade\r\n"
        f"Sec-WebSocket-Key: {key}\r\n"
        "Sec-WebSocket-Version: 13\r\n\r\n"
    )
    writer.write(req.encode("ascii"))
    await writer.drain()

    raw_resp = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=timeout)
    lines = raw_resp.decode("latin1").split("\r\n")
    if not lines or "101" not in lines[0]:
        writer.close()
        raise ConnectionError(f"WebSocket handshake rejected: {lines[0] if lines else 'empty'}")

    headers: dict[str, str] = {}
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()

    expected = compute_accept_key(key)
    if headers.get("sec-websocket-accept", "") != expected:
        writer.close()
        raise ConnectionError("Invalid Sec-WebSocket-Accept header")

    return CompatWebSocket(reader, writer, client_mode=True, max_size=max_size)
