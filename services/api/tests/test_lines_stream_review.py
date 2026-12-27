"""A-23 review: no user text in logs, a cache that never answers, lines lost or left out."""

import asyncio
import json
import logging

import httpx
import pytest

from monet_api.annotator import Annotator
from monet_api.cache import MemoryCache, TieredCache
from monet_api.config import Settings
from monet_api.llm.base import LLMRateLimited, LLMTruncated, LLMUnavailable
from monet_api.llm.factory import build_provider
from monet_api.llm.gemini import GeminiProvider
from monet_api.llm.openai_compat import OpenAICompatProvider
from monet_api.llm.streaming import LineStreamer

from .test_lines_stream import Model, answered, chain_of, collect, idle, req

SECRET = "PIN4321secret"


@pytest.fixture
def make(nlp):
    def build(llm, *, cache=None, **timers):
        cfg = dict(first_line_s=0.5, stall_s=0.5, deadline_s=1.0)
        streamer = LineStreamer(llm, **{**cfg, **timers})
        return Annotator(*nlp, llm, cache or MemoryCache(), streamer=streamer)

    return build


# ---- 1. nothing the model or the screen says reaches the log


def reply(status=200, body=b""):
    return lambda request: httpx.Response(status, content=body)


def broken(request):
    raise httpx.RemoteProtocolError(f"illegal chunk header: {SECRET}")


CUT = f'data: {{"candidates":[{{"content":{{"parts":[{{"text":"{SECRET}"'.encode()
ECHO = json.dumps({"error": {"code": 400, "status": "INVALID_ARGUMENT", "message": SECRET}}).encode()
FAILURES = {
    "cut event": reply(body=CUT),
    "odd event": reply(body=f'data: ["{SECRET}"]\n\n'.encode()),
    "error event": reply(body=f'data: {{"error":{{"code":503,"message":"{SECRET}"}}}}\n\n'.encode()),
    "odd response": reply(body=json.dumps({"unexpected": SECRET}).encode()),
    "not json": reply(body=SECRET.encode()),
    "400": reply(400, ECHO),
    "429": reply(429, ECHO),
    "503": reply(503, ECHO),
    "transport": broken,
}


def assert_not_logged(caplog):
    formatter = logging.Formatter()
    for record in caplog.records:
        assert SECRET not in formatter.format(record), record.name
        assert SECRET not in str(record.__dict__), record.name


@pytest.mark.parametrize("vendor", ["gemini", "openai_compat"])
@pytest.mark.parametrize("failure", FAILURES)
async def test_provider_failures_log_no_text(make, caplog, vendor, failure):
    client = httpx.AsyncClient(transport=httpx.MockTransport(FAILURES[failure]))
    if vendor == "gemini":
        llm = GeminiProvider("K", "g", 5, 0.2, client=client)
    else:
        llm = OpenAICompatProvider("http://h/v1", "k", "m", 5, 0.2, client=client, fail_fast=True)
    with caplog.at_level(logging.DEBUG):
        a = make(llm)
        assert await collect(a, req(SECRET)) == [("l0", "")]
        assert (await a.annotate_lines(req(SECRET))).lines[0].translation == ""
    assert caplog.records
    assert_not_logged(caplog)


async def test_unexpected_errors_log_their_type_and_place_only(make, caplog):
    llm = Model("a", [RuntimeError(SECRET)])
    with caplog.at_level(logging.DEBUG):
        assert await collect(make(llm), req("甲")) == [("l0", "")]
    assert any("RuntimeError" in r.getMessage() for r in caplog.records)
    assert_not_logged(caplog)


# ---- 2. a cache that never answers


class Stuck(MemoryCache):
    def __init__(self, *, get=False, set=False):
        super().__init__()
        self.stuck_get, self.stuck_set = get, set

    async def get(self, key):
        if self.stuck_get:
            await asyncio.Event().wait()
        return await super().get(key)

    async def set(self, key, value, ttl_s=60):
        if self.stuck_set:
            await asyncio.Event().wait()
        await super().set(key, value, ttl_s)


@pytest.mark.parametrize("kw", [{"get": True}, {"set": True}])
async def test_stuck_cache_holds_up_neither_path(make, kw):
    a = make(Model("a"), cache=Stuck(**kw))
    assert await asyncio.wait_for(collect(a, req("甲", "乙")), 2) == answered("a", "甲", "乙")
    await asyncio.sleep(0)
    assert idle(a)

    class Json:
        name = model = "json"

        async def complete_json(self, system, user):
            lines = json.loads(user)["lines"]
            return {"lines": [{"id": x["id"], "translation": "J"} for x in lines]}

    a = make(Json(), cache=Stuck(**kw))
    assert (await asyncio.wait_for(a.annotate_lines(req("甲")), 2)).lines[0].translation == "J"
    assert idle(a)


def test_redis_cache_client_has_short_timeouts():
    cache = TieredCache(MemoryCache(), "redis://127.0.0.1:1/0")  # never connects
    kwargs = cache._redis.connection_pool.connection_kwargs
    assert (kwargs.get("socket_timeout"), kwargs.get("socket_connect_timeout")) == (0.2, 0.2)


# ---- 3. one model, broken answer


@pytest.mark.parametrize("error", [LLMTruncated("cap"), LLMUnavailable("cut", "connection")])
@pytest.mark.parametrize("chained", [False, True])
async def test_only_model_is_asked_again_for_the_rest(make, error, chained):
    llm = Model("a", [1, error], ["rest"])
    a = make(chain_of(llm) if chained else llm)
    assert await collect(a, req("甲", "乙", "丙")) == answered("a", "甲", "乙", "丙")
    assert llm.calls == 2 and llm.texts(1) == ["乙", "丙"]


async def test_only_model_is_not_hammered_without_progress(make):
    llm = Model("a", [LLMUnavailable("busy", "503")])
    assert await collect(make(llm), req("甲")) == [("l0", "")]
    assert llm.calls == 2


async def test_only_model_is_not_asked_again_after_429(make):
    llm = Model("a", [1, LLMRateLimited("q", 30)])
    assert await collect(make(chain_of(llm)), req("甲", "乙")) == [("l0", "a:甲"), ("l1", "")]
    assert llm.calls == 1


# ---- 4. output cap of a streamed screen


async def test_stream_has_its_own_output_cap(make):
    caps = []

    def handler(request):
        caps.append(json.loads(request.content)["generationConfig"]["maxOutputTokens"])
        return httpx.Response(503)

    s = Settings(
        llm_provider="gemini",
        llm_api_key="k",
        llm_model="solo",
        llm_fallback_models=[],
        llm_fast_models=["solo"],
        _env_file=None,
    )
    chain = build_provider(s)
    chain.providers[0]._client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    await collect(make(chain), req("甲"))
    assert set(caps) == {8192}
    assert s.llm_max_output_tokens_fast == 2048


# ---- 5. lines the model leaves out


class Skips(Model):
    """Ends cleanly, leaving out the texts in `never`, and `once` on the first call only."""

    def __init__(self, *, once=(), never=()):
        super().__init__("a")
        self.once, self.never = once, never

    async def stream_text(self, system, user):
        lines = json.loads(user)["lines"]
        self.asked.append(lines)
        skipped = (*self.never, *(self.once if self.calls == 1 else ()))
        for n, text, *_ in lines:
            if text not in skipped:
                yield f"{n}|a:{text}\n"


async def test_left_out_lines_are_asked_for_once_more(make):
    llm = Skips(once=("乙",))
    assert sorted(await collect(make(llm), req("甲", "乙", "丙"))) == answered("a", "甲", "乙", "丙")
    assert llm.calls == 2 and llm.texts(1) == ["乙"]


async def test_lines_left_out_twice_stay_empty(make):
    llm = Skips(never=("乙",))
    res = await collect(make(chain_of(llm, Model("b"))), req("甲", "乙"))
    assert res == [("l0", "a:甲"), ("l1", "")]
    assert llm.calls == 2 and llm.texts(1) == ["乙"]


async def test_an_empty_answer_is_retried_once_on_another_model(make):
    first, second, third = Skips(never=("甲",)), Model("b", ["no numbers here\n"]), Model("c")
    assert await collect(make(chain_of(first, second, third)), req("甲")) == [("l0", "")]
    assert (first.calls, second.calls, third.calls) == (1, 1, 0)


# ---- Spanish, English and mixed lines come through retries intact


MIXED = ("¿Qué onda, güey?", "¡Mañana será otro día, señor!", "no cap, that's lowkey mid | fr", "我emo了 lol")


@pytest.mark.parametrize("error", [LLMTruncated("cap"), None])
async def test_accents_and_mixed_lines_survive_a_second_call(make, error):
    class Cut(Model):
        """First call: one line, then truncated, or a clean end with the rest left out."""

        async def stream_text(self, system, user):
            lines = json.loads(user)["lines"]
            self.asked.append(lines)
            for n, text, *_ in lines if self.calls > 1 else lines[:1]:
                yield f"{n}|{self.name}:{text}\n"
            if self.calls == 1 and error:
                raise error

    llm = Cut("a")
    res = await collect(make(llm), req(*MIXED))
    assert sorted(res) == [(f"l{i}", f"stub:{t}") for i, t in enumerate(MIXED)]
    assert llm.calls == 2 and llm.texts(1) == list(MIXED[1:])
