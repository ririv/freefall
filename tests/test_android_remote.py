"""Android remote transport scope and consent regression checks."""
import asyncio
import json

import pytest
from websockets.datastructures import Headers

from freefall.config import Config
from freefall.server import Hub
from freefall.server.session import Session


def test_remote_session_token_is_not_owner_token():
    token = "x" * 32
    hub = Hub(Config(), session_token=token)
    assert not hub.session_authorized(Headers())
    assert not hub.session_authorized(Headers([("Authorization", "Bearer wrong")]))
    assert hub.session_authorized(Headers([("Authorization", f"Bearer {token}")]))
    assert not hub.session_authorized(Headers([("Authorization", f"Bearer {token}"), ("Authorization", "bad")]))
    assert not hub.is_owner({"owner_token": token})
    assert Hub(Config()).session_authorized(Headers())


def test_android_multi_app_scope(monkeypatch):
    import brain_host

    brain_host.as_brain_host(monkeypatch, "linux")
    class Socket:
        async def send(self, _):
            pass

    async def run():
        s = Session(Config(provider="fake:demo", decider="local"), Socket())
        await s.create({"mode": "dry-run", "modes": ["dry-run"], "platform": "android",
                        "capture": "screen", "android_apps": ["com.example.one", "com.example.two"],
                        "capabilities": ["ax.elements"], "app_notes": False})
        assert s.android_apps == ("com.example.one", "com.example.two")
        await s.receive(json.dumps({"type": "client.state", "data": {
            "held": [], "pointer": {"x": 0, "y": 0}, "frontmost_app": "com.example.two"}}))
        await s.receive(json.dumps({"type": "ax.elements", "data": {
            "table": "t1", "frame_seq": 1, "frame": [100, 100],
            "elements": [{"n": 1, "role": "button", "title": "Open", "x": 5, "y": 5, "w": 20, "h": 20}]}}))
        assert s.brain(planning=True).elements is s.elements
        with pytest.raises(ValueError):
            await s.receive(json.dumps({"type": "client.state", "data": {
                "held": [], "pointer": {"x": 0, "y": 0}, "frontmost_app": "com.other.unapproved"}}))
        bad = Session(Config(provider="fake:demo", decider="local"), Socket())
        with pytest.raises(ValueError):
            await bad.create({"mode": "dry-run", "modes": ["dry-run"], "platform": "android",
                              "capture": "screen", "android_apps": ["https://not-a-package"]})

    asyncio.run(run())


def test_remote_websocket_rejects_bad_token_and_accepts_bearer():
    from websockets.asyncio.client import connect
    from websockets.asyncio.server import serve
    from websockets.exceptions import ConnectionClosed

    async def run():
        token = "s" * 32
        hub = Hub(Config(provider="fake:demo", decider="local"), session_token=token)
        async with serve(hub.websocket, "127.0.0.1", 0) as listener:
            port = listener.sockets[0].getsockname()[1]
            uri = f"ws://127.0.0.1:{port}/v1/session"
            async with connect(uri, additional_headers={"Authorization": "Bearer wrong"}) as ws:
                with pytest.raises(ConnectionClosed) as closed:
                    await ws.recv()
                assert closed.value.rcvd.code == 1008
            async with connect(uri, additional_headers={"Authorization": f"Bearer {token}"}) as ws:
                await ws.send(json.dumps({"type": "session.create", "data": {
                    "mode": "dry-run", "modes": ["dry-run"], "platform": "android",
                    "capture": "screen", "android_apps": ["com.example.one"],
                }}))
                message = json.loads(await asyncio.wait_for(ws.recv(), 3))
                assert message["type"] == "session.created"

    asyncio.run(run())
