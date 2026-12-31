#!/usr/bin/env python3
"""KL Remote — painel de monitoramento de tela em tempo real.

Recebe frames JPEG de varios agentes Android via WebSocket, mantem a lista de
dispositivos (online/offline, bateria, rede, IP) e entrega os frames apenas aos
paineis que estao assistindo aquele dispositivo.
"""

from __future__ import annotations

import argparse
import asyncio
import hmac
import json
import logging
import os
import sys
import time
from pathlib import Path
from typing import Optional

from aiohttp import WSMsgType, web

log = logging.getLogger("kl.panel")

BASE_DIR = Path(__file__).resolve().parent
PANEL_HTML = BASE_DIR / "panel.html"

MAX_VIEWER_QUEUE = 4
MAX_WS_MSG_SIZE = 8 * 1024 * 1024
INFO_FIELDS = ("name", "model", "battery", "charging", "network", "width", "height", "fps")


def check_token(expected: str, given: str) -> bool:
    if not expected:
        return True
    return hmac.compare_digest(expected, given)


class Viewer:
    """Fila por painel: o quadro mais novo vence, painel lento nao trava os outros."""

    def __init__(self, ws: web.WebSocketResponse) -> None:
        self.ws = ws
        self.queue: asyncio.Queue[Optional[tuple[bool, object]]] = asyncio.Queue(maxsize=MAX_VIEWER_QUEUE)
        self.watch_id: Optional[str] = None

    def _drop_oldest(self) -> None:
        try:
            self.queue.get_nowait()
        except asyncio.QueueEmpty:
            pass

    def push_frame(self, frame: bytes) -> None:
        if self.queue.full():
            self._drop_oldest()
        try:
            self.queue.put_nowait((False, frame))
        except asyncio.QueueFull:
            pass

    def push_json(self, payload: dict) -> None:
        if self.queue.full():
            self._drop_oldest()
        try:
            self.queue.put_nowait((True, json.dumps(payload)))
        except asyncio.QueueFull:
            pass

    async def writer(self) -> None:
        while True:
            item = await self.queue.get()
            if item is None:
                break
            is_text, data = item
            try:
                if is_text:
                    await self.ws.send_str(data)  # type: ignore[arg-type]
                else:
                    await self.ws.send_bytes(data)  # type: ignore[arg-type]
            except (ConnectionError, RuntimeError):
                break


class Agent:
    def __init__(self, ws: web.WebSocketResponse, remote: str) -> None:
        self.ws = ws
        self.remote = remote
        self.device_id: Optional[str] = None


class Hub:
    def __init__(self) -> None:
        self.agents: dict[str, Agent] = {}
        self.devices: dict[str, dict] = {}
        self.viewers: dict[Viewer, asyncio.Task] = {}
        self.frames = 0
        self.last_frame_at = 0.0

    def device_list(self) -> list[dict]:
        out = []
        for dev_id, dev in self.devices.items():
            item = dict(dev)
            item["id"] = dev_id
            item["online"] = dev_id in self.agents
            out.append(item)
        out.sort(key=lambda d: (not d["online"], -float(d.get("last_seen") or 0)))
        return out

    def status(self) -> dict:
        return {
            "devices": self.device_list(),
            "viewers": len(self.viewers),
            "frames": self.frames,
            "last_frame_age": round(time.time() - self.last_frame_at, 2) if self.last_frame_at else None,
        }

    def broadcast_devices(self) -> None:
        payload = {"type": "devices", "devices": self.device_list()}
        for viewer in list(self.viewers):
            viewer.push_json(payload)


async def handle_agent(hub: Hub, ws: web.WebSocketResponse, request: web.Request) -> web.WebSocketResponse:
    agent = Agent(ws, request.remote or "")
    log.info("agente conectado de %s", agent.remote)
    try:
        async for msg in ws:
            if msg.type == WSMsgType.BINARY:
                dev_id = agent.device_id
                if dev_id is None:
                    continue
                hub.frames += 1
                hub.last_frame_at = time.time()
                for viewer in list(hub.viewers):
                    if viewer.watch_id == dev_id:
                        viewer.push_frame(msg.data)
            elif msg.type == WSMsgType.TEXT:
                try:
                    data = json.loads(msg.data)
                except json.JSONDecodeError:
                    continue
                if not isinstance(data, dict):
                    continue
                mtype = data.get("type")
                if mtype == "hello":
                    if agent.device_id is None:
                        dev_id = str(data.get("id") or "").strip() or f"android-{agent.remote or 'x'}"
                        agent.device_id = dev_id
                        old = hub.agents.get(dev_id)
                        hub.agents[dev_id] = agent
                        if old is not None and old is not agent and not old.ws.closed:
                            await old.ws.close(code=4001, message=b"substituido")
                    elif agent.device_id != str(data.get("id") or "").strip():
                        continue  # ignora troca de id com a sessao aberta
                if agent.device_id is None:
                    continue
                if mtype not in ("hello", "info"):
                    continue
                dev = hub.devices.setdefault(agent.device_id, {})
                for key in INFO_FIELDS:
                    if key in data:
                        dev[key] = data[key]
                dev["ip"] = agent.remote or dev.get("ip", "")
                dev["last_seen"] = time.time()
                hub.broadcast_devices()
            elif msg.type == WSMsgType.ERROR:
                break
    finally:
        if agent.device_id and hub.agents.get(agent.device_id) is agent:
            del hub.agents[agent.device_id]
            hub.broadcast_devices()
            log.info("agente desconectado: %s", agent.device_id)
    return ws


async def handle_viewer(hub: Hub, ws: web.WebSocketResponse) -> web.WebSocketResponse:
    viewer = Viewer(ws)
    task = asyncio.create_task(viewer.writer())
    hub.viewers[viewer] = task
    viewer.push_json({"type": "devices", "devices": hub.device_list()})
    log.info("painel conectado")
    try:
        async for msg in ws:
            if msg.type == WSMsgType.TEXT:
                try:
                    data = json.loads(msg.data)
                except json.JSONDecodeError:
                    continue
                if isinstance(data, dict) and data.get("type") == "watch":
                    wid = data.get("id")
                    viewer.watch_id = str(wid) if wid else None
                    log.debug("painel agora assiste: %s", viewer.watch_id)
            elif msg.type in (WSMsgType.CLOSE, WSMsgType.ERROR):
                break
    finally:
        hub.viewers.pop(viewer, None)
        try:
            viewer.queue.put_nowait(None)
        except asyncio.QueueFull:
            viewer._drop_oldest()
            try:
                viewer.queue.put_nowait(None)
            except asyncio.QueueFull:
                pass
        try:
            await asyncio.wait_for(task, timeout=1.0)
        except (asyncio.TimeoutError, asyncio.CancelledError):
            task.cancel()
        log.info("painel desconectado")
    return ws


async def ws_handler(request: web.Request) -> web.StreamResponse:
    hub: Hub = request.app["hub"]
    token: str = request.app["token"]
    if not check_token(token, request.query.get("token", "")):
        raise web.HTTPUnauthorized(text="token invalido\n")
    role = request.query.get("role", "viewer")
    ws = web.WebSocketResponse(heartbeat=20.0, max_msg_size=MAX_WS_MSG_SIZE)
    await ws.prepare(request)

    if role == "agent":
        return await handle_agent(hub, ws, request)
    if role == "viewer":
        return await handle_viewer(hub, ws)
    await ws.close(code=4000, message=b"role invalido")
    return ws


async def index_handler(request: web.Request) -> web.StreamResponse:
    if not PANEL_HTML.is_file():
        raise web.HTTPServiceUnavailable(text="panel.html ausente\n")
    return web.FileResponse(PANEL_HTML)


async def status_handler(request: web.Request) -> web.Response:
    hub: Hub = request.app["hub"]
    return web.json_response(hub.status())


def create_app(token: str) -> web.Application:
    app = web.Application()
    app["hub"] = Hub()
    app["token"] = token
    app.router.add_get("/", index_handler)
    app.router.add_get("/ws", ws_handler)
    app.router.add_get("/status", status_handler)
    return app


def _env_int(name: str, fallback: int) -> int:
    try:
        return int(os.environ.get(name, ""))
    except ValueError:
        return fallback


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="KL Remote — painel de tela em tempo real (recebe os agentes Android, mostra no navegador)."
    )
    parser.add_argument(
        "--host",
        default=os.environ.get("HOST", "0.0.0.0"),
        help="endereço de escuta (padrão: 0.0.0.0, ou env HOST)",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=_env_int("PORT", 8765),
        help="porta de escuta (padrão: 8765, ou env PORT)",
    )
    parser.add_argument(
        "--token",
        default=os.environ.get("KL_TOKEN", ""),
        help="token compartilhado entre agentes e painéis; vazio desliga a checagem (ou env KL_TOKEN)",
    )
    parser.add_argument("--verbose", "-v", action="store_true", help="log de debug")
    return parser


def main(argv: Optional[list[str]] = None) -> int:
    args = build_parser().parse_args(argv)
    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s %(levelname)-7s %(name)s: %(message)s",
    )
    if not PANEL_HTML.is_file():
        log.error("panel.html não encontrado em %s", PANEL_HTML)
        return 1

    app = create_app(args.token)
    log.info("painel em http://%s:%d/", args.host, args.port)
    log.info("agentes conectam em ws://%s:%d/ws", args.host, args.port)
    if not args.token:
        log.warning("token desligado: qualquer cliente na rede pode conectar")
    try:
        web.run_app(app, host=args.host, port=args.port, print=None)
    except OSError as exc:
        log.error("não consegui abrir a porta %d: %s", args.port, exc)
        return 1
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
