import httpx

from monet_api.llm.base import LLMError, LLMTruncated, current_depth, parse_json_object
from monet_api.llm.http import post_with_retry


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

    async def complete_json(self, system: str, user: str) -> dict:
        body = {
            "model": self.model,
            "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}],
            "temperature": self._temperature,
        }
        if self._json_mode:
            body["response_format"] = {"type": "json_object"}
        if cap := self._max_tokens.get(current_depth()):
            body["max_tokens"] = cap
        r = await post_with_retry(
            self._client, self._url, json=body, headers=self._headers, retries=self._retries, label="llm"
        )
        try:
            choice = r.json()["choices"][0]
            if choice.get("finish_reason") == "length":
                raise LLMTruncated(f"{self.name} {self.model} hit the output cap")
            content = choice["message"]["content"]
        except (KeyError, IndexError, ValueError) as e:
            raise LLMError(f"llm unexpected response: {r.text[:300]}") from e
        return parse_json_object(content)
