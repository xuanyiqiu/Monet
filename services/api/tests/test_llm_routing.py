"""LLM routing: fail fast on overload, circuit breaker, per-depth order, hedging caps, deadline, output cap."""

import asyncio
import json
import time

import httpx
import pytest

from monet_api.annotator import Annotator
from monet_api.cache import MemoryCache
from monet_api.config import Settings
from monet_api.llm.base import LLMError, LLMRateLimited, LLMUnavailable, depth_scope
from monet_api.llm.fallback import FallbackProvider
from monet_api.llm.gemini import GeminiProvider
from monet_api.llm.http import post_with_retry
from monet_api.schemas import AnnotateLinesRequest, Lang


class Stub:
    def __init__(self, model, result=None, error=None, delay=0.0):
        self.name, self.model = "stub", model
        self.result, self.error, self.delay = result or {"who": model}, error, delay
        self.calls = 0
        self.inflight = 0
        self.cancelled = 0

    async def complete_json(self, system, user):
        self.calls += 1
        self.inflight += 1
        try:
            if self.delay:
                await asyncio.sleep(self.delay)
        except asyncio.CancelledError:
            self.cancelled += 1
            raise
        finally:
            self.inflight -= 1
        if self.error:
            raise self.error
        return self.result


def busy():
    return LLMUnavailable("HTTP 503: high demand", "503")


async def test_1_503_fails_over_without_retrying_primary():
    calls = []

    def handler(req):
        calls.append(req.url.path)
        if "primary" in req.url.path:
            return httpx.Response(503, text="high demand")
        body = {"candidates": [{"content": {"parts": [{"text": '{"who": "next"}'}]}}]}
        return httpx.Response(200, json=body)

    def gem(model):
        return GeminiProvider(
            "K", model, 5, 0.2, client=httpx.AsyncClient(transport=httpx.MockTransport(handler))
        )

    chain = FallbackProvider([gem("primary"), gem("next")])
    t = time.monotonic()
    assert await chain.complete_json("s", "{}") == {"who": "next"}
    assert time.monotonic() - t < 0.3  # old code slept 0.8 s + 1.6 s between retries
    assert sum("primary" in c for c in calls) == 1


async def test_http_helper_503_is_one_call_and_unavailable():
    calls = []

    def handler(req):
        calls.append(1)
        return httpx.Response(503, text="busy")

    c = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    with pytest.raises(LLMUnavailable) as ei:
        await post_with_retry(c, "http://x", json={}, headers={}, retries=0)
    assert len(calls) == 1 and ei.value.kind == "503"


async def test_http_helper_timeout_is_unavailable_and_connection_reset_retried_once():
    def timeout(req):
        raise httpx.ReadTimeout("")

    seen = []

    def reset(req):
        seen.append(1)
        raise httpx.ConnectError("reset")

    c1 = httpx.AsyncClient(transport=httpx.MockTransport(timeout))
    with pytest.raises(LLMUnavailable) as ei:
        await post_with_retry(c1, "http://x", json={}, headers={}, retries=0)
    assert ei.value.kind == "timeout"
    c2 = httpx.AsyncClient(transport=httpx.MockTransport(reset))
    with pytest.raises(LLMUnavailable):
        await post_with_retry(c2, "http://x", json={}, headers={}, retries=0)
    assert len(seen) == 2


async def test_2_second_request_within_cooldown_skips_primary():
    now = [0.0]
    primary, backup = Stub("a", error=busy()), Stub("b")
    chain = FallbackProvider([primary, backup], clock=lambda: now[0], unhealthy_cooldown_s=30)
    await chain.complete_json("s", "{}")
    now[0] = 10.0
    for _ in range(3):
        assert await chain.complete_json("s", "{}") == {"who": "b"}
    assert (primary.calls, backup.calls) == (1, 4)


async def test_3_primary_is_tried_again_after_cooldown():
    now = [0.0]
    primary, backup = Stub("a", error=busy()), Stub("b")
    chain = FallbackProvider([primary, backup], clock=lambda: now[0], unhealthy_cooldown_s=30)
    await chain.complete_json("s", "{}")
    primary.error = None
    now[0] = 31.0
    assert await chain.complete_json("s", "{}") == {"who": "a"}
    assert primary.calls == 2


async def test_timeout_also_trips_the_breaker():
    now = [0.0]
    primary, backup = Stub("a", error=LLMUnavailable("t", "timeout")), Stub("b")
    chain = FallbackProvider([primary, backup], clock=lambda: now[0])
    await chain.complete_json("s", "{}")
    await chain.complete_json("s", "{}")
    assert primary.calls == 1


async def test_4_all_cooling_down_tries_the_one_that_recovers_first():
    now = [0.0]
    a, b = Stub("a", error=LLMRateLimited("q", 60)), Stub("b", error=busy())  # b cools for 30 s
    chain = FallbackProvider([a, b], clock=lambda: now[0], unhealthy_cooldown_s=30)
    with pytest.raises(LLMError):
        await chain.complete_json("s", "{}")
    b.error = None
    now[0] = 1.0  # both cooling: b ends at 30, a at 60
    assert await chain.complete_json("s", "{}") == {"who": "b"}
    assert (a.calls, b.calls) == (1, 2)


async def test_5_depth_selects_model_order():
    a, b, c = Stub("a"), Stub("b"), Stub("c")
    chain = FallbackProvider([a, b, c], orders={"full": ["a", "b", "c"], "fast": ["c", "a", "b"]})
    with depth_scope("fast"):
        assert await chain.complete_json("s", "{}") == {"who": "c"}
    with depth_scope("full"):
        assert await chain.complete_json("s", "{}") == {"who": "a"}
    assert (a.calls, b.calls, c.calls) == (1, 0, 1)


def test_settings_defaults():
    s = Settings(_env_file=None)
    assert s.llm_fast_models[0] == "gemini-3.1-flash-lite"
    assert (s.llm_hedge_after_fast_s, s.llm_hedge_after_s) == (2.5, 4.0)
    assert (s.llm_deadline_fast_s, s.llm_deadline_full_s) == (10.0, 20.0)
    assert (s.llm_unhealthy_cooldown_s, s.lines_per_llm_call) == (30.0, 10)


async def test_6_hedge_threshold_per_depth_skips_cooling_models_and_caps_inflight():
    # thresholds scaled down: fast 0.1 s, full 0.4 s
    hedge = {"fast": 0.1, "full": 0.4}
    slow = Stub("slow", delay=0.3)
    quick = Stub("quick", delay=0.0)
    chain = FallbackProvider([slow, quick], hedge_by_depth=hedge)
    with depth_scope("fast"):
        t = time.monotonic()
        assert await chain.complete_json("s", "{}") == {"who": "quick"}
        assert 0.08 < time.monotonic() - t < 0.25  # hedged at the fast threshold
    slow.calls = quick.calls = 0
    with depth_scope("full"):
        assert await chain.complete_json("s", "{}") == {"who": "slow"}  # 0.3 s < 0.4 s: no hedge
    assert quick.calls == 0

    # a cooling-down model never receives a hedge
    now = [0.0]
    dead, sluggish, cool = Stub("dead", error=busy()), Stub("sluggish", delay=0.3), Stub("cool", error=busy())
    chain = FallbackProvider(
        [dead, sluggish, cool], hedge_by_depth={"full": 0.05}, clock=lambda: now[0], unhealthy_cooldown_s=30
    )
    chain._cooldown[id(cool)] = 30.0
    await chain.complete_json("s", "{}")
    assert cool.calls == 0 and sluggish.calls == 1

    # never more than 2 attempts in flight
    peak = 0
    stubs = [Stub(str(i), delay=0.25) for i in range(4)]

    async def watch():
        nonlocal peak
        while True:
            peak = max(peak, sum(s.inflight for s in stubs))
            await asyncio.sleep(0.005)

    w = asyncio.create_task(watch())
    await FallbackProvider(stubs, hedge_after_s=0.03).complete_json("s", "{}")
    w.cancel()
    assert peak == 2


async def test_7_deadline_cancels_everything_and_raises_the_usual_error():
    stubs = [Stub("a", delay=30), Stub("b", delay=30), Stub("c", delay=30)]
    chain = FallbackProvider(stubs, hedge_by_depth={"fast": 0.05}, deadline_by_depth={"fast": 0.25})
    t = time.monotonic()
    with depth_scope("fast"), pytest.raises(LLMError, match="all providers failed.*deadline"):
        await chain.complete_json("s", "{}")
    assert time.monotonic() - t < 0.6
    assert all(s.inflight == 0 for s in stubs) and sum(s.cancelled for s in stubs) >= 2
    assert [x for x in asyncio.all_tasks() if x is not asyncio.current_task()] == []


async def test_8_max_tokens_falls_through_to_next_model():
    sent = []

    def handler(req):
        body = json.loads(req.content)
        sent.append(body["generationConfig"].get("maxOutputTokens"))
        if "cut" in req.url.path:
            cand = {"finishReason": "MAX_TOKENS", "content": {"parts": [{"text": '{"translation": "ha'}]}}
        else:
            cand = {"finishReason": "STOP", "content": {"parts": [{"text": '{"translation": "hi"}'}]}}
        return httpx.Response(200, json={"candidates": [cand]})

    def gem(model):
        return GeminiProvider(
            "K",
            model,
            5,
            0.2,
            client=httpx.AsyncClient(transport=httpx.MockTransport(handler)),
            max_output_tokens={"fast": 1111, "full": 2222},
        )

    chain = FallbackProvider([gem("cut"), gem("ok")])
    with depth_scope("fast"):
        assert await chain.complete_json("s", "{}") == {"translation": "hi"}
    assert sent == [1111, 1111]


class SlowLLM:
    name, model = "slow", "slow-1"

    def __init__(self, delay):
        self.delay, self.calls, self.depths = delay, 0, []

    async def complete_json(self, system, user):
        from monet_api.llm.base import current_depth

        self.calls += 1
        self.depths.append(current_depth())
        await asyncio.sleep(self.delay)
        p = json.loads(user)
        return {
            "lines": [{"id": x["id"], "translation": f"T{x['id']}", "expressions": []} for x in p["lines"]]
        }


async def test_9_lines_chunks_run_concurrently_and_keep_order(nlp):
    lex, tok = nlp
    llm = SlowLLM(0.3)
    a = Annotator(lex, tok, llm, MemoryCache(), lines_per_call=10, lines_concurrency=3)
    lines = [{"id": f"id{i}", "text": f"第{i}行"} for i in range(25)]
    t = time.monotonic()
    res = await a.annotate_lines(AnnotateLinesRequest(lines=lines, target_lang=Lang.en))
    assert llm.calls == 3 and time.monotonic() - t < 0.55  # ~one delay, not three
    assert [ln.id for ln in res.lines] == [f"id{i}" for i in range(25)]
    assert [ln.translation for ln in res.lines] == [f"T{i}" for i in range(25)]
    assert set(llm.depths) == {"fast"}


async def test_lines_screen_context_is_sent_once_and_capped(nlp):
    lex, tok = nlp
    seen = []

    class Spy(SlowLLM):
        async def complete_json(self, system, user):
            seen.append(json.loads(user)["context"])
            return await super().complete_json(system, user)

    a = Annotator(lex, tok, Spy(0), MemoryCache(), lines_per_call=10)
    lines = [{"id": str(i), "text": "很长的一行文字" * 20} for i in range(25)]
    await a.annotate_lines(AnnotateLinesRequest(lines=lines, target_lang=Lang.en))
    assert all(len(c["screen"]) <= 1200 for c in seen)
    seen.clear()
    req = AnnotateLinesRequest(lines=lines[:12], target_lang=Lang.en, context={"surrounding": "around"})
    await Annotator(lex, tok, Spy(0), MemoryCache(), lines_per_call=10).annotate_lines(req)
    assert all("screen" not in c and c["surrounding"] == "around" for c in seen)


async def test_10_guard_429_retry_after_still_respected():
    now = [0.0]
    primary, backup = Stub("a", error=LLMRateLimited("q", 17)), Stub("b")
    chain = FallbackProvider([primary, backup], clock=lambda: now[0], unhealthy_cooldown_s=1)
    await chain.complete_json("s", "{}")
    now[0] = 10.0  # past the 503 cool-down but inside the 429 retry-after
    await chain.complete_json("s", "{}")
    assert primary.calls == 1
    now[0] = 18.0
    await chain.complete_json("s", "{}")
    assert primary.calls == 2


def test_single_model_chain_still_gets_deadlines():
    from monet_api.llm.factory import build_provider

    s = Settings(
        llm_provider="gemini",
        llm_api_key="k",
        llm_model="solo",
        llm_fallback_models=[],
        llm_fast_models=["solo"],
        _env_file=None,
    )
    p = build_provider(s)
    assert isinstance(p, FallbackProvider)
    assert p.deadline_by_depth == {"fast": 10.0, "full": 20.0}


async def test_failed_hedge_refills_the_slot_immediately():
    a = Stub("a", delay=0.5)
    b = Stub("b", error=busy(), delay=0.0)
    c = Stub("c", delay=0.0)
    chain = FallbackProvider([a, b, c], hedge_after_s=0.05, orders={"full": ["a", "b", "c"]})
    t = time.monotonic()
    # b is hedged at 0.05 s and fails at once; c must start right away, not after another 0.05 s interval
    assert await chain.complete_json("s", "{}") == {"who": "c"}
    assert time.monotonic() - t < 0.12 and c.calls == 1


async def test_next_provider_is_chosen_by_current_readiness():
    now = [0.0]
    a, b, c = Stub("a", error=busy()), Stub("b"), Stub("c")
    chain = FallbackProvider([a, b, c], clock=lambda: now[0])
    orig = a.complete_json

    async def a_fails_and_b_goes_down(system, user):
        chain._cooldown[id(b)] = 100.0  # b becomes unhealthy while a's call is in flight
        return await orig(system, user)

    a.complete_json = a_fails_and_b_goes_down
    assert await chain.complete_json("s", "{}") == {"who": "c"}
    assert b.calls == 0


async def test_openai_compat_keeps_backoff_retries_without_a_chain(monkeypatch):
    from monet_api.llm.openai_compat import OpenAICompatProvider

    async def no_sleep(s):
        return None

    monkeypatch.setattr("asyncio.sleep", no_sleep)
    calls = []

    def handler(req):
        calls.append(1)
        if len(calls) < 3:
            return httpx.Response(503, text="busy")
        return httpx.Response(200, json={"choices": [{"message": {"content": '{"x": 1}'}}]})

    p = OpenAICompatProvider(
        "http://h/v1", "k", "m", 5, 0.2, client=httpx.AsyncClient(transport=httpx.MockTransport(handler))
    )
    assert await p.complete_json("s", "{}") == {"x": 1} and len(calls) == 3


async def test_cooldown_is_never_shortened():
    now = [0.0]
    a = Stub("a", error=LLMRateLimited("q", 120))
    chain = FallbackProvider([a, Stub("b")], clock=lambda: now[0], unhealthy_cooldown_s=30)
    await chain.complete_json("s", "{}")  # 429: cooling until t=120
    now[0] = 10.0
    chain._cool(a, chain.unhealthy_cooldown_s)  # a concurrent attempt's 503 would set t=40
    now[0] = 50.0
    assert not chain._ready(a)
