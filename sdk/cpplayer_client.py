"""CPPlayer 便携接入 SDK（Python 3 零依赖单文件版，含 WiFi/局域网 UDP 发现）。"""

from __future__ import annotations

import json
import socket
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Callable, Optional

DISCOVERY_PORT = 38087
DEFAULT_GAME_SCOPES = ["catalog", "library", "playback", "control", "stream"]


class CPPlayerError(RuntimeError):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(message or f"{code} ({status})")
        self.status = status
        self.code = code


def discover(timeout: float = 1.5) -> list[dict[str, Any]]:
    """通过 UDP 探针毫秒级发现同一 WiFi / 局域网内的 CPPlayer 实例。"""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    sock.settimeout(0.25)
    found: dict[str, dict[str, Any]] = {}
    deadline = time.monotonic() + timeout
    try:
        sock.sendto(b"CPPLAYER_DISCOVER", ("255.255.255.255", DISCOVERY_PORT))
        while time.monotonic() < deadline:
            try:
                data, (addr, _) = sock.recvfrom(2048)
            except socket.timeout:
                continue
            try:
                info = json.loads(data.decode("utf-8"))
                if info.get("app") == "CPPlayer" and info.get("deviceId"):
                    info["host"] = addr
                    info["baseUrl"] = f"http://{addr}:{info['port']}"
                    found[info["deviceId"]] = info
            except Exception:
                continue
    finally:
        sock.close()
    return list(found.values())


class CPPlayerClient:
    def __init__(self, base_url: str = "http://127.0.0.1:8080", token: str = "", client_id: Optional[str] = None):
        self.base_url = base_url.rstrip("/")
        self.token = token
        self.client_id = client_id

    # ---- 配对与授权 ----

    def pair_info(self) -> dict[str, Any]:
        return self._req("/api/v1/pair/info", auth=False)

    def pair(
        self,
        client_name: str,
        client_type: str = "game",
        scopes: Optional[list[str]] = None,
        persistent: bool = True,
        poll_interval: float = 1.0,
        on_code: Optional[Callable[[str, dict[str, Any]], None]] = None,
    ) -> dict[str, Any]:
        """发起蓝牙式弹窗配对，自动等待用户允许后保存独立设备令牌。"""
        req = self._req(
            "/api/v1/pair/request",
            method="POST",
            auth=False,
            body={
                "clientId": self.client_id,
                "clientName": client_name,
                "clientType": client_type,
                "scopes": scopes or DEFAULT_GAME_SCOPES,
                "persistent": persistent,
            },
        )
        if on_code:
            on_code(req["pairCode"], req)

        rid = urllib.parse.quote(req["requestId"], safe="")
        ptok = urllib.parse.quote(req["pollToken"], safe="")
        while True:
            time.sleep(poll_interval)
            res = self._req(f"/api/v1/pair/status/{rid}?pollToken={ptok}", auth=False)
            status = res.get("status")
            if status == "pending":
                continue
            if status == "approved":
                self.token = res.get("token") or self.token
                self.client_id = res.get("clientId") or self.client_id
                if res.get("baseUrl"):
                    self.base_url = res["baseUrl"].rstrip("/")
                return res
            raise CPPlayerError(403, str(status), res.get("message") or f"配对未通过: {status}")

    def pair_by_code(
        self,
        pair_code: str,
        client_name: str,
        client_type: str = "game",
        scopes: Optional[list[str]] = None,
        persistent: bool = True,
    ) -> dict[str, Any]:
        res = self._req(
            "/api/v1/pair/by-code",
            method="POST",
            auth=False,
            body={
                "pairCode": pair_code,
                "clientId": self.client_id,
                "clientName": client_name,
                "clientType": client_type,
                "scopes": scopes or DEFAULT_GAME_SCOPES,
                "persistent": persistent,
            },
        )
        self.token = res.get("token") or self.token
        self.client_id = res.get("clientId") or self.client_id
        return res

    def revoke(self) -> dict[str, Any]:
        res = self._req("/api/v1/pair/revoke", method="POST")
        self.token = ""
        return res

    # ---- 内容与曲库 ----

    def meta(self) -> dict[str, Any]:
        return self._req("/api/v1/meta")

    def search(self, keywords: str, search_type: int = 1, limit: int = 20) -> dict[str, Any]:
        return self._req("/api/v1/search", method="POST", body={"keywords": keywords, "type": search_type, "limit": limit})

    def my_playlists(self, limit: int = 50, offset: int = 0) -> dict[str, Any]:
        return self._req(f"/api/v1/me/playlists?limit={limit}&offset={offset}")

    def playlist_tracks(self, media_id: str, limit: int = 100, offset: int = 0) -> dict[str, Any]:
        return self._req(f"/api/v1/playlists/{urllib.parse.quote(media_id, safe='')}/tracks?limit={limit}&offset={offset}")

    def album(self, media_id: str) -> dict[str, Any]:
        return self._req(f"/api/v1/albums/{urllib.parse.quote(media_id, safe='')}")

    def daily(self, limit: int = 30) -> list[dict[str, Any]]:
        return self._req(f"/api/v1/library/daily?limit={limit}")

    def recent(self, limit: int = 50) -> list[dict[str, Any]]:
        return self._req(f"/api/v1/library/recent?limit={limit}")

    def lyrics(self, media_id: str) -> dict[str, Any]:
        return self._req(f"/api/v1/lyrics/{urllib.parse.quote(media_id, safe='')}")

    # ---- 播放状态与控制 ----

    def playback(self) -> dict[str, Any]:
        return self._req("/api/v1/playback")

    def queue(self) -> dict[str, Any]:
        return self._req("/api/v1/playback/queue")

    def play(self) -> dict[str, Any]: return self._req("/api/v1/playback/play", method="POST")
    def pause(self) -> dict[str, Any]: return self._req("/api/v1/playback/pause", method="POST")
    def next(self) -> dict[str, Any]: return self._req("/api/v1/playback/next", method="POST")
    def previous(self) -> dict[str, Any]: return self._req("/api/v1/playback/previous", method="POST")
    def seek(self, position_ms: int) -> dict[str, Any]:
        return self._req("/api/v1/playback/seek", method="POST", body={"positionMs": position_ms})
    def volume(self, value: float) -> dict[str, Any]:
        return self._req("/api/v1/playback/volume", method="POST", body={"volume": value})
    def play_queue(self, media_ids: list[str], start_index: int = 0, mode: str = "replace") -> dict[str, Any]:
        return self._req("/api/v1/playback/queue", method="POST", body={"mediaIds": media_ids, "startIndex": start_index, "mode": mode})

    # ---- 歌曲流与后处理 ----

    def stream_url(self, media_id: str, quality: Optional[str] = None) -> str:
        params = {"mediaId": media_id}
        if quality:
            params["quality"] = quality
        if self.token:
            params["token"] = self.token
        return f"{self.base_url}/stream?{urllib.parse.urlencode(params)}"

    def stream_info(self, media_id: str, quality: Optional[str] = None) -> dict[str, Any]:
        qs = f"?quality={urllib.parse.quote(quality, safe='')}" if quality else ""
        return self._req(f"/api/v1/stream/info/{urllib.parse.quote(media_id, safe='')}{qs}")

    def download_stream(self, media_id: str, quality: Optional[str] = None) -> bytes:
        """拉取完整音频字节流，供 librosa / numpy / ffmpeg 等后处理使用。"""
        headers = {"Authorization": f"Bearer {self.token}"} if self.token else {}
        params = {"mediaId": media_id}
        if quality:
            params["quality"] = quality
        req = urllib.request.Request(f"{self.base_url}/stream?{urllib.parse.urlencode(params)}", headers=headers)
        with urllib.request.urlopen(req, timeout=60) as resp:
            return resp.read()

    def _req(self, path: str, method: str = "GET", body: Any = None, auth: bool = True) -> Any:
        headers: dict[str, str] = {}
        if auth and self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(f"{self.base_url}{path}", data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=15) as resp:
                raw = resp.read().decode("utf-8")
                return json.loads(raw) if raw else None
        except urllib.error.HTTPError as exc:
            raw = exc.read().decode("utf-8", errors="replace")
            try:
                err = json.loads(raw).get("error", {})
                raise CPPlayerError(exc.code, err.get("code", "http_error"), err.get("message", raw)) from exc
            except json.JSONDecodeError:
                raise CPPlayerError(exc.code, "http_error", raw) from exc
