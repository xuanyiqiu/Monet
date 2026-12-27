from functools import lru_cache
from pathlib import Path
from typing import Literal

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict

API_ROOT = Path(__file__).resolve().parents[2]  # services/api
REPO_ROOT = API_ROOT.parents[1] if len(API_ROOT.parents) > 1 else API_ROOT  # in the image API_ROOT is /app


class Settings(BaseSettings):
    """All runtime configuration. Env vars are prefixed with MONET_ (e.g. MONET_LLM_PROVIDER)."""

    model_config = SettingsConfigDict(
        env_prefix="MONET_", env_file=(REPO_ROOT / ".env", API_ROOT / ".env"), extra="ignore"
    )

    env: Literal["dev", "test", "prod"] = "dev"

    # Auth: "dev" accepts `Bearer dev:<user-id>`; "supabase" verifies Supabase JWTs.
    auth_mode: Literal["dev", "supabase"] = "dev"
    supabase_jwt_secret: str | None = None  # HS256 projects
    supabase_url: str | None = None  # https://<ref>.supabase.co ; enables ES256/RS256 via JWKS
    supabase_jwt_audience: str = "authenticated"
    supabase_service_key: str | None = None  # service_role key: enables Supabase Storage
    supabase_bucket: str = "documents"

    # LLM
    llm_provider: Literal["fake", "gemini", "openai_compat"] = "fake"
    llm_model: str = "gemini-3.5-flash"
    # Chain entries: "model" (primary provider) or "<provider>:<model>", e.g. "openai_compat:deepseek-chat".
    llm_fallback_models: list[str] = Field(
        default_factory=lambda: ["gemini-3.1-flash-lite", "gemini-3.8-flash"]
    )
    llm_api_key: str | None = None
    llm_base_url: str | None = None  # openai_compat only, e.g. https://api.groq.com/openai/v1
    llm_timeout_s: float = 30.0
    # Second vendor (OpenAI-compatible: Groq, DeepSeek, Qwen...), used by chain entries "openai_compat:<model>".
    llm_compat_base_url: str | None = None
    llm_compat_api_key: str | None = None  # secret; without it such entries are skipped at startup
    llm_compat_json_mode: bool = True  # send response_format json_object
    # Per-depth routing. "fast" = Lens lines / Select, "full" = explain sheet.
    llm_fast_models: list[str] = Field(
        default_factory=lambda: ["gemini-3.1-flash-lite", "gemini-3.5-flash", "gemini-3.8-flash"]
    )  # model order for fast calls; "full" uses llm_model then llm_fallback_models
    llm_hedge_after_s: float | None = 4.0  # full: start the next model in parallel after this long
    llm_hedge_after_fast_s: float | None = 2.5
    llm_deadline_fast_s: float | None = 10.0  # overall per-call deadline; attempts are cancelled after it
    llm_deadline_full_s: float | None = 20.0
    llm_unhealthy_cooldown_s: float = 30.0  # skip a model this long after a 503 / timeout
    # annotate/lines/stream (the deadline is llm_deadline_fast_s)
    llm_stream_first_line_s: float = 1.2  # no line by then: start a second attempt
    llm_stream_stall_s: float = 2.0  # silent this long: ask again for the missing lines, once
    llm_stream_max_calls: int = Field(4, ge=1)  # model calls per request, everything included
    llm_stream_gloss_s: float = 12.0  # word meanings: this long after the last translation, then give up
    # a streamed screen: up to 50 units of up to 500 characters, so far more than a fast call
    llm_max_output_tokens_stream: int | None = 8192
    llm_max_output_tokens_fast: int | None = 2048  # gemini maxOutputTokens (10 lines with expressions ~1k)
    llm_max_output_tokens_full: int | None = 3072
    llm_temperature: float = 0.2
    llm_thinking_budget: int | None = 0  # gemini: 0 = no hidden reasoning (much faster); None = model default

    # Storage
    database_url: str | None = None  # postgresql+asyncpg://monet:monet@127.0.0.1:54329/monet
    redis_url: str | None = None
    blob_dir: Path = REPO_ROOT / ".data" / "blobs"
    cache_dir: Path = REPO_ROOT / ".data" / "cache"

    # Data
    lexicon_dir: Path = API_ROOT / "data" / "lexicon"
    chengyu_path: Path = API_ROOT / "data" / "generated" / "chengyu.json"

    # Limits
    rate_limit_per_minute: int = 60
    max_upload_mb: int = 25
    max_pages: int = 500
    lines_per_llm_call: int = 10
    lines_llm_concurrency: int = 3  # LLM chunks of one lines request in flight at once

    cors_origins: list[str] = Field(default_factory=list)

    # Observability
    log_json: bool | None = None  # None: JSON lines in prod, readable text otherwise
    metrics_token: str | None = None  # prod: /v1/metrics requires `Bearer <token>`; unset = disabled

    @property
    def is_dev(self) -> bool:
        return self.env in ("dev", "test")


@lru_cache
def get_settings() -> Settings:
    return Settings()
