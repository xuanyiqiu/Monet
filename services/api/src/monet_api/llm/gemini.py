import json
from collections.abc import AsyncIterator
from contextlib import aclosing

import httpx

from monet_api.llm.base import LLMError, LLMTruncated, LLMUnavailable, current_depth, parse_json_object
from monet_api.llm.http import post_with_retry, status_error, stream_sse

_URL = "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
_STREAM_URL = "https://generativelanguage.googleapis.com/v1beta/models/{model}:streamGenerateContent?alt=sse"


class GeminiProvider:
    name = "gemini"

    def __init__(
        self,
        api_key: str,
        model: str,
        timeout_s: float,
        temperature: float,
        client: httpx.AsyncClient | None = None,
        thinking_budget: int | None = None,
        max_output_tokens: dict[str, int | None] | None = None,
        fail_fast: bool = True,
    ) -> None:
        self.model = model
        self._thinking_budget = thinking_budget
        self._max_output = max_output_tokens or {}
        self._retries = 0 if fail_fast else 2  # fail_fast: a fallback chain moves to the next model instead
        self._key = api_key
        self._temperature = temperature
        self._client = client or httpx.AsyncClient(timeout=timeout_s)

    def _body(self, system: str, user: str, config: dict) -> dict:
        config["temperature"] = self._temperature
        if self._thinking_budget is not None:
            config["thinkingConfig"] = {"thinkingBudget": self._thinking_budget}
        if cap := self._max_output.get(current_depth()):
            config["maxOutputTokens"] = cap
        return {
            "systemInstruction": {"parts": [{"text": system}]},
            "contents": [{"role": "user", "parts": [{"text": user}]}],
            "generationConfig": config,
        }

    async def stream_text(self, system: str, user: str) -> AsyncIterator[str]:
        """Plain-text answer in pieces. Returns only when the model says it finished."""
        finished = None
        events = stream_sse(
            self._client,
            _STREAM_URL.format(model=self.model),
            json=self._body(system, user, {}),
            headers={"x-goog-api-key": self._key},
            label="gemini",
        )
        async with aclosing(events):
            async for data in events:
                try:
                    event = json.loads(data)
                    if error := event.get("error"):
                        raise status_error(int(error.get("code", 0)), data, None, "gemini")
                    if blocked := (event.get("promptFeedback") or {}).get("blockReason"):
                        raise LLMError(f"gemini {self.model} blocked the prompt: {blocked}")
                    cand = (event.get("candidates") or [{}])[0]
                    parts = cand.get("content", {}).get("parts", [])
                    text = "".join(p.get("text", "") for p in parts if not p.get("thought"))
                except (ValueError, TypeError, AttributeError) as e:
                    raise LLMError(f"gemini unexpected stream event ({len(data)} chars)") from e
                if text:
                    yield text
                finished = cand.get("finishReason") or finished
        if finished == "MAX_TOKENS":
            raise LLMTruncated(f"gemini {self.model} hit the output cap")
        if finished is None:
            raise LLMUnavailable(f"gemini {self.model} stream was cut", "connection")
        if finished != "STOP":
            raise LLMError(f"gemini {self.model} stopped: {finished}")

    async def complete_json(self, system: str, user: str) -> dict:
        body = self._body(system, user, {"responseMimeType": "application/json"})
        r = await post_with_retry(
            self._client,
            _URL.format(model=self.model),
            json=body,
            headers={"x-goog-api-key": self._key},
            retries=self._retries,
            label="gemini",
        )
        try:
            cand = r.json()["candidates"][0]
            if cand.get("finishReason") == "MAX_TOKENS":
                raise LLMTruncated(f"gemini {self.model} hit the output cap")
            parts = cand["content"]["parts"]
        except (KeyError, IndexError, ValueError) as e:
            raise LLMError(f"gemini unexpected response ({len(r.text)} chars)") from e
        return parse_json_object("".join(p.get("text", "") for p in parts))
