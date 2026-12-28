import logging
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from pathlib import Path
from uuid import UUID

import redis
from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse

from monet_api import __version__, db, errors
from monet_api.annotator import Annotator
from monet_api.auth import RateLimiter, RedisRateLimiter
from monet_api.cache import MemoryCache, TieredCache
from monet_api.config import Settings, get_settings
from monet_api.documents.service import PROCESS_JOB, DocumentService
from monet_api.documents.store import (
    BlobStore,
    DocumentRepo,
    LocalBlobStore,
    MemoryDocumentRepo,
    SupabaseBlobStore,
)
from monet_api.feedback import MemoryFeedbackRepo
from monet_api.jobs import Job, PgJobQueue, Worker
from monet_api.llm import LLMProvider, build_provider
from monet_api.llm.streaming import LineStreamer
from monet_api.nlp.lexicon import Lexicon, load_lexicon
from monet_api.nlp.tokenize import Tokenizer
from monet_api.observability import InstrumentedProvider, Metrics, ObservabilityMiddleware, configure_logging
from monet_api.routers import core, documents, ops

log = logging.getLogger("monet")
_STATIC = Path(__file__).parent / "static"

_shared: dict[str, object] = {}


def shared_nlp(settings: Settings) -> tuple[Lexicon, Tokenizer]:
    """Lexicon + jieba take ~1-2 s to build; share them across app instances (tests create many)."""
    key = f"{settings.lexicon_dir}|{settings.chengyu_path}"
    if key not in _shared:
        lexicon = load_lexicon(settings.lexicon_dir, settings.chengyu_path)
        _shared[key] = (lexicon, Tokenizer(lexicon.words(), cache_dir=settings.cache_dir))
    return _shared[key]  # type: ignore[return-value]


def build_blob_store(settings: Settings) -> BlobStore:
    if settings.supabase_url and settings.supabase_service_key:
        return SupabaseBlobStore(
            settings.supabase_url, settings.supabase_service_key, settings.supabase_bucket
        )
    return LocalBlobStore(settings.blob_dir)


def build_rate_limiter(settings: Settings) -> RateLimiter | RedisRateLimiter:
    if settings.redis_url:
        return RedisRateLimiter(
            redis.Redis.from_url(settings.redis_url, socket_connect_timeout=0.2, socket_timeout=0.2),
            settings.rate_limit_per_minute,
        )
    return RateLimiter(settings.rate_limit_per_minute)


def create_app(settings: Settings | None = None, llm: LLMProvider | None = None) -> FastAPI:
    settings = settings or get_settings()
    engine = db.create_engine(settings.database_url) if settings.database_url else None

    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        worker = None
        if engine is not None:
            await db.upgrade(settings.database_url)  # idempotent; same path in dev and prod
            docs = app.state.documents

            async def process_document(payload: dict, job: Job) -> None:
                await docs.process(UUID(payload["doc_id"]), last_attempt=job.attempts >= job.max_attempts)

            worker = Worker(app.state.queue, {PROCESS_JOB: process_document})
            worker.start()
        yield
        if worker is not None:
            await worker.stop()
        await app.state.documents.join()
        closer = getattr(app.state.documents.blobs, "aclose", None)
        if closer is not None:
            await closer()
        if engine is not None:
            await engine.dispose()

    app = FastAPI(
        lifespan=lifespan,
        title="Monet API",
        version=__version__,
        docs_url="/docs" if settings.is_dev else None,
        redoc_url=None,
    )
    if settings.env != "test":
        configure_logging(settings.log_json if settings.log_json is not None else settings.env == "prod")
    lexicon, tokenizer = shared_nlp(settings)
    metrics = Metrics()
    app.state.settings = settings
    app.state.metrics = metrics
    provider = InstrumentedProvider(llm, metrics) if llm else build_provider(settings, metrics)
    streamer = LineStreamer(
        provider,
        first_line_s=settings.llm_stream_first_line_s,
        stall_s=settings.llm_stream_stall_s,
        deadline_s=settings.llm_deadline_fast_s or 30.0,
        max_calls=settings.llm_stream_max_calls,
        gloss_s=settings.llm_stream_gloss_s,
        on_hedge=lambda kind: metrics.inc("monet_llm_hedges_total", kind=kind),
    )
    app.state.annotator = Annotator(
        lexicon,
        tokenizer,
        provider,
        TieredCache(MemoryCache(), settings.redis_url),
        lines_per_call=settings.lines_per_llm_call,
        lines_concurrency=settings.lines_llm_concurrency,
        metrics=metrics,
        streamer=streamer,
    )
    app.state.rate_limiter = build_rate_limiter(settings)
    repo: DocumentRepo = db.PgDocumentRepo(engine) if engine is not None else MemoryDocumentRepo()
    app.state.queue = PgJobQueue(engine) if engine is not None else None
    app.state.feedback = db.PgFeedbackRepo(engine) if engine is not None else MemoryFeedbackRepo()
    app.state.documents = DocumentService(
        repo, build_blob_store(settings), app.state.annotator, settings.max_pages, app.state.queue
    )

    errors.install(app, expose_errors=settings.is_dev)
    if settings.cors_origins:
        app.add_middleware(
            CORSMiddleware, allow_origins=settings.cors_origins, allow_methods=["*"], allow_headers=["*"]
        )
    app.include_router(core.router)
    app.include_router(documents.router)
    app.include_router(ops.router)
    app.add_middleware(ObservabilityMiddleware, metrics=metrics)  # added last: outermost, sees every request

    if settings.auth_mode == "dev":

        @app.get("/playground", include_in_schema=False)
        async def playground() -> FileResponse:
            return FileResponse(_STATIC / "playground.html")

    return app


def run() -> None:
    import uvicorn

    # Logging is configured by create_app (JSON in prod); our middleware replaces uvicorn's access log.
    uvicorn.run(
        create_app(),
        host="0.0.0.0",  # noqa: S104 (the emulator reaches the host via 10.0.2.2)
        port=8000,
        log_config=None,
        access_log=False,
    )
