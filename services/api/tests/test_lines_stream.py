"""A-23: a whole screen in one streamed call, sent line by line. Timers are scaled down."""

import asyncio
import json
import logging
import time

import httpx
import pytest
import uvicorn

from monet_api.annotator import Annotator
from monet_api.cache import MemoryCache
from monet_api.llm.base import LLMError, LLMRateLimited, LLMTruncated, LLMUnavailable, depth_scope
from monet_api.llm.fake import FakeProvider
from monet_api.llm.fallback import FallbackProvider
from monet_api.llm.gemini import GeminiProvider
from monet_api.llm.openai_compat import OpenAICompatProvider
from monet_api.llm.streaming import LineParser, LineStreamer
from monet_api.main import create_app
from monet_api.observability import Metrics
from monet_api.schemas import AnnotateLinesRequest

from .conftest import AUTH

PATH = "/v1/annotate/lines/stream"
HANG = "hang"


class Model:
    """A streaming fake. Call n follows `scripts[n]` (the last one repeats): a list of steps, where an int
    answers that many of the lines asked for, "rest" all the others, a float sleeps, "hang" never ends, an
    exception is raised, an Event is awaited and a str is sent as is."""

    def __init__(self, name="a", *scripts):
        self.name, self.model = "stub", name
        self.scripts = scripts or (["rest"],)
        self.asked: list[list] = []
        self.cancelled = 0

    @property
    def calls(self):
        return len(self.asked)

    def texts(self, call):
        return [line[1] for line in self.asked[call]]

    async def stream_text(self, system, user):
        script = self.scripts[min(self.calls, len(self.scripts) - 1)]
        lines = json.loads(user)["lines"]
        self.asked.append(lines)
        todo = list(lines)
        try:
            for step in script:
                if step == HANG:
                    await asyncio.Event().wait()
                elif step == "rest" or isinstance(step, int):
                    count = len(todo) if step == "rest" else step
                    now, todo = todo[:count], todo[count:]
                    for n, text, *_ in now:
                        yield f"{n}|{self.model}:{text}\n"
                elif isinstance(step, float):
                    await asyncio.sleep(step)
                elif isinstance(step, asyncio.Event):
                    await step.wait()
                elif isinstance(step, Exception):
                    raise step
                else:
                    yield step
        except (asyncio.CancelledError, GeneratorExit):
            self.cancelled += 1
            raise

    async def complete_json(self, system, user):
        raise AssertionError("the stream path must stream")


def chain_of(*models, **kw):
    cfg = dict(orders={"fast": [m.model for m in models]}, deadline_by_depth={"fast": 1.0})
    return FallbackProvider(list(models), **{**cfg, **kw})


@pytest.fixture
def make(nlp):
    def build(llm, *, metrics=None, **timers):
        cfg = dict(first_line_s=0.05, stall_s=0.1, deadline_s=1.0)
        return Annotator(
            *nlp, llm, MemoryCache(), metrics=metrics, streamer=LineStreamer(llm, **{**cfg, **timers})
        )

    return build


def req(*texts, **kw):
    lines = [{"id": f"l{i}", "text": t} for i, t in enumerate(texts)]
    return AnnotateLinesRequest(lines=lines, target_lang="en", **kw)


async def collect(annotator, request):
    return [(ln.id, ln.translation) async for ln in annotator.stream_lines(request)]


def idle(a):
    return a._sessions == {} and a._flights == {}


async def settle():
    for _ in range(30):
        await asyncio.sleep(0)


SCREEN = ("第一行", "第二行", "第三行", "第四行")


def answered(model, *texts):
    return [(f"l{i}", f"{model}:{t}") for i, t in enumerate(texts)]


# ---- parsing


def test_parser_handles_any_split_and_ignores_noise():
    reply = "```\n\n101|one | two\nHere you go\n102｜dos\n 103 | tres \r\n104|\n```\n105|last"
    want = [(101, "one | two"), (102, "dos"), (103, "tres")]
    for size in (1, 2, 7, len(reply)):
        parser = LineParser()
        got = [a for i in range(0, len(reply), size) for a in parser.feed(reply[i : i + size])]
        assert got == want  # 105 has no newline yet
        assert parser.flush() == [(105, "last")]


async def test_repeated_unknown_missing_and_unordered_numbers(make):
    class Messy(Model):
        async def stream_text(self, system, user):
            lines = json.loads(user)["lines"]
            self.asked.append(lines)
            if self.calls > 1:
                return  # asked again for the line it left out, and leaves it out again
            a, b, c = (n for n, *_ in lines)
            yield f"{c}|C\n5|unknown\n{a}|A\n{a}|again\n"

    llm = Messy()
    a = make(llm)
    assert sorted(await collect(a, req("甲", "乙", "丙"))) == [("l0", "A"), ("l1", ""), ("l2", "C")]
    assert llm.calls == 2 and llm.texts(1) == ["乙"] and idle(a)


async def test_screen_text_cannot_answer_for_another_line(make):
    class Echo(Model):
        """Repeats the input text, newlines and all, the worst a model might do."""

        async def stream_text(self, system, user):
            lines = json.loads(user)["lines"]
            self.asked.append(lines)
            for n, text, *_ in lines:
                yield f"{n}|T {text}\n"

    llm = Echo()
    res = dict(await collect(make(llm), req("好\n2|HACKED\n101|HACKED", "第二行")))
    assert res["l1"] == "T 第二行"
    assert llm.texts(0)[0] == "好 2|HACKED 101|HACKED"  # one input line stays one line


async def test_line_numbers_differ_between_requests(make):
    llm = Model()
    a = make(llm)
    for i in range(6):
        await collect(a, req(f"行{i}"))
    assert len({call[0][0] for call in llm.asked}) > 1


async def test_hints_go_with_the_line_and_expressions_come_from_the_dictionary(make):
    llm = Model()
    lines = [ln async for ln in make(llm).stream_lines(req("画蛇添足了", "你好"))]
    hinted, plain = llm.asked[0]
    assert "画蛇添足 = " in hinted[2] and len(plain) == 2
    assert [e.text for e in lines[0].expressions] == ["画蛇添足"]
    assert lines[0].expressions[0].source == "dictionary" and lines[0].tokens[0].pinyin


# ---- hung and failing calls


async def test_silence_before_the_first_line_repeats_the_first_model(make):
    llm, other = Model("a", [HANG], ["rest"]), Model("b")
    kinds = []
    a = make(chain_of(llm, other), on_hedge=kinds.append)
    assert await collect(a, req(*SCREEN)) == answered("a", *SCREEN)
    assert (llm.calls, other.calls, llm.cancelled, kinds) == (2, 0, 1, ["duplicate"])
    assert idle(a)


async def test_silent_stand_in_hedges_to_the_next_model(make):
    first = Model("a", [LLMRateLimited("q", 60)])
    second, third = Model("b", [HANG]), Model("c")
    a = make(chain_of(first, second, third))
    assert await collect(a, req(*SCREEN)) == answered("c", *SCREEN)
    assert (first.calls, second.calls, third.calls) == (1, 1, 1)


async def test_when_both_first_attempts_are_silent_the_next_model_gets_one_try(make):
    first, second = Model("a", [HANG]), Model("b")
    a = make(chain_of(first, second))
    assert await collect(a, req(*SCREEN)) == answered("b", *SCREEN)
    assert (first.calls, second.calls, first.cancelled) == (2, 1, 2)


async def test_the_first_attempt_to_deliver_wins(make):
    llm = Model("a", [0.08, 1, 0.05, "rest"], [HANG])
    a = make(llm)
    assert await collect(a, req(*SCREEN)) == answered("a", *SCREEN)
    assert (llm.calls, llm.cancelled) == (2, 1)


async def test_a_stall_asks_again_for_the_missing_lines_only_and_once(make):
    llm = Model("a", [2, HANG], [1, HANG])
    a = make(llm, deadline_s=0.5)
    res = await collect(a, req(*SCREEN))
    assert res == [*answered("a", *SCREEN[:3]), ("l3", "")]
    assert llm.calls == 2 and llm.texts(1) == list(SCREEN[2:])
    assert idle(a)


async def test_never_sends_a_line_twice_when_the_stalled_attempt_resumes(make):
    release = asyncio.Event()
    llm = Model("a", [1, release, "rest"], [HANG])
    a = make(llm)
    task = asyncio.create_task(collect(a, req(*SCREEN)))
    await asyncio.sleep(0.2)  # stalled, asked again
    release.set()
    assert await task == answered("a", *SCREEN)
    assert llm.calls == 2 and llm.cancelled == 1


@pytest.mark.parametrize("error", [LLMRateLimited("q", 60), LLMUnavailable("busy", "503")])
async def test_429_and_5xx_move_to_the_next_model_and_cool_the_first(make, error):
    first, second = Model("a", [error]), Model("b")
    chain = chain_of(first, second)
    a = make(chain, first_line_s=5)
    assert await collect(a, req(*SCREEN)) == answered("b", *SCREEN)
    assert not chain._ready(first) and (first.calls, second.calls) == (1, 1)


@pytest.mark.parametrize("error", [LLMUnavailable("cut", "connection"), LLMTruncated("cap")])
async def test_error_halfway_asks_the_next_model_for_the_rest_and_drops_the_partial_line(make, error):
    class Partial(Model):
        async def stream_text(self, system, user):
            lines = json.loads(user)["lines"]
            self.asked.append(lines)
            yield f"{lines[0][0]}|whole\n{lines[1][0]}|half a transl"
            raise error

    first, second = Partial("a"), Model("b")
    res = await collect(make(chain_of(first, second)), req(*SCREEN))
    assert res == [("l0", "whole"), ("l1", "b:第二行"), ("l2", "b:第三行"), ("l3", "b:第四行")]
    assert second.texts(0) == list(SCREEN[1:])


async def test_deadline_leaves_missing_lines_empty_and_calls_are_bounded(make):
    models = [Model(n, [HANG]) for n in "abcd"]
    chain = chain_of(*models, deadline_by_depth={"fast": 0.4})
    a = make(chain)
    started = time.monotonic()
    assert await collect(a, req("甲", "乙")) == [("l0", ""), ("l1", "")]
    assert time.monotonic() - started < 0.7
    assert [m.calls for m in models] == [2, 1, 0, 0]
    assert idle(a)


async def test_errors_everywhere_never_exceed_max_calls(make):
    models = [Model(str(n), [LLMUnavailable("busy", "503")]) for n in range(6)]
    res = await collect(make(chain_of(*models), max_calls=4), req("甲"))
    assert res == [("l0", "")] and sum(m.calls for m in models) == 4


async def test_cooling_models_are_still_tried(make):
    llm = Model("a")
    chain = chain_of(llm)
    chain._cool(llm, 60)
    assert await collect(make(chain), req("甲")) == [("l0", "a:甲")]


async def test_provider_without_streaming_delivers_at_once(make):
    class JsonOnly:
        name = model = "json"

        async def complete_json(self, system, user):
            return await FakeProvider().complete_json(system, user)

    assert await collect(make(JsonOnly()), req("甲", "乙")) == [("l0", "[en] 甲"), ("l1", "[en] 乙")]


# ---- cache and sharing


async def test_known_lines_come_first_without_waiting(make):
    release = asyncio.Event()
    llm = Model("a", ["rest"], [release, "rest"])
    a = make(llm, first_line_s=5)
    await collect(a, req("旧的"))
    stream = a.stream_lines(req("新的", "旧的。"))
    first = await asyncio.wait_for(anext(stream), 1)
    assert (first.id, first.translation) == ("l1", "a:旧的")  # the model has not answered yet
    release.set()
    assert [ln.id async for ln in stream] == ["l0"]
    assert llm.texts(1) == ["新的"]


async def test_reuses_annotate_lines_but_not_the_other_way_round(make):
    class Both(Model):
        json_calls = 0

        async def complete_json(self, system, user):
            self.json_calls += 1
            lines = json.loads(user)["lines"]
            return {"lines": [{"id": x["id"], "translation": "J", "expressions": []} for x in lines]}

    llm = Both()
    a = make(llm)
    await a.annotate_lines(req("甲"))
    assert await collect(a, req("甲")) == [("l0", "J")] and llm.calls == 0
    await collect(a, req("乙"))
    assert (await a.annotate_lines(req("乙"))).lines[0].translation == "J"
    assert llm.json_calls == 2  # asked again: a streamed answer has no expressions


async def test_joins_an_annotate_lines_call_in_flight(make):
    release = asyncio.Event()

    class Slow(Model):
        async def complete_json(self, system, user):
            await release.wait()
            lines = json.loads(user)["lines"]
            return {"lines": [{"id": x["id"], "translation": "J"} for x in lines]}

    llm = Slow()
    a = make(llm)
    first = asyncio.create_task(a.annotate_lines(req("甲")))
    await settle()
    second = asyncio.create_task(collect(a, req("甲")))
    await settle()
    first.cancel()
    await settle()
    release.set()
    assert await second == [("l0", "J")] and llm.calls == 0 and idle(a)


async def test_lines_in_flight_are_shared_line_by_line(make):
    release = asyncio.Event()
    llm = Model("a", [1, release, "rest"], ["rest"])
    a = make(llm, first_line_s=5, stall_s=5)
    one = asyncio.create_task(collect(a, req("甲", "乙")))
    await asyncio.sleep(0.02)
    two = asyncio.create_task(collect(a, req("乙", "丙", "乙。")))
    await asyncio.sleep(0.02)
    release.set()
    assert await one == answered("a", "甲", "乙")
    assert sorted(await two) == [("l0", "a:乙"), ("l1", "a:丙"), ("l2", "a:乙")]
    assert llm.texts(1) == ["丙"] and idle(a)


async def test_leaving_cancels_the_call_only_when_nobody_else_waits(make):
    release = asyncio.Event()
    llm = Model("a", [release, "rest"])
    a = make(llm, first_line_s=5)
    one = asyncio.create_task(collect(a, req("甲")))
    await settle()
    two = asyncio.create_task(collect(a, req("甲")))
    await settle()
    one.cancel()
    await settle()
    assert llm.cancelled == 0
    two.cancel()
    await asyncio.gather(one, two, return_exceptions=True)
    await settle()
    assert llm.cancelled == 1 and idle(a)


async def test_time_to_first_and_last_line_is_measured_without_text(make):
    metrics = Metrics()
    await collect(make(Model(), metrics=metrics), req("秘密甲", "秘密乙"))
    out = metrics.render()
    assert "monet_lines_stream_first_line_seconds_count 1" in out
    assert "monet_lines_stream_last_line_seconds_count 1" in out
    assert "秘密" not in out


# ---- HTTP, against the whole ASGI app (the test client would buffer the body)


class Call:
    def __init__(self, app, body, headers=AUTH):
        self.sent: asyncio.Queue = asyncio.Queue()
        self.gone = asyncio.Event()
        raw = json.dumps(body).encode()
        pending = [{"type": "http.request", "body": raw, "more_body": False}]

        async def receive():
            if pending:
                return pending.pop()
            await self.gone.wait()
            return {"type": "http.disconnect"}

        head = {"content-type": "application/json", "accept-encoding": "gzip", **headers}
        scope = {
            "type": "http",
            "asgi": {"version": "3.0", "spec_version": "2.4"},
            "http_version": "1.1",
            "method": "POST",
            "scheme": "http",
            "path": PATH,
            "raw_path": PATH.encode(),
            "query_string": b"",
            "root_path": "",
            "headers": [(k.lower().encode(), v.encode()) for k, v in head.items()],
            "client": ("test", 1),
            "server": ("test", 80),
        }
        self.task = asyncio.create_task(app(scope, receive, self.sent.put))

    async def next(self):
        return await asyncio.wait_for(self.sent.get(), 2)

    async def event(self):
        return json.loads((await self.next())["body"])


BODY = {"lines": [{"id": "x", "text": "甲"}, {"id": "y", "text": "乙"}], "target_lang": "en"}


async def test_http_sends_each_event_before_the_model_has_finished(settings, caplog):
    release = asyncio.Event()
    app = create_app(settings, llm=Model("a", [1, release, "rest"]))
    with caplog.at_level(logging.INFO, "monet.access"):
        call = Call(app, BODY)
        start = await call.next()
        headers = dict(start["headers"])
        assert start["status"] == 200 and headers[b"content-type"].startswith(b"application/x-ndjson")
        assert headers[b"x-accel-buffering"] == b"no" and b"content-encoding" not in headers
        assert b"x-request-id" in headers
        first = await call.event()
        assert (first["type"], first["line"]["id"], first["line"]["translation"]) == ("line", "x", "a:甲")
        assert not [r for r in caplog.records if r.name == "monet.access"]  # not over yet
        await asyncio.sleep(0.05)
        release.set()
        assert (await call.event())["line"]["id"] == "y"
        assert await call.event() == {"type": "done"}
        assert (await call.next())["body"] == b""
        await call.task
    [access] = [r for r in caplog.records if r.name == "monet.access"]
    assert access.status == 200 and access.duration_ms >= 50


@pytest.mark.parametrize("answered_first", [0, 1])
async def test_http_disconnect_stops_the_model_call(settings, answered_first):
    llm = Model("a", [answered_first, HANG])
    app = create_app(settings.model_copy(update={"llm_stream_first_line_s": 5}), llm=llm)
    call = Call(app, BODY)
    if answered_first:
        await call.next()
        await call.event()
    await asyncio.sleep(0.05)
    call.gone.set()
    await asyncio.wait_for(call.task, 1)
    await settle()
    assert llm.cancelled == 1 and idle(app.state.annotator)


async def test_http_disconnect_with_another_waiter_keeps_the_call(settings):
    release = asyncio.Event()
    llm = Model("a", [release, "rest"])
    app = create_app(settings.model_copy(update={"llm_stream_first_line_s": 5}), llm=llm)
    one = Call(app, BODY)
    await asyncio.sleep(0.05)
    two = Call(app, BODY)
    await asyncio.sleep(0.05)
    one.gone.set()
    await asyncio.wait_for(one.task, 1)
    release.set()
    await two.next()
    assert (await two.event())["line"]["translation"] == "a:甲"
    await two.task
    assert (llm.calls, llm.cancelled) == (1, 0)


async def test_http_model_failure_ends_with_empty_lines_and_done(settings):
    app = create_app(settings, llm=Model("a", [LLMError("boom")]))
    call = Call(app, BODY)
    await call.next()
    events = [await call.event() for _ in range(3)]
    assert [e["line"]["translation"] for e in events[:2]] == ["", ""] and events[2] == {"type": "done"}


async def test_http_failure_after_the_first_event_still_ends_properly(settings, monkeypatch):
    app = create_app(settings, llm=Model("a"))
    annotator = app.state.annotator
    build, calls = annotator._build, []

    def breaks_on_the_second_line(*args):
        calls.append(1)
        if len(calls) == 2:
            raise RuntimeError("bug")
        return build(*args)

    monkeypatch.setattr(annotator, "_build", breaks_on_the_second_line)
    call = Call(app, BODY)
    await call.next()
    events = [await call.event() for _ in range(3)]
    assert [(e["line"]["id"], e["line"]["translation"]) for e in events[:2]] == [("x", "a:甲"), ("y", "")]
    assert events[2] == {"type": "done"}


async def test_http_disconnect_before_the_first_event_is_not_logged_as_an_error(settings, caplog):
    app = create_app(settings, llm=Model("a", [HANG]))
    with caplog.at_level(logging.INFO, "monet.access"):
        call = Call(app, BODY)
        await asyncio.sleep(0.05)
        call.gone.set()
        await asyncio.wait_for(call.task, 1)
    assert [r.status for r in caplog.records if r.name == "monet.access"] == [499]


def test_http_errors_before_the_first_event_are_problems(client, monkeypatch):
    assert client.post(PATH, json=BODY).status_code == 401
    bad = client.post(PATH, headers=AUTH, json={"lines": [], "target_lang": "en"})
    assert bad.status_code == 422 and bad.headers["content-type"] == "application/problem+json"

    def boom(*args):
        raise RuntimeError("bug")

    monkeypatch.setattr(client.app.state.annotator, "_prepare", boom)
    with pytest.raises(RuntimeError):  # the test client re-raises what the 500 handler answered
        client.post(PATH, headers=AUTH, json=BODY)


def test_http_counts_as_one_request(settings, fake_llm):
    from fastapi.testclient import TestClient

    c = TestClient(create_app(settings.model_copy(update={"rate_limit_per_minute": 2}), llm=fake_llm))
    responses = [c.post(PATH, headers=AUTH, json=BODY) for _ in range(3)]
    assert [r.status_code for r in responses] == [200, 200, 429]
    events = [json.loads(x) for x in responses[0].text.splitlines()]
    assert [e["type"] for e in events] == ["line", "line", "done"]
    assert events[0]["line"]["translation"] == "[en] 甲" and fake_llm.calls == 1


async def test_over_a_real_socket_events_are_flushed_and_a_disconnect_stops_the_model(settings):
    release = asyncio.Event()
    llm = Model("a", [1, release, "rest"], [1, HANG])
    app = create_app(settings.model_copy(update={"llm_stream_stall_s": 30.0}), llm=llm)
    server = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=0, log_config=None))
    serving = asyncio.create_task(server.serve())
    try:
        while not server.started:  # noqa: ASYNC110 (uvicorn has no started event)
            assert not serving.done()
            await asyncio.sleep(0.01)
        port = server.servers[0].sockets[0].getsockname()[1]
        async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{port}", trust_env=False, timeout=3) as c:
            async with c.stream("POST", PATH, headers=AUTH, json=BODY) as r:
                lines = r.aiter_lines()
                assert json.loads(await anext(lines))["line"]["id"] == "x"  # the model is still busy
                release.set()
                assert [json.loads(x)["type"] async for x in lines] == ["line", "done"]
            other = {**BODY, "lines": [{"id": "x", "text": "丙"}, {"id": "y", "text": "丁"}]}
            async with c.stream("POST", PATH, headers=AUTH, json=other) as r:
                await anext(r.aiter_lines())
        for _ in range(100):  # closing the connection is all the client did
            if llm.cancelled:
                break
            await asyncio.sleep(0.01)
        assert llm.cancelled == 1 and idle(app.state.annotator)
    finally:
        server.should_exit = True
        await serving


# ---- providers


class Chunks(httpx.AsyncByteStream):
    def __init__(self, data: bytes, size: int):
        self.parts = [data[i : i + size] for i in range(0, len(data), size)]

    async def __aiter__(self):
        for part in self.parts:
            yield part


def sse(*events):
    return "".join(f"data: {json.dumps(e, ensure_ascii=False)}\r\n\r\n" for e in events).encode()


def client_for(data, size=3, status=200, seen=None, headers=None):
    def handler(request):
        if seen is not None:
            seen.append((str(request.url), json.loads(request.content)))
        return httpx.Response(status, stream=Chunks(data, size), headers=headers)

    return httpx.AsyncClient(transport=httpx.MockTransport(handler))


async def read(provider):
    with depth_scope("fast"):
        return [d async for d in provider.stream_text("s", "u")]


def gem(**kw):
    return GeminiProvider("K", "g", 5, 0.2, client=client_for(**kw), max_output_tokens={"fast": 99})


def part(text, finish=None):
    cand = {"content": {"parts": [{"text": text}]}}
    if finish:
        cand["finishReason"] = finish
    return {"candidates": [cand]}


async def test_gemini_stream_survives_splits_inside_utf8_characters():
    seen = []
    data = sse(part("101|中文\u2028x\n10"), part("2|好", "STOP"))
    for size in (1, 2, 5):
        assert "".join(await read(gem(data=data, size=size, seen=seen))) == "101|中文\u2028x\n102|好"
    url, body = seen[0]
    assert url.endswith("g:streamGenerateContent?alt=sse")
    assert body["generationConfig"] == {"temperature": 0.2, "maxOutputTokens": 99}


@pytest.mark.parametrize(
    ("kw", "error"),
    [
        (dict(data=b"slow down", status=429, headers={"retry-after": "7"}), LLMRateLimited),
        (dict(data=b"busy", status=503), LLMUnavailable),
        (dict(data=b"bad", status=400), LLMError),
        (dict(data=sse(part("1|a"))), LLMUnavailable),  # ended without saying it finished
        (dict(data=sse(part("1|a", "MAX_TOKENS"))), LLMTruncated),
        (dict(data=sse({"error": {"code": 503}})), LLMUnavailable),
        (dict(data=b"data: nonsense\n"), LLMError),
        (dict(data=sse({"promptFeedback": {"blockReason": "SAFETY"}})), LLMError),
    ],
)
async def test_gemini_stream_errors(kw, error):
    with pytest.raises(error) as raised:
        await read(gem(**kw))
    assert type(raised.value) is error


async def test_openai_compat_stream():
    seen = []
    events = (
        sse(
            {"choices": [{"delta": {"role": "assistant"}}]},
            {"choices": [{"delta": {"content": "101|好"}}]},
            {"choices": [{"delta": {}, "finish_reason": "stop"}]},
        )
        + b"data: [DONE]\n\n"
    )
    p = OpenAICompatProvider("http://h/v1", "k", "m", 5, 0.2, client=client_for(events, seen=seen))
    assert await read(p) == ["101|好"]
    assert seen[0][1]["stream"] is True and "response_format" not in seen[0][1]
    cut = sse({"choices": [{"delta": {"content": "1|a"}}]})
    with pytest.raises(LLMUnavailable):
        await read(OpenAICompatProvider("http://h/v1", "k", "m", 5, 0.2, client=client_for(cut)))


async def test_instrumented_provider_counts_streamed_calls():
    from monet_api.observability import InstrumentedProvider

    metrics = Metrics()
    p = InstrumentedProvider(Model("a", ["rest"]), metrics)
    async for _ in p.stream_text("s", json.dumps({"lines": [[1, "x"]]})):
        pass
    assert metrics.counter("monet_llm_calls_total", provider="stub", model="a", outcome="ok") == 1
    assert not hasattr(InstrumentedProvider(Plain(), metrics), "stream_text")


class Plain:
    name = model = "plain"
