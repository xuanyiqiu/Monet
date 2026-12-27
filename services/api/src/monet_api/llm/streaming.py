"""One streamed model call for a whole screen, answered line by line, with its own rules for hung calls.

The model writes `number|translation`, one line per input line, and, when word meanings are wanted, a `==`
row and then `number|word=meaning;...` rows, with `number+|expression|explanation` rows among them. The timers protect the translations; once those are over the
meanings have their own limit, and failing to get them is never retried. Routing (order, cool-downs, deadline) is
the fast chain's; what differs is that a stream shows it is alive long before it ends, so a second attempt
starts on silence rather than on total time.
"""

import asyncio
import logging
import re
import time
from collections.abc import AsyncIterator, Awaitable, Callable
from contextlib import aclosing
from dataclasses import dataclass

from monet_api.llm.base import (
    LLMError,
    LLMProvider,
    LLMRateLimited,
    LLMUnavailable,
    depth_scope,
    describe_error,
)
from monet_api.llm.fallback import FallbackProvider
from monet_api.llm.glosses import Explanation, is_meanings

log = logging.getLogger(__name__)

_ANSWER = re.compile(r"\s*(\d{1,6})\s*[|｜](.*)")
# the `+` keeps it from ever reading as a translation or as word meanings
_EXPLANATION = re.compile(r"\s*(\d{1,6})\s*\+\s*[|｜](.*)")
_SEPARATOR = re.compile(r"\s*[=＝]{2,}\s*$")


class LineParser:
    """`number|translation` lines out of text cut anywhere. Anything else (blank lines, code fences,
    chatter) is ignored, and a line counts only once it is complete.

    With `words` ({number: the words to explain}), the rows after `==` are word meanings, returned by
    `take_glosses`; so is any row before it that reads as the meanings of its line's words, in case the
    model leaves the `==` out. `only_glosses`: there are no translations. A `number+|` row explains an
    expression wherever it comes, and is returned with them as an `Explanation`."""

    def __init__(self, *, words: dict[int, list[str]] | None = None, only_glosses: bool = False) -> None:
        self._tail = ""
        self._words = words or {}
        self.translated = only_glosses  # the translations are over, what follows are meanings
        self._rows: list[tuple[int, str]] = []

    def feed(self, delta: str) -> list[tuple[int, str]]:
        *lines, self._tail = (self._tail + delta).split("\n")
        return [a for line in lines if (a := self._answer(line))]

    def flush(self) -> list[tuple[int, str]]:
        """The last line, which has no newline. Only for a stream that ended cleanly."""
        line, self._tail = self._tail, ""
        return [a] if (a := self._answer(line)) else []

    def take_glosses(self) -> list[tuple[int, str]]:
        rows, self._rows = self._rows, []
        return rows

    def _answer(self, line: str) -> tuple[int, str] | None:
        if self._words and _SEPARATOR.match(line):
            self.translated = True
            return None
        if self._words and (m := _EXPLANATION.match(line)):
            self._rows.append((int(m.group(1)), Explanation(m.group(2))))
            return None
        if not ((m := _ANSWER.match(line)) and (text := m.group(2).strip())):
            return None
        number = int(m.group(1))
        if self.translated or (number in self._words and is_meanings(text, self._words[number])):
            self._rows.append((number, text))
            return None
        return number, text


@dataclass(slots=True)
class Job:
    """What to ask for a set of line numbers: the streamed (system, user) prompt, and the JSON one for a
    provider that cannot stream."""

    stream: Callable[[list[int]], tuple[str, str]]
    whole: Callable[[list[int]], tuple[str, str]]


@dataclass(slots=True)
class Glosses:
    """The word meanings wanted from a run, along with its translations or, with no translation left to
    make, on their own."""

    words: dict[int, list[str]]  # by line number; empty for a line that only has expressions to explain
    deliver: Callable[[int, str], bool]  # a row; False: the line still wants some
    translated: Callable[[], None]  # no more translations will come from this run
    # a call ended normally: what these of its lines still lack, the model left out
    finished: Callable[[frozenset[int]], None]


@dataclass(eq=False, slots=True)
class _Attempt:
    provider: LLMProvider
    started: float
    heard: float  # last time it sent anything
    task: asyncio.Task | None = None
    delivered: int = 0
    asked: frozenset[int] = frozenset()


class LineStreamer:
    """Run a `Job` until every line is delivered or the deadline passes. A line is delivered once.

    - No line `first_line_s` after the start: a second attempt, on the same model if it is the first
      configured or has answered within the cool-down window, else on the next healthy one.
    - The first attempt to deliver a line wins; the others are cancelled.
    - Nothing at all for `stall_s` (from the winner, or from both attempts before any line): one more
      attempt for the missing lines, once.
    - An error (429, 5xx...) cools the model as usual and moves to the next one. With no other healthy model
      left, the same one is asked again for the missing lines, unless it answered 429; when it delivered
      nothing, only once.
    - Lines left out of an answer that ended cleanly are asked for once more, and then stay unanswered.
    - At most `max_calls` model calls per run.

    With word meanings wanted, an attempt whose translations are over goes on writing them, and none of
    the above touches it. Once every translation is delivered or given up, they get `gloss_s` more. An
    error then only loses them: no retry, and no cool-down unless it is a 429. With no translation to make,
    one call to one healthy model, or none.
    """

    def __init__(
        self,
        llm: LLMProvider,
        *,
        first_line_s: float = 1.2,
        stall_s: float = 2.0,
        deadline_s: float = 10.0,
        max_calls: int = 4,
        gloss_s: float = 12.0,
        on_hedge: Callable[[str], None] | None = None,
    ) -> None:
        self.llm = llm
        self.chain = llm if isinstance(llm, FallbackProvider) else None
        self.first_line_s = first_line_s
        self.stall_s = stall_s
        self.deadline_s = deadline_s
        self.max_calls = max_calls
        self.gloss_s = gloss_s
        self.on_hedge = on_hedge
        self._last_ok: dict[str, float] = {}

    # ---------------------------------------------------------------- routing

    def _order(self) -> list[LLMProvider]:
        return self.chain._order("fast") if self.chain else [self.llm]

    def _first_configured(self) -> LLMProvider:
        if not self.chain:
            return self.llm
        for name in self.chain.orders.get("fast", []):
            for p in self.chain.providers:
                if name in (p.model, FallbackProvider.key(p)):
                    return p
        return self.chain.providers[0]

    def _ready(self, p: LLMProvider) -> bool:
        return not self.chain or self.chain._ready(p)

    def _recent(self, p: LLMProvider) -> bool:
        window = self.chain.unhealthy_cooldown_s if self.chain else 30.0
        return time.monotonic() - self._last_ok.get(FallbackProvider.key(p), float("-inf")) <= window

    def _cool(self, p: LLMProvider, error: LLMError | None) -> None:
        if not self.chain:
            return
        if isinstance(error, LLMRateLimited):
            self.chain._cool(p, error.retry_after)
        elif isinstance(error, LLMUnavailable) or error is None:  # None: hung until the deadline
            self.chain._cool(p, self.chain.unhealthy_cooldown_s)

    def _repeat_or_next(self, p: LLMProvider, untried: list[LLMProvider]) -> tuple[LLMProvider, str] | None:
        if self._ready(p) and (p is self._first_configured() or self._recent(p)):
            return p, "duplicate"
        if other := next((q for q in untried if self._ready(q)), None):
            return other, "next"
        return (p, "duplicate") if self._ready(p) else None

    # ---------------------------------------------------------------- one attempt

    async def _text(self, p: LLMProvider, job: Job, wanted: list[int]) -> AsyncIterator[str]:
        if hasattr(p, "stream_text"):
            async with aclosing(p.stream_text(*job.stream(wanted))) as deltas:
                async for delta in deltas:
                    yield delta
            return
        out = await p.complete_json(*job.whole(wanted))  # everything at once
        for x in out.get("lines", []):
            if isinstance(x, dict) and isinstance(x.get("translation"), str):
                yield f"{x.get('id')}|{' '.join(x['translation'].split())}\n"

    async def _pump(
        self, a: _Attempt, job: Job, wanted: list[int], events: asyncio.Queue, parser: LineParser
    ) -> None:
        def put(lines: list[tuple[int, str]]) -> None:
            # `translated` goes with the event: the parser runs ahead of whoever reads the queue
            events.put_nowait((a, lines, parser.take_glosses(), parser.translated, False, None))

        error: LLMError | None = None
        try:
            async with aclosing(self._text(a.provider, job, wanted)) as deltas:
                async for delta in deltas:
                    put(parser.feed(delta))
            put(parser.flush())
        except LLMError as e:
            error = e
        except Exception as e:  # a provider bug must not leave the run waiting
            log.error("stream attempt failed: %s", describe_error(e))
            error = LLMError(type(e).__name__)
        events.put_nowait((a, [], [], parser.translated, True, error))

    def _log(self, a: _Attempt, wanted: int) -> None:
        """One line per attempt, however it ended, like the non-streamed ones."""
        elapsed = (time.monotonic() - a.started) * 1000
        outcome = "cancelled" if a.task.cancelled() else "ended"
        log.info(
            "llm stream %s/%s %s with %d of %d lines in %.0f ms",
            a.provider.name,
            a.provider.model,
            outcome,
            a.delivered,
            wanted,
            elapsed,
            extra={"llm_model": a.provider.model, "outcome": outcome, "duration_ms": round(elapsed, 1)},
        )

    # ---------------------------------------------------------------- the run

    async def run(
        self,
        job: Job,
        numbers: list[int],
        deliver: Callable[[int, str], Awaitable[None]],
        glosses: Glosses | None = None,
    ) -> None:
        missing = dict.fromkeys(numbers)  # ordered set
        unglossed = dict.fromkeys(glosses.words if glosses else ())
        order = self._order()
        untried = list(order)
        events: asyncio.Queue = asyncio.Queue()
        running: list[_Attempt] = []  # still translating
        glossing: list[_Attempt] = []  # translations over, writing word meanings
        calls = 0
        hedged = retried = got_line = False
        asked_again = repeated_in_vain = False
        deadline_s = self.deadline_s
        if self.chain:
            deadline_s = self.chain.deadline_by_depth.get("fast") or deadline_s

        def launch(p: LLMProvider) -> None:
            nonlocal calls
            calls += 1
            if p in untried:
                untried.remove(p)
            # the missing translations first, then lines that only lack meanings and nobody is writing
            covered = frozenset().union(*(b.asked for b in glossing))
            wanted = [*missing, *(n for n in unglossed if n not in missing and n not in covered)]
            parser = LineParser(words=glosses.words if glosses else None, only_glosses=not missing)
            now = time.monotonic()
            a = _Attempt(p, now, now, asked=frozenset(wanted))
            with depth_scope("stream"):  # the task keeps this context: output cap
                a.task = asyncio.create_task(self._pump(a, job, wanted, events, parser))
            a.task.add_done_callback(lambda _, a=a, count=len(missing): self._log(a, count))
            (running if missing else glossing).append(a)
            launched.append(a)

        def extra(target: tuple[LLMProvider, str] | None, why: str) -> None:
            if not target:
                return
            provider, kind = target
            log.info(
                "stream %s, also trying %s (%s)",
                why,
                provider.model,
                kind,
                extra={"llm_model": provider.model, "outcome": "hedge", "depth": "fast"},
            )
            if self.on_hedge:
                self.on_hedge(kind)
            launch(provider)

        def explain(rows: list[tuple[int, str]]) -> None:
            for n, row in rows:
                if n in unglossed and glosses.deliver(n, row):
                    del unglossed[n]

        def end_of_glosses(a: _Attempt, error: LLMError | None) -> None:
            glossing.remove(a)
            if isinstance(error, LLMRateLimited):
                self._cool(a.provider, error)
            if not error:
                glosses.finished(a.asked)
            else:
                log.warning(
                    "stream %s/%s lost word meanings: %s",
                    a.provider.name,
                    a.provider.model,
                    str(error)[:160],
                )

        launched: list[_Attempt] = []
        start = time.monotonic()
        if missing:
            launch(untried[0])
        elif unglossed and (
            p := next((q for q in order if self._ready(q) and hasattr(q, "stream_text")), None)
        ):
            launch(p)
        try:
            while missing and running:
                hedge_at = stall_at = float("inf")
                if calls < self.max_calls:
                    if not got_line and not hedged:
                        hedge_at = running[-1].started + self.first_line_s
                    elif not retried:
                        stall_at = max(a.heard for a in running) + self.stall_s
                end_at = start + deadline_s
                try:
                    a, lines, rows, translated, ended, error = await asyncio.wait_for(
                        events.get(), max(0.0, min(hedge_at, stall_at, end_at) - time.monotonic())
                    )
                except TimeoutError:
                    now = time.monotonic()
                    if now >= end_at:
                        log.warning("stream deadline of %gs exceeded", deadline_s)
                        for a in running:
                            hung = not a.delivered and now - a.started >= deadline_s / 2
                            if hung and not self._recent(a.provider):
                                self._cool(a.provider, None)
                        break
                    if now >= hedge_at:
                        hedged = True
                        extra(self._repeat_or_next(running[-1].provider, untried), "has no first line")
                    elif now >= stall_at:
                        retried = True
                        if got_line:
                            extra(self._repeat_or_next(running[-1].provider, untried), "stalled")
                        elif other := next((q for q in untried if self._ready(q)), None):
                            extra((other, "next"), "is still silent")
                    continue
                if a in glossing:  # asked again since for lines it left out
                    explain(rows)
                    if ended:
                        end_of_glosses(a, error)
                    continue
                if a not in running:
                    continue  # queued before it was cancelled
                a.heard = time.monotonic()
                for n, text in lines:
                    if n not in missing:
                        continue  # repeated, unknown, or already delivered
                    del missing[n]
                    got_line = True
                    a.delivered += 1
                    self._last_ok[FallbackProvider.key(a.provider)] = a.heard
                    for other_attempt in [b for b in running if b is not a]:
                        running.remove(other_attempt)
                        other_attempt.task.cancel()
                    await deliver(n, text)
                explain(rows)
                # it moved on to the meanings: for the translations it is as if it had ended
                moved_on = not ended and missing and translated
                if not ended and not moved_on:
                    continue
                running.remove(a)
                if moved_on:
                    glossing.append(a)
                if error is None:
                    if glosses and ended:
                        glosses.finished(a.asked)
                    if missing and not asked_again and not running and calls < self.max_calls:
                        asked_again = True
                        healthy = [q for q in order if self._ready(q)]
                        same = a.provider if a.provider in healthy else None
                        other = next((q for q in healthy if q is not a.provider), None)
                        # it answered something: ask it again; nothing at all: rather ask another
                        if target := (same or other) if a.delivered else (other or same):
                            launch(target)
                    continue
                self._cool(a.provider, error)
                log.warning("stream %s/%s failed: %s", a.provider.name, a.provider.model, str(error)[:160])
                if not missing or calls >= self.max_calls:
                    continue
                target = next((q for q in untried if self._ready(q)), None)
                if target is None and not running:
                    target = next((q for q in order if q is not a.provider and self._ready(q)), None)
                    # the one that just failed: again after progress, else once
                    again = a.delivered or not repeated_in_vain
                    if target is None and again and not isinstance(error, LLMRateLimited):
                        repeated_in_vain = repeated_in_vain or not a.delivered
                        target = a.provider
                    if target is None and untried:
                        target = untried[0]  # all cooling: never give up untried
                if target is not None:
                    launch(target)

            if not glosses:
                return
            for a in list(running):  # past the deadline with lines missing: give that one up
                running.remove(a)
                if missing:
                    a.task.cancel()
                else:
                    glossing.append(a)
            glosses.translated()
            end_at = time.monotonic() + self.gloss_s
            while unglossed and glossing:
                try:
                    a, _, rows, _, ended, error = await asyncio.wait_for(
                        events.get(), max(0.0, end_at - time.monotonic())
                    )
                except TimeoutError:
                    log.warning("stream gave up on word meanings after %gs", self.gloss_s)
                    return
                if a not in glossing:
                    continue
                explain(rows)
                if ended:
                    end_of_glosses(a, error)
        finally:
            tasks = [a.task for a in launched]
            for t in tasks:
                t.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
