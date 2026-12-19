"""Read-only HTTP client for the sstreamer server (list sessions, watch one)."""
from __future__ import annotations

import json
from typing import AsyncIterator

import aiohttp


class ApiError(Exception):
    """A problem with a readable message (wrong token, server unreachable, ...)."""


class Api:
    def __init__(self, url: str, token: str):
        self.base = url.strip().rstrip("/")
        if self.base and "://" not in self.base:
            self.base = "http://" + self.base
        self.token = token.strip()
        self._http: aiohttp.ClientSession | None = None

    def _client(self) -> aiohttp.ClientSession:
        if self._http is None or self._http.closed:
            self._http = aiohttp.ClientSession(
                headers={"Authorization": f"Bearer {self.token}"},
                # the server sends a keep-alive line every 15 s, so 60 s of silence means the link is dead
                timeout=aiohttp.ClientTimeout(total=None, connect=8, sock_read=60),
            )
        return self._http

    async def close(self) -> None:
        if self._http is not None and not self._http.closed:
            await self._http.close()

    @staticmethod
    async def _check(resp: aiohttp.ClientResponse) -> None:
        if resp.status < 400:
            return
        if resp.status == 401:
            raise ApiError("Wrong token")
        if resp.status == 404:
            raise ApiError("Not found - is the server up to date? (it needs the /watch endpoint)")
        raise ApiError(f"Server error {resp.status}")

    async def sessions(self) -> list[dict]:
        """All sessions on the server, newest first, live ones flagged."""
        try:
            async with self._client().get(self.base + "/sessions") as r:
                await self._check(r)
                return (await r.json())["sessions"]
        except aiohttp.ClientError as e:
            raise ApiError(f"Cannot reach {self.base}: {e}") from e
        except TimeoutError as e:
            raise ApiError(f"Timeout talking to {self.base}") from e

    async def watch(self, sid: str) -> AsyncIterator[dict]:
        """Yield the messages of one session: hello, backlog, then live ones, until it ends."""
        try:
            async with self._client().get(f"{self.base}/sessions/{sid}/watch") as r:
                await self._check(r)
                async for line in r.content:
                    line = line.strip()
                    if line:
                        yield json.loads(line)
        except aiohttp.ClientError as e:
            raise ApiError(f"Connection lost: {e}") from e
        except TimeoutError as e:
            raise ApiError("Connection lost (no data for 60 s)") from e
