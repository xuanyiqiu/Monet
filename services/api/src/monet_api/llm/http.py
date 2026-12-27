"""POST helper for LLM providers: classifies failures (429 rate limited, 5xx/timeout unavailable)."""

import asyncio
import json as jsonlib
import logging
import re
from collections.abc import AsyncIterator

import httpx

from monet_api.llm.base import LLMError, LLMRateLimited, LLMUnavailable

log = logging.getLogger(__name__)
RETRY_STATUS = {408, 500, 502, 503, 504}
_ERROR_CODE = re.compile(r"[A-Za-z0-9_.-]{1,40}")
_RETRY_DELAY = re.compile(r'"retryDelay"\s*:\s*"(\d+(?:\.\d+)?)s"')


async def post_with_retry(
    client: httpx.AsyncClient,
    url: str,
    *,
    json: dict,
    headers: dict[str, str],
    retries: int = 2,
    backoff_s: float = 0.8,
    label: str = "llm",
) -> httpx.Response:
    """POST once. 5xx and timeouts raise LLMUnavailable right away (the caller fails over to the next
    model instead of waiting) when `retries=0`, which is the mode for providers inside a fallback chain
    (a dropped connection still gets one immediate retry). With `retries` > 0 (default, for providers that
    run without a chain) 5xx, timeouts and connection errors back off and retry."""
    transport_left = 1
    attempt = 0
    while True:
        try:
            r = await client.post(url, json=json, headers=headers)
        except httpx.TimeoutException as e:
            if attempt < retries:
                await asyncio.sleep(backoff_s * (2**attempt))
                attempt += 1
                continue
            raise LLMUnavailable(f"{label} timeout: {type(e).__name__}", "timeout") from e
        except httpx.TransportError as e:
            if attempt < retries:
                await asyncio.sleep(backoff_s * (2**attempt))
                attempt += 1
                continue
            if transport_left > 0:
                transport_left -= 1
                continue
            raise LLMUnavailable(f"{label} {type(e).__name__}", "connection") from e
        except httpx.HTTPError as e:
            raise LLMUnavailable(f"{label} {type(e).__name__}", "connection") from e
        if r.status_code == 200:
            return r
        error = status_error(r.status_code, r.text, r.headers.get("retry-after"), label)
        if isinstance(error, LLMUnavailable) and attempt < retries:
            await asyncio.sleep(backoff_s * (2**attempt))
            attempt += 1
            continue
        raise error


def status_error(status: int, body: str, retry_after: str | None, label: str) -> LLMError:
    """The LLMError for a failed status: rate limited, unavailable (worth another model) or plain."""
    # the body is read for its code only: an error reply may quote the request, which is user text
    message = f"{label} HTTP {status}{_error_code(body)}"
    if status == 429:
        wait = retry_after or (m.group(1) if (m := _RETRY_DELAY.search(body)) else None)
        try:
            seconds = min(120.0, max(1.0, float(wait))) if wait else 30.0
        except ValueError:
            seconds = 30.0
        return LLMRateLimited(message, seconds)
    if status not in RETRY_STATUS:
        return LLMError(message)
    return LLMUnavailable(message, str(status))


def _error_code(body: str) -> str:
    """ " RESOURCE_EXHAUSTED" and the like out of an error reply, or "" when it has no plain code."""
    try:
        error = jsonlib.loads(body)["error"]
        code = error.get("status") or error.get("code") or error.get("type")
    except (ValueError, TypeError, KeyError, AttributeError):
        return ""
    return f" {code}" if isinstance(code, str) and _ERROR_CODE.fullmatch(code) else ""


async def stream_sse(
    client: httpx.AsyncClient, url: str, *, json: dict, headers: dict[str, str], label: str = "llm"
) -> AsyncIterator[str]:
    """POST once and yield the `data:` payloads of a server-sent event stream. No retries."""
    try:
        async with client.stream("POST", url, json=json, headers=headers) as r:
            if r.status_code != 200:
                body = (await r.aread()).decode(errors="replace")
                raise status_error(r.status_code, body, r.headers.get("retry-after"), label)
            tail = ""
            # split on "\n" only: JSON may carry U+2028 and friends unescaped
            async for chunk in r.aiter_text():
                *lines, tail = (tail + chunk).split("\n")
                for line in lines:
                    if line.startswith("data:"):
                        yield line[5:].strip()
            if tail.startswith("data:"):
                yield tail[5:].strip()
    except httpx.TimeoutException as e:
        raise LLMUnavailable(f"{label} timeout: {type(e).__name__}", "timeout") from e
    except httpx.HTTPError as e:
        raise LLMUnavailable(f"{label} {type(e).__name__}", "connection") from e
