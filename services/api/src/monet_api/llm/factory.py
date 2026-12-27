import logging
from urllib.parse import urlsplit

from monet_api.config import Settings
from monet_api.llm.base import LLMProvider
from monet_api.llm.fake import FakeProvider
from monet_api.llm.fallback import FallbackProvider
from monet_api.llm.gemini import GeminiProvider
from monet_api.llm.openai_compat import OpenAICompatProvider
from monet_api.observability import InstrumentedProvider, Metrics

log = logging.getLogger(__name__)
_KNOWN = ("gemini", "openai_compat")
_LOCAL_HOSTS = ("localhost", "127.0.0.1", "10.0.2.2")


def parse_model_entry(raw: str, default_provider: str) -> tuple[str, str]:
    """ "openai_compat:deepseek-chat" -> ("openai_compat", "deepseek-chat"); unprefixed -> the primary provider."""
    prov, sep, model = raw.partition(":")
    if sep and prov and model:
        return prov.strip(), model.strip()
    return default_provider, raw.strip()


def _compat_ready(s: Settings) -> bool:
    url = urlsplit(s.llm_compat_base_url or "")
    safe = url.scheme == "https" or (url.scheme == "http" and url.hostname in _LOCAL_HOSTS)
    return bool(s.llm_compat_api_key and url.hostname and safe)


def build_provider(s: Settings, metrics: Metrics | None = None) -> LLMProvider:
    """Build the configured provider. With `metrics`, every leaf model records its own call outcomes."""

    def leaf(p: LLMProvider) -> LLMProvider:
        return InstrumentedProvider(p, metrics) if metrics else p

    if s.llm_provider == "gemini":
        if not s.llm_api_key:
            raise ValueError("MONET_LLM_API_KEY is required for the gemini provider")
        caps = {"fast": s.llm_max_output_tokens_fast, "full": s.llm_max_output_tokens_full}
        skipped: set[str] = set()

        def entry(raw: str) -> str | None:
            """Normalise to "provider/model"; None (warned once per provider) when it cannot be served."""
            prov, model = parse_model_entry(raw, s.llm_provider)
            if prov not in _KNOWN or (prov == "openai_compat" and not _compat_ready(s)):
                if prov not in skipped:
                    skipped.add(prov)
                    log.warning(
                        "llm entries for provider %r are skipped: %s",
                        prov,
                        "unknown provider"
                        if prov not in _KNOWN
                        else "MONET_LLM_COMPAT_* is not configured (key and https base URL needed)",
                    )
                return None
            return f"{prov}/{model}"

        def entries(raws: list[str]) -> list[str]:
            out: list[str] = []
            for raw in raws:
                if (e := entry(raw)) and e not in out:
                    out.append(e)
            return out

        primary = entry(s.llm_model) or f"gemini/{s.llm_model}"
        full_order = [primary, *[m for m in entries(s.llm_fallback_models) if m != primary]]
        fast_given = entries(s.llm_fast_models)
        fast_order = [*fast_given, *[m for m in full_order if m not in fast_given]]
        models = [*full_order, *[m for m in fast_order if m not in full_order]]

        def build(e: str) -> LLMProvider:
            prov, model = e.split("/", 1)
            if prov == "openai_compat":
                return leaf(
                    OpenAICompatProvider(
                        s.llm_compat_base_url or "",
                        s.llm_compat_api_key,
                        model,
                        s.llm_timeout_s,
                        s.llm_temperature,
                        max_tokens=caps,
                        json_mode=s.llm_compat_json_mode,
                        fail_fast=True,
                    )
                )
            return leaf(
                GeminiProvider(
                    s.llm_api_key,
                    model,
                    s.llm_timeout_s,
                    s.llm_temperature,
                    thinking_budget=s.llm_thinking_budget,
                    max_output_tokens=caps,
                )
            )

        providers = [build(e) for e in models]

        # a single model is wrapped too, so the per-depth deadline and hedging still apply
        def on_hedge(kind: str) -> None:
            if metrics:
                metrics.inc("monet_llm_hedges_total", kind=kind)

        return FallbackProvider(
            providers,
            hedge_after_s=s.llm_hedge_after_s,
            on_hedge=on_hedge,
            orders={"full": full_order, "fast": fast_order},
            hedge_by_depth={"fast": s.llm_hedge_after_fast_s, "full": s.llm_hedge_after_s},
            deadline_by_depth={"fast": s.llm_deadline_fast_s, "full": s.llm_deadline_full_s},
            unhealthy_cooldown_s=s.llm_unhealthy_cooldown_s,
            max_inflight_by_depth={"fast": s.llm_max_inflight_fast, "full": s.llm_max_inflight_full},
            same_model_first_by_depth={
                "fast": s.llm_hedge_same_model_fast,
                "full": s.llm_hedge_same_model_full,
            },
        )
    if s.llm_provider == "openai_compat":
        if not s.llm_base_url:
            raise ValueError("MONET_LLM_BASE_URL is required for the openai_compat provider")
        return leaf(
            OpenAICompatProvider(
                s.llm_base_url, s.llm_api_key, s.llm_model, s.llm_timeout_s, s.llm_temperature
            )
        )
    return leaf(FakeProvider())
