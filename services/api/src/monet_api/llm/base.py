import json
import re
import traceback
from collections.abc import Iterator
from contextlib import contextmanager
from contextvars import ContextVar
from typing import Protocol


class LLMError(Exception):
    """Provider failed (network, quota, invalid output). Callers degrade gracefully."""


class LLMRateLimited(LLMError):
    """Quota or rate limit hit (HTTP 429). Retrying the same model right away is pointless."""

    def __init__(self, message: str, retry_after: float = 30.0) -> None:
        super().__init__(message)
        self.retry_after = retry_after


class LLMUnavailable(LLMError):
    """Model overloaded or unreachable (HTTP 5xx, timeout, connection error). `kind` is "503", "timeout"...

    Retrying the same model inside one request only adds latency: callers move to the next model and
    mark this one unhealthy for a cool-down.
    """

    def __init__(self, message: str, kind: str = "unavailable") -> None:
        super().__init__(message)
        self.kind = kind


class LLMTruncated(LLMError):
    """The model hit its output cap (finish reason MAX_TOKENS): the JSON is cut, try another model."""


def describe_error(e: BaseException) -> str:
    """For logs: the type and where it was raised. Never the message, which may quote the text being
    translated or the model's answer."""
    return f"{type(e).__name__}\n{''.join(traceback.format_tb(e.__traceback__))}".rstrip()


_depth: ContextVar[str] = ContextVar("llm_depth", default="full")


def current_depth() -> str:
    """ "fast" (Lens lines, Select) or "full": picks model order, hedge threshold, deadline, output cap.
    "stream" (a streamed screen) only picks the output cap."""
    return _depth.get()


@contextmanager
def depth_scope(depth: str) -> Iterator[None]:
    token = _depth.set(depth)
    try:
        yield
    finally:
        _depth.reset(token)


class LLMProvider(Protocol):
    name: str
    model: str

    async def complete_json(self, system: str, user: str) -> dict:
        """Return the model's JSON object answer for a system prompt + JSON user payload."""
        ...


_FENCE = re.compile(r"^```(?:json)?\s*|\s*```$", re.MULTILINE)


def parse_json_object(raw: str) -> dict:
    """Parse a model reply that should be a JSON object, tolerating markdown fences."""
    text = _FENCE.sub("", raw.strip())
    try:
        data = json.loads(text)
    except json.JSONDecodeError:
        start, end = text.find("{"), text.rfind("}")
        if start < 0 or end <= start:
            raise LLMError("model reply is not JSON") from None
        try:
            data = json.loads(text[start : end + 1])
        except json.JSONDecodeError as e:
            raise LLMError(f"model reply is not JSON: {e}") from e
    if not isinstance(data, dict):
        raise LLMError("model reply is not a JSON object")
    return data
