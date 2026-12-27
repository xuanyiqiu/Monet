"""A-22: the model is asked once per line, however the line is written and however many want it."""

import asyncio
import json

import pytest

from monet_api.annotator import Annotator
from monet_api.cache import MemoryCache
from monet_api.llm.base import LLMError
from monet_api.observability import Metrics
from monet_api.schemas import AnnotateLinesRequest, AnnotateRequest

LINE = "今天的会议开得很顺利，大家都很满意"


class Model:
    """Counts calls. `hold=True` keeps each call open until `release` is set."""

    name, model = "count", "m"

    def __init__(self, *, hold=False, error=None, skip=(), expression=None):
        self.payloads: list[dict] = []
        self.release = asyncio.Event()
        if not hold:
            self.release.set()
        self.error, self.skip, self.expression = error, skip, expression
        self.cancelled = 0

    @property
    def calls(self):
        return len(self.payloads)

    @property
    def sent(self):
        return [line["text"] for p in self.payloads for line in p.get("lines", [])]

    async def complete_json(self, system, user):
        payload = json.loads(user)
        self.payloads.append(payload)
        try:
            await self.release.wait()
        except asyncio.CancelledError:
            self.cancelled += 1
            raise
        if self.error:
            raise self.error
        if payload["task"] == "annotate":
            return {"translation": "full", "words": [], "expressions": []}
        exprs = [{"text": self.expression, "kind": "slang", "meaning": "m"}] if self.expression else []
        return {
            "lines": [
                {"id": x["id"], "translation": f"T:{x['text']}", "expressions": exprs}
                for x in payload["lines"]
                if x["text"] not in self.skip
            ]
        }


@pytest.fixture
def make(nlp):
    def build(llm, **kw):
        return Annotator(*nlp, llm, MemoryCache(), **kw)

    return build


def req(*texts, context=None):
    lines = [{"id": str(i), "text": t} for i, t in enumerate(texts)]
    return AnnotateLinesRequest(lines=lines, target_lang="en", context=context)


def translations(res):
    return [ln.translation for ln in res.lines]


async def settle():
    for _ in range(20):
        await asyncio.sleep(0)


@pytest.mark.parametrize(
    ("first", "again"),
    [
        (LINE, LINE + "。"),
        (LINE + "。", LINE),
        (LINE, LINE + " 。"),
        (LINE, LINE[:5] + " " + LINE[5:]),
        (LINE, LINE.replace("，", ",")),
        ("他说（好）！真的？", "他说(好)! 真的?".replace("! ", "!")),
        ("see  you   soon", "see you soon."),
    ],
)
async def test_same_line_written_differently_is_asked_once(make, first, again):
    llm = Model()
    a = make(llm)
    one = await a.annotate_lines(req(first))
    two = await a.annotate_lines(req(again))
    assert llm.calls == 1 and translations(two) == translations(one)
    assert llm.sent == [one.lines[0].text]  # only the key is folded


@pytest.mark.parametrize(
    ("first", "other"),
    [
        ("你来了？", "你来了。"),
        ("你来了！", "你来了。"),
        ("你来了？", "你来了"),
        ("好。。。", "好"),
        ("好...", "好"),
        ("好…", "好"),
        ("价格是100元", "价格是1000元"),
        ("价格是1,000元", "价格是1000元"),
        ("价格是1,000元", "价格是1，000元"),
        ("版本3.5", "版本35"),
        ("版本3.5", "版本3。5"),
        ("第1.", "第1"),
        ("Polish it", "polish it"),
        ("a part", "apart"),
        ("我 love 你", "我love你"),
    ],
)
async def test_lines_that_may_mean_something_else_stay_separate(make, first, other):
    llm = Model()
    a = make(llm)
    await a.annotate_lines(req(first))
    await a.annotate_lines(req(other))
    assert llm.calls == 2


@pytest.mark.parametrize(
    ("first", "expression", "again", "found"),
    [
        ("张三，李四来了啊", "张三，李四", "张三,李四来了啊", "张三,李四"),
        ("这个真是绝了啊", "绝了啊", "这个真是绝 了啊", "绝 了啊"),
        ("这个真是绝 了啊", "绝 了", "这个真是绝了啊", "绝了"),
        ("这个真是绝了。", "绝了。", "这个真是绝了", "绝了"),
    ],
)
async def test_cached_expression_points_into_the_new_writing(make, first, expression, again, found):
    llm = Model(expression=expression)
    a = make(llm)
    await a.annotate_lines(req(first))
    line = (await a.annotate_lines(req(again))).lines[0]
    assert llm.calls == 1 and line.text == again
    assert [e.text for e in line.expressions] == [found]


async def test_simultaneous_requests_share_one_call_whatever_their_context(make):
    llm = Model(hold=True)
    a = make(llm)
    one = asyncio.create_task(a.annotate_lines(req(LINE, context={"surrounding": "a"})))
    two = asyncio.create_task(a.annotate_lines(req(LINE + "。", "明天有大雨", context={"surrounding": "b"})))
    await settle()
    llm.release.set()
    r1, r2 = await asyncio.gather(one, two)
    assert llm.sent == [LINE, "明天有大雨"]
    assert translations(r2) == [r1.lines[0].translation, "T:明天有大雨"]
    assert a._flights == {}


@pytest.mark.parametrize("lines_per_call", [1, 10])
async def test_repeats_inside_one_request_are_asked_once(make, lines_per_call):
    llm = Model()
    res = await make(llm, lines_per_call=lines_per_call).annotate_lines(req(LINE, "好的", LINE + "。"))
    assert sorted(llm.sent) == sorted([LINE, "好的"])
    assert translations(res) == [f"T:{LINE}", "T:好的", f"T:{LINE}"]


async def test_waiters_get_their_answer_when_the_first_caller_is_cancelled(make):
    llm = Model(hold=True)
    a = make(llm)
    first = asyncio.create_task(a.annotate_lines(req(LINE)))
    await settle()
    second = asyncio.create_task(a.annotate_lines(req(LINE)))
    await settle()
    first.cancel()
    await settle()
    llm.release.set()
    assert translations(await second) == [f"T:{LINE}"]
    assert first.cancelled() and (llm.calls, llm.cancelled) == (1, 0)
    assert a._flights == {}


async def test_call_nobody_waits_for_is_cancelled_and_leaves_nothing(make):
    llm = Model(hold=True)
    a = make(llm)
    tasks = [asyncio.create_task(a.annotate_lines(req(LINE))) for _ in range(2)]
    await settle()
    for t in tasks:
        t.cancel()
    await asyncio.gather(*tasks, return_exceptions=True)
    await settle()
    assert llm.cancelled == 1 and a._flights == {}
    llm.release.set()
    assert translations(await a.annotate_lines(req(LINE))) == [f"T:{LINE}"]
    assert llm.calls == 2


@pytest.mark.parametrize("kw", [{"error": LLMError("deadline")}, {"skip": (LINE,)}])
async def test_failure_reaches_every_waiter_once_and_is_not_cached(make, kw):
    llm = Model(hold=True, **kw)
    a = make(llm)
    tasks = [asyncio.create_task(a.annotate_lines(req(LINE))) for _ in range(3)]
    await settle()
    llm.release.set()
    assert [translations(r) for r in await asyncio.gather(*tasks)] == [[""]] * 3
    assert llm.calls == 1 and a._flights == {}
    await a.annotate_lines(req(LINE))
    assert llm.calls == 2


async def test_unexpected_error_reaches_every_waiter_and_leaves_nothing(make):
    llm = Model(hold=True, error=RuntimeError("bug"))
    a = make(llm)
    tasks = [asyncio.create_task(a.annotate_lines(req(LINE))) for _ in range(2)]
    await settle()
    llm.release.set()
    res = await asyncio.gather(*tasks, return_exceptions=True)
    assert [type(r) for r in res] == [RuntimeError] * 2
    assert llm.calls == 1 and a._flights == {}


async def test_queued_chunk_does_not_hold_up_another_request(make):
    class FirstCallHangs(Model):
        async def complete_json(self, system, user):
            if not self.payloads:
                self.payloads.append(json.loads(user))
                await asyncio.Event().wait()
            return await super().complete_json(system, user)

    llm = FirstCallHangs()
    a = make(llm, lines_per_call=1, lines_concurrency=1)
    big = asyncio.create_task(a.annotate_lines(req("第一行", "第二行")))
    await settle()
    assert translations(await asyncio.wait_for(a.annotate_lines(req("第二行")), 1)) == ["T:第二行"]
    big.cancel()
    await asyncio.gather(big, return_exceptions=True)
    await settle()
    assert a._flights == {}


async def test_simultaneous_full_annotations_share_one_call(make):
    llm = Model(hold=True)
    a = make(llm)
    body = AnnotateRequest(text=LINE, target_lang="en", depth="full")
    tasks = [asyncio.create_task(a.annotate(body)) for _ in range(2)]
    await settle()
    tasks[0].cancel()
    await settle()
    llm.release.set()
    assert (await tasks[1]).translation == "full"
    assert llm.calls == 1 and a._flights == {}
    assert (await a.annotate(body)).cached and llm.calls == 1


async def test_hits_misses_and_shared_lines_are_counted_without_text(make):
    llm, metrics = Model(hold=True), Metrics()
    a = make(llm, metrics=metrics)
    tasks = [asyncio.create_task(a.annotate_lines(req(LINE, LINE))) for _ in range(2)]
    await settle()
    llm.release.set()
    await asyncio.gather(*tasks)
    await a.annotate_lines(req(LINE))

    def count(result):
        return metrics.counter("monet_translation_cache_total", depth="fast", result=result)

    assert (count("miss"), count("shared"), count("hit")) == (1, 3, 1)
    assert "monet_translation_cache_total" in metrics.render()
    assert "会议" not in metrics.render()
