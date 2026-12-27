import json
from collections.abc import AsyncIterator
from contextlib import aclosing

import httpx

from monet_api.llm.base import LLMError, LLMTruncated, LLMUnavailable, current_depth, parse_json_object
from monet_api.llm.http import post_with_retry, stream_sse


class OpenAICompatProvider:
    """Any /chat/completions API: Groq, DeepSeek, Qwen (DashScope), OpenRouter, Ollama..."""

    name = "openai_compat"

    def __init__(
        self,
        base_url: str,
        api_key: str | None,
        model: str,
        timeout_s: float,
        temperature: float,
        client: httpx.AsyncClient | None = None,
        max_tokens: dict[str, int | None] | None = None,
        json_mode: bool = True,
        fail_fast: bool = False,
    ) -> None:
        self.model = model
        self._max_tokens = max_tokens or {}
        self._json_mode = json_mode
        self._retries = 0 if fail_fast else 2  # fail_fast: inside a fallback chain, move on instead
        self._url = base_url.rstrip("/") + "/chat/completions"
        self._headers = {"Authorization": f"Bearer {api_key}"} if api_key else {}
        self._temperature = temperature
        self._client = client or httpx.AsyncClient(timeout=timeout_s)

    def _body(self, system: str, user: str) -> dict:
        body = {
            "model": self.model,
            "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}],
            "temperature": self._temperature,
        }
        if cap := self._max_tokens.get(current_depth()):
            body["max_tokens"] = cap
        return body

    async def stream_text(self, system: str, user: str) -> AsyncIterator[str]:
        """Plain-text answer in pieces. Returns only when the model says it finished."""
        finished = None
        events = stream_sse(
            self._client,
            self._url,
            json={**self._body(system, user), "stream": True},
            headers=self._headers,
        )
        async with aclosing(events):
            async for data in events:
                if data == "[DONE]":
                    finished = finished or "stop"
                    break
                try:
                    choice = (json.loads(data).get("choices") or [{}])[0]
                    text = (choice.get("delta") or {}).get("content")
                except (ValueError, TypeError, AttributeError) as e:
                    raise LLMError(f"llm unexpected stream event ({len(data)} chars)") from e
                if text:
                    yield text
                finished = choice.get("finish_reason") or finished
        if finished == "length":
            raise LLMTruncated(f"{self.name} {self.model} hit the output cap")
        if finished is None:
            raise LLMUnavailable(f"{self.name} {self.model} stream was cut", "connection")
        if finished != "stop":
            raise LLMError(f"{self.name} {self.model} stopped: {finished}")

    async def complete_json(self, system: str, user: str) -> dict:
        body = self._body(system, user)
        if self._json_mode:
            body["response_format"] = {"type": "json_object"}
        r = await post_with_retry(
            self._client, self._url, json=body, headers=self._headers, retries=self._retries, label="llm"
        )
        try:
            choice = r.json()["choices"][0]
            if choice.get("finish_reason") == "length":
                raise LLMTruncated(f"{self.name} {self.model} hit the output cap")
            content = choice["message"]["content"]
        except (KeyError, IndexError, ValueError) as e:
            raise LLMError(f"llm unexpected response ({len(r.text)} chars)") from e
        return parse_json_object(content)
