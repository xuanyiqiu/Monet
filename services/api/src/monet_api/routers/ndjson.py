"""A newline-delimited JSON response: each event is flushed as it comes, and the work stops when the
client goes away, even while nothing is being sent."""

import asyncio
from collections.abc import AsyncGenerator
from contextlib import aclosing, suppress

from starlette.responses import StreamingResponse
from starlette.types import Receive, Scope, Send


class NDJSONResponse(StreamingResponse):
    media_type = "application/x-ndjson"

    def __init__(self, events: AsyncGenerator[str, None], status_code: int = 200) -> None:
        super().__init__(
            events, status_code, headers={"X-Accel-Buffering": "no", "Cache-Control": "no-store"}
        )
        self._events = events

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        started = False

        async def write() -> None:
            nonlocal started
            async with aclosing(self._events) as events:
                async for event in events:
                    if not started:  # not before: an error up to here is still a problem+json response
                        await send(
                            {
                                "type": "http.response.start",
                                "status": self.status_code,
                                "headers": self.raw_headers,
                            }
                        )
                        started = True
                    body = (event + "\n").encode()
                    await send({"type": "http.response.body", "body": body, "more_body": True})
            await send({"type": "http.response.body", "body": b""})

        async def disconnected() -> None:
            while (await receive())["type"] != "http.disconnect":
                pass

        writer = asyncio.create_task(write())
        watcher = asyncio.create_task(disconnected())
        try:
            await asyncio.wait({writer, watcher}, return_when=asyncio.FIRST_COMPLETED)
        finally:
            writer.cancel()
            watcher.cancel()
            await asyncio.gather(writer, watcher, return_exceptions=True)
        error = None if writer.cancelled() else writer.exception()
        if error and not isinstance(error, OSError):  # OSError: the client went away mid-send
            raise error
        if not started:  # gone before the first event: nobody reads this, but the access log does
            with suppress(OSError):
                await send({"type": "http.response.start", "status": 499, "headers": []})
                await send({"type": "http.response.body", "body": b""})
