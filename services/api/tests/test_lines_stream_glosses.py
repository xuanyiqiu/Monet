"""A-26: word meanings in the line stream. Timers are scaled down."""

import asyncio
import json
import logging

import pytest

from monet_api.annotator import Annotator
from monet_api.cache import MemoryCache
from monet_api.llm.base import LLMError, LLMRateLimited, LLMTruncated, LLMUnavailable
from monet_api.llm.fake import FakeProvider
from monet_api.llm.glosses import (
    MAX_EXPLANATION,
    MAX_MEANING,
    Explanation,
    fit,
    parse_explanation,
    parse_row,
)
from monet_api.llm.prompts import SYSTEM_EXPRESSIONS, SYSTEM_GLOSS, SYSTEM_STREAM, SYSTEM_STREAM_GLOSS
from monet_api.llm.streaming import LineParser, LineStreamer
from monet_api.main import create_app
from monet_api.schemas import Lang, LineGlosses

from .test_lines_stream import BODY, HANG, PATH, Call, chain_of, idle, req, settle

SCREEN = ("我喜欢喝茶", "今天很好")


class Model:
    """A streaming fake for both halves of an answer. `before` and `after` are the steps run before the
    translations and between them and the meanings: a float sleeps, "hang" never ends, an exception is
    raised, an Event is awaited, a str is sent. `skip` leaves out the translations of those texts."""

    def explain(self, n, expression):
        return [f"{n}+|{expression}|{self.model} explains {expression}\n"]

    def __init__(self, name="a", *, before=(), after=(), rows=None, skip=()):
        self.name, self.model = "stub", name
        self.before, self.after, self.rows, self.skip = before, after, rows, skip
        self.asked: list[tuple[str, dict]] = []
        self.cancelled = 0

    @property
    def calls(self):
        return len(self.asked)

    async def _steps(self, steps):
        for step in steps:
            if step == HANG:
                await asyncio.Event().wait()
            elif isinstance(step, float):
                await asyncio.sleep(step)
            elif isinstance(step, asyncio.Event):
                await step.wait()
            elif isinstance(step, Exception):
                raise step
            else:
                yield step

    async def stream_text(self, system, user):
        p = json.loads(user)
        self.asked.append((system, p))
        try:
            async for x in self._steps(self.before):
                yield x
            translating = not system.startswith(SYSTEM_GLOSS)
            if translating:
                for n, text, *_ in p["lines"]:
                    if text not in self.skip:
                        yield f"{n}|{self.model}:{text}\n"
            if "words" not in p:
                return
            if translating:
                yield "==\n"
            async for x in self._steps(self.after):
                yield x
            words, expressions = dict(p["words"]), dict(p.get("expressions", []))
            for n, *_ in p["lines"]:
                if n in words:
                    ws = words[n]
                    row = self.rows(ws) if self.rows else ";".join(f"{w}={self.model}-{w}" for w in ws)
                    yield f"{n}|{row}\n"
                for x in expressions.get(n, []):
                    for piece in self.explain(n, x):
                        yield piece
        except (asyncio.CancelledError, GeneratorExit):
            self.cancelled += 1
            raise


@pytest.fixture
def make(nlp):
    def build(llm, *, cache=None, **timers):
        cfg = dict(first_line_s=0.2, stall_s=0.2, deadline_s=1.0, gloss_s=1.0)
        streamer = LineStreamer(llm, **{**cfg, **timers})
        return Annotator(*nlp, llm, cache or MemoryCache(), streamer=streamer)

    return build


def asked(*texts, **kw):
    return req(*texts, glosses=True, **kw)


async def events(annotator, request):
    return [e async for e in annotator.stream_lines(request)]


def lines_of(evs):
    return {e.id: e for e in evs if not isinstance(e, LineGlosses)}


def meanings(evs):
    """{line id: {word: meaning}}, checking the order and shape promised by the contract."""
    out, lines = {}, {}
    for e in evs:
        if isinstance(e, LineGlosses):
            assert e.id in lines and lines[e.id].translation and e.id not in out
            assert len(e.glosses) == len(lines[e.id].tokens)
            out[e.id] = {t.text: g for t, g in zip(lines[e.id].tokens, e.glosses, strict=True) if g}
        else:
            lines[e.id] = e
    return out


def all_glossed(evs, model="a"):
    got, lines = meanings(evs), lines_of(evs)
    assert sorted(got) == sorted(lines)
    for i, by_word in got.items():
        words = [t.text for t in lines[i].tokens if t.kind in ("word", "number")]
        assert by_word == {w: f"{model}-{w}" for w in words}


# ---- parsing


def test_parser_cut_at_every_byte():
    reply = (
        "101|uno = 1; dos\n102｜二\n == \r\n101|我=yo;喜欢＝gustar；茶=té | verde\n102|很=muy\n103|x=y"
    ).encode()
    want = [(101, "uno = 1; dos"), (102, "二")]
    rows = [(101, "我=yo;喜欢＝gustar；茶=té | verde"), (102, "很=muy"), (103, "x=y")]
    for cut in range(len(reply) + 1):
        parser, lines, got = LineParser(words={103: ["x"]}), [], []
        head = reply[:cut].decode(errors="ignore")
        for delta in (head, reply.decode()[len(head) :]):
            lines += parser.feed(delta)
            got += parser.take_glosses()
        assert lines + parser.flush() == want, cut
        assert got + parser.take_glosses() == rows, cut


WORDS = {101: ["ni", "hao"], 102: ["zai", "jian"]}


@pytest.mark.parametrize(
    ("reply", "lines", "rows"),
    [
        # no `==` and a line left out: its meanings are not its translation
        ("102|Bye\n101|ni=you;hao=good\n", [(102, "Bye")], [(101, "ni=you;hao=good")]),
        ("101|ni＝you；hao=good\n102|Bye\n", [(102, "Bye")], [(101, "ni＝you；hao=good")]),
        # a `=` in a translation, repeated or not, does not end the translations
        ("101|A\n101|x = y\n102|B\n", [(101, "A"), (101, "x = y"), (102, "B")], []),
        ("101|ni = hao\n102|B\n", [(101, "ni = hao"), (102, "B")], []),
        ("101|see http://a.es/?ni=1&hao=2\n", [(101, "see http://a.es/?ni=1&hao=2")], []),
        ("101|E=mc2; F=ma\n", [(101, "E=mc2; F=ma")], []),
    ],
)
def test_parser_tells_meanings_from_translations_by_the_words(reply, lines, rows):
    for cut in range(len(reply) + 1):
        parser, got, meant = LineParser(words=WORDS), [], []
        for delta in (reply[:cut], reply[cut:]):
            got += parser.feed(delta)
            meant += parser.take_glosses()
        assert (got + parser.flush(), meant + parser.take_glosses()) == (lines, rows), cut
        assert not parser.translated


def test_parser_without_words_and_with_only_glosses():
    reply = "1|a = b\n2|c\n1|w=m\n2|v=n\n"
    plain = LineParser()
    assert plain.feed("==\n" + reply) == [(1, "a = b"), (2, "c"), (1, "w=m"), (2, "v=n")]
    only = LineParser(words={1: ["w"]}, only_glosses=True)
    assert only.feed("1|w=m\n") == [] and only.take_glosses() == [(1, "w=m")]


async def test_meanings_of_a_left_out_line_are_never_its_translation(make):
    class NoSeparator(Model):
        async def stream_text(self, system, user):
            p = json.loads(user)
            self.asked.append((system, p))
            if self.calls > 1:
                return
            (first, words), (second, _) = p["words"]
            yield f"{second}|B\n"
            row = f"{first}|{';'.join(f'{w}=m' for w in words)}\n"
            yield row[:7]
            yield row[7:]

    cache = MemoryCache()
    llm = NoSeparator()
    evs = await events(make(llm, cache=cache), asked(*SCREEN))
    assert [e.translation for e in lines_of(evs).values()] == ["B", ""]
    assert not [v for _, v in cache._data.values() if "=" in v.get("translation", "")]


def test_rows_tolerate_marks_inside_text():
    assert parse_row("我=yo; 走=ir; salir；好＝a=b ;x|y=z|w;=nada;solo=") == [
        ("我", "yo"),
        ("走", "ir; salir"),
        ("好", "a=b"),
        ("x|y", "z|w"),
    ]
    assert parse_row("no pairs here") == []
    [(_, long)] = parse_row("w=" + "m" * 500)
    assert len(long) == MAX_MEANING


@pytest.mark.parametrize(
    ("words", "row", "want"),
    [
        (["a", "b", "c"], "a=1;c=3", ["1", None, "3"]),  # one missing
        (["a", "b", "c"], "a=1;z=9;b=2;c=3", ["1", "2", "3"]),  # one extra
        (["a", "b", "c"], "a=1;bee=2;c=3", ["1", None, "3"]),  # one written otherwise
        (["a", "b"], "ab=12", [None, None]),  # merged
        (["好", "吗", "好"], "好=bien;吗=(?);好=vale", ["bien", "(?)", "vale"]),
        (["A", "好", "B", "好"], "A=1;B=2;好=3", ["1", None, "2", "3"]),  # not onto the first 好
        (["The", "cat"], "the=el;Cat=gato", ["el", "gato"]),
    ],
)
def test_meanings_never_move_to_another_word(words, row, want):
    assert fit(words, parse_row(row)) == want


# ---- the stream


async def test_flag_off_is_unchanged(make):
    llm = Model()
    evs = await events(make(llm), req(*SCREEN))
    [(system, payload)] = llm.asked
    assert system == SYSTEM_STREAM and "words" not in payload
    assert not [e for e in evs if isinstance(e, LineGlosses)]


async def test_one_call_translations_first_then_words_of_the_tokens(make):
    llm = Model()
    a = make(llm)
    evs = await events(a, asked(*SCREEN, "画蛇添足了"))
    assert [type(e).__name__ for e in evs] == ["LineAnnotation"] * 3 + ["LineGlosses"] * 3
    all_glossed(evs)
    [(system, payload)] = llm.asked
    assert system == SYSTEM_STREAM_GLOSS + SYSTEM_EXPRESSIONS  # the 成语 is explained for en
    lines = lines_of(evs)
    for (_, words), i in zip(payload["words"], ("l0", "l1", "l2"), strict=True):
        assert words == [t.text for t in lines[i].tokens if t.kind in ("word", "number")]
    assert idle(a) and a._gloss_sessions == {}


async def test_translations_do_not_wait_for_meanings(make):
    release = asyncio.Event()
    a = make(Model(after=[release]))
    stream = a.stream_lines(asked(*SCREEN))
    got = [await asyncio.wait_for(anext(stream), 0.5) for _ in SCREEN]
    assert [e.translation for e in got] == [f"a:{t}" for t in SCREEN]
    release.set()
    all_glossed([*got, *[e async for e in stream]])


async def test_repeated_words_and_missing_ones(make):
    a = make(Model(rows=lambda words: ";".join(f"{w}={n}" for n, w in enumerate(words) if n != 1)))
    [line, event] = await events(a, asked("我和你和他和她"))
    words = [t.text for t in line.tokens if t.kind == "word"]
    got = [g for t, g in zip(line.tokens, event.glosses, strict=True) if t.kind == "word"]
    assert words.count("和") >= 2  # each occurrence keeps its own meaning, the skipped word none
    assert got == [None if n == 1 else str(n) for n in range(len(words))]


@pytest.mark.parametrize("row", ["no pairs", "zz=1;yy=2", "", "===="])
async def test_malformed_rows_give_no_event(make, row):
    cache = MemoryCache()
    llm = Model(rows=lambda words: row)
    a = make(llm, cache=cache)
    evs = await asyncio.wait_for(events(a, asked(*SCREEN)), 0.5)
    assert meanings(evs) == {} and len(evs) == 2
    assert llm.calls == 1 and len(cache._data) == 2  # the translations only


async def test_punctuation_only_and_same_language_lines_are_not_explained(make):
    llm = Model()
    a = make(llm)
    evs = await events(a, asked("！！！", "hello there", source_lang="en"))
    assert meanings(evs) == {} and llm.asked[0][0] == SYSTEM_STREAM


@pytest.mark.parametrize(
    "after", [[HANG], [LLMUnavailable("cut", "connection")], [LLMTruncated("cap")], [LLMError("boom")]]
)
async def test_losing_the_meanings_costs_nothing_else(make, after):
    llm, other = Model("a", after=after), Model("b")
    chain = chain_of(llm, other, deadline_by_depth={"fast": 0.3})
    a = make(chain, gloss_s=0.3)
    evs = await asyncio.wait_for(events(a, asked(*SCREEN)), 1)
    assert [e.translation for e in evs] == [f"a:{t}" for t in SCREEN]
    assert chain._ready(llm) and (llm.calls, other.calls) == (1, 0)
    await settle()
    assert idle(a) and a._gloss_sessions == {}


async def test_meanings_outlive_the_translation_deadline(make):
    llm = Model(after=[0.4])
    a = make(llm, deadline_s=0.2, stall_s=0.1)
    all_glossed(await events(a, asked(*SCREEN)))
    assert llm.calls == 1


async def test_a_left_out_line_is_asked_again_while_the_meanings_go_on(make):
    release = asyncio.Event()
    llm = Model("a", after=[release], skip=(SCREEN[1],))
    a = make(llm, first_line_s=5, stall_s=5)
    stream = a.stream_lines(asked(*SCREEN))
    first = await anext(stream)
    await settle()
    assert llm.calls == 2  # asked again at the `==`, not after the meanings
    llm.skip = ()
    release.set()
    evs = [first, *[e async for e in stream]]
    assert lines_of(evs)["l0"].translation == f"a:{SCREEN[0]}" and llm.cancelled == 0
    assert "l0" in meanings(evs)


async def test_a_stalled_call_is_asked_again_with_the_unexplained_lines(make):
    class Stalls(Model):
        async def stream_text(self, system, user):
            if not self.calls:
                p = json.loads(user)
                self.asked.append((system, p))
                yield f"{p['lines'][0][0]}|a:{p['lines'][0][1]}\n"
                await asyncio.Event().wait()
            async for x in super().stream_text(system, user):
                yield x

    llm = Stalls()
    evs = await events(make(llm, stall_s=0.1), asked(*SCREEN))
    all_glossed(evs)
    assert llm.calls == 2
    assert [line[1] for line in llm.asked[1][1]["lines"]] == [SCREEN[1], SCREEN[0]]  # missing first


async def test_provider_without_streaming_gives_none(make):
    class JsonOnly:
        name = model = "json"

        async def complete_json(self, system, user):
            return await FakeProvider().complete_json(system, user)

    evs = await events(make(JsonOnly()), asked(*SCREEN))
    assert [e.translation for e in evs] == [f"[en] {t}" for t in SCREEN]


async def test_fake_provider(make):
    evs = await events(make(FakeProvider()), asked(*SCREEN))
    assert meanings(evs)["l1"]["今天"] == "<今天>"


# ---- cache


async def test_both_cached_needs_no_call(make):
    llm = Model()
    a = make(llm)
    await events(a, asked(*SCREEN))
    evs = await events(a, asked(*SCREEN))
    all_glossed(evs)
    assert llm.calls == 1


async def test_cached_translation_and_missing_meanings_make_a_gloss_only_call(make):
    llm = Model()
    a = make(llm)
    await events(a, req(*SCREEN))
    evs = await events(a, asked(*SCREEN))
    all_glossed(evs)
    assert llm.calls == 2 and llm.asked[1][0] == SYSTEM_GLOSS


@pytest.mark.parametrize("error", [LLMUnavailable("busy", "503"), LLMRateLimited("q", 60)])
async def test_a_failed_gloss_only_call_is_not_retried(make, error):
    llm, other = Model("a"), Model("b")
    chain = chain_of(llm, other)
    a = make(chain)
    await events(a, req(*SCREEN))
    llm.before = [error]
    evs = await events(a, asked(*SCREEN))
    assert [e.translation for e in evs] == [f"a:{t}" for t in SCREEN]
    assert (llm.calls, other.calls) == (2, 0)
    assert chain._ready(llm) is not isinstance(error, LLMRateLimited)


async def test_no_gloss_only_call_when_every_model_is_cooling(make):
    llm = Model()
    chain = chain_of(llm)
    a = make(chain)
    await events(a, req(*SCREEN))
    chain._cool(llm, 60)
    assert len(await events(a, asked(*SCREEN))) == 2 and llm.calls == 1


async def test_cached_and_new_lines_share_one_call(make):
    llm = Model()
    a = make(llm)
    await events(a, req(SCREEN[0]))
    evs = await events(a, asked(*SCREEN))
    all_glossed(evs)
    assert llm.calls == 2 and llm.asked[1][0] == SYSTEM_STREAM_GLOSS
    assert [x[1] for x in llm.asked[1][1]["lines"]] == [SCREEN[1], SCREEN[0]]


async def test_cached_meanings_are_fitted_to_the_text_at_hand(make):
    llm = Model()
    a = make(llm)
    await events(a, asked("今天很好"))
    evs = await events(a, asked("今天 很好。"))  # the same key, other tokens
    assert meanings(evs)["l0"] == {"今天": "a-今天", "很": "a-很", "好": "a-好"} and llm.calls == 1


# ---- sharing


@pytest.mark.parametrize("glosses_first", [False, True])
async def test_joined_flights(make, glosses_first):
    release = asyncio.Event()
    llm = Model(before=[release])
    a = make(llm, first_line_s=5, stall_s=5)
    with_g, without = asked(*SCREEN), req(*SCREEN)
    order = (with_g, without) if glosses_first else (without, with_g)
    tasks = [asyncio.create_task(events(a, r)) for r in order]
    await settle()
    release.set()
    results = await asyncio.gather(*tasks)
    glossed, plain = results if glosses_first else results[::-1]
    all_glossed(glossed)
    assert [e.translation for e in plain] == [f"a:{t}" for t in SCREEN] and len(plain) == 2
    # asked for first, the plain call cannot give meanings: one gloss-only call beside it
    assert [s for s, _ in llm.asked] == (
        [SYSTEM_STREAM_GLOSS] if glosses_first else [SYSTEM_STREAM, SYSTEM_GLOSS]
    )
    assert idle(a) and a._gloss_sessions == {}


NEVER = {"first_line_s": 30, "stall_s": 30, "deadline_s": 30, "gloss_s": 30}


async def translated(annotator, request):
    """A request under way, once it has every line: its task and the events so far."""
    evs, ready = [], asyncio.Event()

    async def read():
        async for e in annotator.stream_lines(request):
            evs.append(e)
            if len(lines_of(evs)) == len(request.lines):
                ready.set()
        return evs

    task = asyncio.create_task(read())
    await asyncio.wait_for(ready.wait(), 5)
    return task


async def test_two_requests_share_the_meanings(make):
    release = asyncio.Event()
    llm = Model(after=[release])
    a = make(llm, **NEVER)
    one = await translated(a, asked(*SCREEN))
    two = await translated(a, asked(*SCREEN))  # it has joined by the time it sends a line
    one.cancel()
    await asyncio.gather(one, return_exceptions=True)
    await settle()
    assert llm.cancelled == 0
    release.set()
    all_glossed(await asyncio.wait_for(two, 5))
    assert llm.calls == 1


async def test_leaving_cancels_only_when_nobody_waits_for_the_meanings(make):
    release = asyncio.Event()
    llm = Model(after=[release])
    a = make(llm, **NEVER)
    glossed = await translated(a, asked(*SCREEN))
    plain = await events(a, req(*SCREEN))  # done as soon as it has its translations
    assert len(plain) == 2 and llm.cancelled == 0
    glossed.cancel()
    await asyncio.gather(glossed, return_exceptions=True)
    await settle()
    assert llm.cancelled == 1 and idle(a) and a._gloss_sessions == {}


# ---- HTTP


async def test_http_events(settings, caplog):
    release = asyncio.Event()
    app = create_app(settings, llm=Model("a", after=[release]))
    with caplog.at_level(logging.DEBUG):
        call = Call(app, {**BODY, "glosses": True})
        await call.next()
        first, second = await call.event(), await call.event()
        assert set(first) == set(second) == {"type", "line"}
        release.set()
        event = await call.event()
        assert set(event) == {"type", "glosses"} and event["type"] == "glosses"
        assert event["glosses"] == {"id": "x", "glosses": ["a-甲"], "expressions": []}
        assert (await call.event())["glosses"]["id"] == "y"
        assert await call.event() == {"type": "done"}
        await call.task
    assert not [r for r in caplog.records if "甲" in str(r.__dict__)]


def test_http_flag_off_has_no_new_keys(client):
    from .conftest import AUTH

    events = [json.loads(x) for x in client.post(PATH, headers=AUTH, json=BODY).text.splitlines()]
    assert [set(e) for e in events] == [{"type", "line"}, {"type", "line"}, {"type"}]


async def test_http_disconnect_during_the_meanings_stops_the_model(settings):
    llm = Model("a", after=[HANG])
    app = create_app(settings, llm=llm)
    call = Call(app, {**BODY, "glosses": True})
    await call.next()
    await call.event()
    await call.event()
    call.gone.set()
    await asyncio.wait_for(call.task, 1)
    await settle()
    assert llm.cancelled == 1 and idle(app.state.annotator)


async def test_a_huge_screen_explains_only_what_fits(make, monkeypatch):
    monkeypatch.setattr("monet_api.annotator.MAX_GLOSSED_WORDS", 3)
    evs = await events(make(Model()), asked(*SCREEN))
    assert list(meanings(evs)) == ["l0"] and len(lines_of(evs)) == 2


# ---- expressions

SLANG = "我只想躺平"  # an expression that is one token; the dictionary explains it in English
CHENGYU = "别画蛇添足了"  # the dictionary explains it in Chinese


def event_of(evs, line_id):
    [event] = [e for e in evs if isinstance(e, LineGlosses) and e.id == line_id]
    return event


def to(tgt, *texts):
    return asked(*texts).model_copy(update={"target_lang": Lang(tgt)})


def test_explanation_rows_are_never_translations_nor_meanings():
    reply = "101|A\n101+|躺平|not trying = giving up\n102 + ｜x｜y|z\n==\n101|躺平=rest\n101+|躺平=>w\n"
    for cut in range(len(reply) + 1):
        parser, lines, rows = LineParser(words={101: ["躺平"], 102: ["x"]}), [], []
        for delta in (reply[:cut], reply[cut:]):
            lines += parser.feed(delta)
            rows += parser.take_glosses()
        assert lines == [(101, "A")], cut
        assert [(n, type(r) is Explanation, str(r)) for n, r in rows] == [
            (101, True, "躺平|not trying = giving up"),
            (102, True, "x｜y|z"),
            (101, False, "躺平=rest"),
            (101, True, "躺平=>w"),
        ], cut
    assert LineParser().feed(reply.split("==")[0]) == [(101, "A")]


def test_parse_explanation():
    assert parse_explanation("躺平|dejar de competir | rendirse") == ("躺平", "dejar de competir | rendirse")
    assert parse_explanation("`躺平` => *no esforzarse*") == ("躺平", "no esforzarse")
    assert parse_explanation("躺平") is None and parse_explanation("躺平|  ") is None
    assert len(parse_explanation("w|" + "e" * 500)[1]) == MAX_EXPLANATION


async def test_expressions_are_explained_after_the_words_of_their_line(make):
    llm = Model()
    a = make(llm)
    evs = await events(a, to("es", SLANG, CHENGYU, "今天很好"))
    [(system, payload)] = llm.asked
    assert system == SYSTEM_STREAM_GLOSS + SYSTEM_EXPRESSIONS
    assert [x for _, x in payload["expressions"]] == [["躺平"], ["画蛇添足"]]
    assert event_of(evs, "l0").expressions == ["a explains 躺平"]
    assert event_of(evs, "l1").expressions == ["a explains 画蛇添足"]
    assert event_of(evs, "l2").expressions == []
    lines = lines_of(evs)
    assert [e.text for e in lines["l0"].expressions] == ["躺平"]
    assert meanings(evs)["l0"]["躺平"] == "a-躺平"  # the word keeps its own meaning


async def test_lines_without_expressions_cost_nothing_more(make):
    llm = Model()
    await events(make(llm), asked(*SCREEN))
    [(system, payload)] = llm.asked
    assert system == SYSTEM_STREAM_GLOSS and "expressions" not in payload


@pytest.mark.parametrize(("tgt", "text"), [("en", SLANG), ("zh", CHENGYU)])
async def test_the_dictionary_is_kept_in_its_own_language(make, tgt, text):
    llm = Model()
    evs = await events(make(llm), to(tgt, text))
    assert "expressions" not in llm.asked[0][1]
    lines = lines_of(evs)
    if tgt == "zh":  # same language: nothing to ask, nothing to send
        assert llm.asked[0][0] == SYSTEM_STREAM and len(evs) == 1
    else:
        assert event_of(evs, "l0").expressions == [lines["l0"].expressions[0].meaning]


async def test_same_language_line_still_gets_its_expressions_explained(make):
    llm = Model()
    evs = await events(make(llm), to("zh", SLANG))  # the dictionary entry is in English
    assert llm.asked[0][1]["words"] == []
    event = event_of(evs, "l0")
    assert event.expressions == ["a explains 躺平"] and not any(event.glosses)


async def test_a_missing_explanation_holds_back_only_its_own_line(make):
    release = asyncio.Event()

    class Skipping(Model):
        def explain(self, n, expression):
            return []

        async def stream_text(self, system, user):
            async for x in super().stream_text(system, user):
                yield x
            await release.wait()

    cache = MemoryCache()
    llm = Skipping()
    a = make(llm, cache=cache, gloss_s=30)
    stream = a.stream_lines(to("es", SLANG, "今天很好"))
    got = [await asyncio.wait_for(anext(stream), 5) for _ in range(3)]
    assert event_of(got, "l1").expressions == []  # sent while the call goes on
    release.set()
    got += [e async for e in stream]
    assert event_of(got, "l0").expressions == [None] and any(event_of(got, "l0").glosses)
    again = await events(a, to("es", SLANG, "今天很好"))
    assert event_of(again, "l0").expressions == [None] and any(event_of(again, "l0").glosses)
    assert llm.calls == 1  # the call ended normally: the model left it out, so it is not asked again


@pytest.mark.parametrize("end", [LLMTruncated("cap"), LLMUnavailable("cut", "connection"), HANG])
async def test_a_call_cut_short_is_not_cached(make, end):
    class CutShort(Model):
        def explain(self, n, expression):
            return []

        async def stream_text(self, system, user):
            async for x in super().stream_text(system, user):
                yield x
            async for x in self._steps([end]):
                yield x

    llm = CutShort()
    a = make(llm, gloss_s=0.1)
    evs = await events(a, to("es", SLANG))
    assert event_of(evs, "l0").expressions == [None]  # what did arrive is still sent
    await events(a, to("es", SLANG))
    assert llm.calls == 2


async def test_explanation_cut_across_chunks_and_cached(make):
    class Pieces(Model):
        def explain(self, n, expression):
            row = f"{n}+|{expression}|dejar de competir\n"
            return [row[:2], row[2:5], row[5:9], row[9:]]

    llm = Pieces()
    a = make(llm)
    for _ in range(2):
        assert event_of(await events(a, to("es", SLANG)), "l0").expressions == ["dejar de competir"]
    assert llm.calls == 1
    await events(a, to("en", SLANG))  # another language is another entry, and needs no explanation
    assert llm.calls == 2


async def test_cached_translation_gets_a_gloss_only_call_with_expressions(make):
    llm = Model()
    a = make(llm)
    await events(a, to("es", SLANG).model_copy(update={"glosses": False}))
    evs = await events(a, to("es", SLANG))
    assert llm.asked[1][0] == SYSTEM_GLOSS + SYSTEM_EXPRESSIONS
    assert event_of(evs, "l0").expressions == ["a explains 躺平"]


async def test_fake_provider_explains_and_screen_text_stays_out_of_logs(make, caplog):
    with caplog.at_level(logging.DEBUG):
        evs = await events(make(FakeProvider()), to("es", SLANG))
    assert event_of(evs, "l0").expressions == ["<躺平 explained>"]
    assert not [r for r in caplog.records if "躺平" in str(r.__dict__)]
