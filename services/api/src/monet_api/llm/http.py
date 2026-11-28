"""POST helper for LLM providers: classifies failures (429 rate limited, 5xx/timeout unavailable)."""

import asyncio
import logging
import re

import httpx

from monet_api.llm.base import LLMError, LLMRateLimited, LLMUnavailable

log = logging.getLogger(__name__)
RETRY_STATUS = {408, 500, 502, 503, 504}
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
            raise LLMUnavailable(f"{label} {type(e).__name__}: {e}".rstrip(": "), "connection") from e
        except httpx.HTTPError as e:
            raise LLMUnavailable(f"{label} {type(e).__name__}: {e}".rstrip(": "), "connection") from e
        if r.status_code == 200:
            return r
        last = f"HTTP {r.status_code}: {r.text[:300]}"
        if r.status_code == 429:
            wait = r.headers.get("retry-after") or (
                m.group(1) if (m := _RETRY_DELAY.search(r.text)) else None
            )
            try:
                retry_after = min(120.0, max(1.0, float(wait))) if wait else 30.0
            except ValueError:
                retry_after = 30.0
            raise LLMRateLimited(f"{label} {last}", retry_after)
        if r.status_code not in RETRY_STATUS:
            raise LLMError(f"{label} {last}")
        if attempt < retries:
            await asyncio.sleep(backoff_s * (2**attempt))
            attempt += 1
            continue
        raise LLMUnavailable(f"{label} {last}", str(r.status_code))
