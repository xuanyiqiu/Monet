"""Annotation pipeline: normalize → detect language → tokenize → pinyin → lexicon → LLM → merge.

Dictionary facts ground the model; the model confirms candidates in context, adds what the lexicons
missed and writes everything in the target language. If the model fails we still return tokens, pinyin
and dictionary hits (degraded mode) instead of an error.

A line is asked for once: answers are cached, and callers that want one that is already being translated
wait for that call instead of making another (see `_Flight`).

`stream_lines` translates a whole screen in one streamed call and yields lines as they are ready. Its
answers have no model expressions, so they are cached and shared apart from `annotate_lines`; it reuses
that method's answers and calls, not the other way round.

It can also explain each line's words and expressions (`glosses`). Those are written by the same call after all the
translations, cached under a key of their own and shared line by line like the translations.
"""

import asyncio
import json
import logging
import secrets
import time
from collections.abc import AsyncGenerator, Coroutine
from dataclasses import dataclass

from monet_api.cache import Cache, cache_key
from monet_api.llm.base import LLMError, LLMProvider, depth_scope, describe_error
from monet_api.llm.glosses import Explanation, fit, parse_explanation, parse_row, same, worth_keeping
from monet_api.llm.prompts import (
    GLOSS_PROMPT_VERSION,
    PROMPT_VERSION,
    STREAM_PROMPT_VERSION,
    SYSTEM_EXPRESSIONS,
    SYSTEM_FULL,
    SYSTEM_GLOSS,
    SYSTEM_LINES,
    SYSTEM_STREAM,
    SYSTEM_STREAM_GLOSS,
    full_payload,
    lang_name,
    lines_payload,
    stream_payload,
    stream_payload_glosses,
)
from monet_api.llm.streaming import Glosses, Job, LineStreamer
from monet_api.nlp.langdetect import detect
from monet_api.nlp.lexicon import Lexicon, Match, is_quantity
from monet_api.nlp.phonetics import char_pinyin, join_range
from monet_api.nlp.text import fold, has_han, normalize
from monet_api.nlp.tokenize import Span, Tokenizer, split_at, token_range
from monet_api.observability import Metrics
from monet_api.schemas import (
    AnnotateLinesRequest,
    AnnotateLinesResponse,
    AnnotateRequest,
    Annotation,
    Depth,
    Expression,
    ExpressionKind,
    ExpressionSource,
    Lang,
    LineAnnotation,
    LineGlosses,
    SourceLang,
    Token,
    TokenKind,
)

log = logging.getLogger(__name__)
CACHE_TIMEOUT_S = 0.3  # past this a read counts as a miss and a write is dropped

DEGRADED_NOTE = {
    Lang.zh: "翻译服务暂时不可用，目前只显示词典结果。",
    Lang.es: "La traducción no está disponible ahora mismo; se muestran solo resultados del diccionario.",
    Lang.en: "Translation is temporarily unavailable; showing dictionary results only.",
}
_GLOSSED = (TokenKind.word, TokenKind.number)
# about 8 output tokens a word: more would not fit the output cap or the time the meanings get
MAX_GLOSSED_WORDS = 600
EXPRESSION_COST = 3  # an explanation, counted in words


class EmptyTextError(ValueError):
    pass


@dataclass(slots=True)
class Analysis:
    text: str
    lang: Lang
    spans: list[Span]
    matches: list[Match]
    marks: list[str | None]
    nums: list[str | None]


@dataclass(eq=False)
class _Flight:
    """A model call under way. It runs in its own task, so no single caller owns it: it is cancelled only
    when the last caller waiting for it gives up. The task returns {cache key: model output}; a key with
    no entry failed, for every caller alike."""

    keys: list[str]
    task: asyncio.Task[dict[str, dict]]
    waiters: int = 0


@dataclass(eq=False)
class _Session:
    """A streamed call under way, shared line by line: `lines` holds each translation ("" if it failed)
    as soon as it is known. `glosses` holds in the same way the {"words", "expressions"} pairs of the
    lines it explains (None if it got nothing). Cancelled, like a `_Flight`, when nobody waits for any of its
    lines."""

    lines: dict[str, asyncio.Future[str]]
    glosses: dict[str, asyncio.Future[dict | None]]
    task: asyncio.Task | None = None
    waiters: int = 0


@dataclass(slots=True)
class _Wanted:
    """What to explain of one line."""

    index: int
    cache_key: str
    words: list[str]
    expressions: list[str]


@dataclass(slots=True)
class _Item:
    start: int
    end: int
    kind: ExpressionKind
    meaning: str
    confidence: float
    source: ExpressionSource
    pinyin: str | None = None
    literal: str | None = None
    origin: str | None = None
    register: str | None = None
    equivalent: str | None = None


def _locate(text: str, term: str, loose: bool) -> tuple[int, int] | None:
    """Span of `term` in `text`, ignoring case. `loose` also ignores what `fold` does, so that an answer
    cached for one way of writing a line still points into another."""
    if (start := text.lower().find(term.lower())) >= 0:
        return start, start + len(term)
    if not loose:
        return None
    folded, pos = fold(text)
    needle = fold(term)[0].lower()
    if not needle or (start := folded.lower().find(needle)) < 0:
        return None
    return pos[start], pos[start + len(needle) - 1] + 1


def _str(v) -> str | None:
    return v.strip() if isinstance(v, str) and v.strip() else None


def _kind(v) -> ExpressionKind:
    try:
        return ExpressionKind(v)
    except ValueError:
        return ExpressionKind.other


def _conf(v, default: float) -> float:
    try:
        return max(0.0, min(1.0, float(v)))
    except (TypeError, ValueError):
        return default


class Annotator:
    def __init__(
        self,
        lexicon: Lexicon,
        tokenizer: Tokenizer,
        llm: LLMProvider,
        cache: Cache,
        lines_per_call: int = 10,
        lines_concurrency: int = 3,
        metrics: Metrics | None = None,
        streamer: LineStreamer | None = None,
    ) -> None:
        self.lines_per_call = lines_per_call
        self.lines_concurrency = max(1, lines_concurrency)
        self.lexicon = lexicon
        self.tokenizer = tokenizer
        self.llm = llm
        self.cache = cache
        self.metrics = metrics
        self._flights: dict[str, _Flight] = {}  # by cache key; empty when nothing is being translated
        self._sessions: dict[str, _Session] = {}  # the same for streamed lines
        self._gloss_sessions: dict[str, _Session] = {}  # and for their word meanings, by the same key
        self.streamer = streamer or LineStreamer(llm)
        self._writes: set[asyncio.Task] = set()  # cache writes under way; held so they are not collected

    # ---------------------------------------------------------------- analysis (deterministic)

    def analyze(self, text: str, lang: Lang) -> Analysis:
        spans = self.tokenizer.tokenize(text, lang)
        by_start = {s.start: s for s in spans}
        matches = [
            m
            for m in self.lexicon.find(text, lang)
            if not is_quantity(text, m.start, m.end)
            # single-character Chinese terms (卷, 润) only count when the segmenter isolates them
            if not (m.end - m.start == 1 and has_han(m.text))
            or (m.start in by_start and by_start[m.start].end == m.end)
        ]
        if has_han(text):
            marks, nums = char_pinyin(text, spans)
        else:
            marks = nums = [None] * len(text)
        return Analysis(text, lang, spans, matches, marks, nums)

    @staticmethod
    def _candidates(a: Analysis) -> list[dict]:
        return [{"text": m.text, **m.entry.facts()} for m in a.matches]

    # ---------------------------------------------------------------- LLM with cache

    async def _cached(self, key: str) -> dict | None:
        try:
            return await asyncio.wait_for(self.cache.get(key), CACHE_TIMEOUT_S)
        except Exception as e:  # the cache must never hold up or break a request
            log.warning("cache read failed: %s", type(e).__name__)
            return None

    def _store(self, key: str, value: dict) -> None:
        """Write without making anyone wait."""

        async def write() -> None:
            try:
                await asyncio.wait_for(self.cache.set(key, value), CACHE_TIMEOUT_S)
            except Exception as e:
                log.warning("cache write failed: %s", type(e).__name__)

        task = asyncio.create_task(write())
        self._writes.add(task)
        task.add_done_callback(self._writes.discard)

    def _count(self, depth: str, result: str, n: int = 1) -> None:
        if self.metrics and n:
            self.metrics.inc("monet_translation_cache_total", n, depth=depth, result=result)

    def _take_off(self, keys: list[str], call: Coroutine[None, None, dict[str, dict]]) -> _Flight:
        flight = _Flight(keys, asyncio.create_task(call))
        self._flights.update(dict.fromkeys(keys, flight))
        flight.task.add_done_callback(lambda _: self._land(flight))
        return flight

    def _land(self, flight: _Flight | _Session) -> None:
        if isinstance(flight, _Session):
            tables = [(self._sessions, flight.lines), (self._gloss_sessions, flight.glosses)]
        else:
            tables = [(self._flights, flight.keys)]
        for table, keys in tables:
            for key in keys:
                if table.get(key) is flight:
                    del table[key]

    def _release(self, flight: _Flight | _Session) -> None:
        """One waiter fewer; the last to leave cancels a call still running."""
        flight.waiters -= 1
        if not flight.waiters and not flight.task.done():
            self._land(flight)  # first, so that nobody joins a call that is being cancelled
            flight.task.cancel()

    async def _wait(self, flights: list[_Flight]) -> dict[str, dict]:
        """Wait for calls, ours or not. Cancelling the caller cancels only those nobody else waits for."""
        for f in flights:
            f.waiters += 1
        try:
            await asyncio.wait([f.task for f in flights])  # does not cancel the tasks when cancelled
        finally:
            for f in flights:
                self._release(f)
        return {k: v for f in flights for k, v in f.task.result().items()}

    async def _ask_full(self, key: str, system: str, payload: str) -> dict[str, dict]:
        try:
            with depth_scope("full"):
                out = await self.llm.complete_json(system, payload)
        except LLMError as e:
            log.warning("llm failed: %s", e)
            return {}
        if isinstance(out.get("translation"), str):
            self._store(key, out)
        return {key: out}

    async def _call(self, key: str, system: str, payload: str) -> tuple[dict | None, bool]:
        """Returns (model output or None if failed, cached?)."""
        if (hit := await self._cached(key)) is not None:
            self._count("full", "hit")
            return hit, True
        if flight := self._flights.get(key):
            self._count("full", "shared")
        else:
            self._count("full", "miss")
            flight = self._take_off([key], self._ask_full(key, system, payload))
        return (await self._wait([flight])).get(key), False

    # ---------------------------------------------------------------- merge

    def _build(
        self, a: Analysis, tgt: Lang, model_exprs: list, words: list, failed: bool, depth: Depth
    ) -> tuple[list[Token], list[Expression]]:
        model = [e for e in model_exprs if isinstance(e, dict) and _str(e.get("text"))]
        # fast answers are cached across ways of writing a line, so match them as loosely as the key does
        loose = depth == Depth.fast

        def comparable(s: str) -> str:
            return (fold(s)[0] if loose else s).lower()

        used: set[int] = set()
        items: list[_Item] = []

        for m in a.matches:
            low = comparable(m.text)
            mi = next(
                (
                    i
                    for i, e in enumerate(model)
                    if i not in used and (comparable(e["text"]) in low or low in comparable(e["text"]))
                ),
                None,
            )
            entry = m.entry
            base = _Item(
                m.start,
                m.end,
                entry.kind,
                entry.meaning,
                confidence=0.5 if entry.ambiguous else 0.85,
                source=ExpressionSource.dictionary,
                pinyin=entry.pinyin or join_range(a.marks, m.start, m.end),
                literal=entry.literal,
                origin=entry.origin,
                register=entry.register,
                equivalent=entry.equivalent.get(tgt.value),
            )
            if mi is not None:
                used.add(mi)
                e = model[mi]
                base.meaning = _str(e.get("meaning")) or base.meaning
                base.literal = _str(e.get("literal")) or base.literal
                base.origin = _str(e.get("origin")) or base.origin
                base.register = _str(e.get("register")) or base.register
                base.equivalent = _str(e.get("equivalent")) or base.equivalent
                base.confidence = max(_conf(e.get("confidence"), 0.8), 0.5 if entry.ambiguous else 0.9)
                base.source = ExpressionSource.both
            elif not failed and entry.ambiguous:
                continue  # the model looked at the context and rejected this reading
            items.append(base)

        for i, e in enumerate(model):
            if i in used:
                continue
            if (span := _locate(a.text, e["text"], loose)) is None:
                continue
            start, end = span
            if is_quantity(a.text, start, end):
                continue  # the model mistook a price/quantity for slang
            if any(not (end <= it.start or start >= it.end) for it in items):
                continue
            items.append(
                _Item(
                    start,
                    end,
                    _kind(e.get("kind")),
                    _str(e.get("meaning")) or "",
                    confidence=min(_conf(e.get("confidence"), 0.6), 0.85),
                    source=ExpressionSource.model,
                    pinyin=join_range(a.marks, start, end),
                    literal=_str(e.get("literal")),
                    origin=_str(e.get("origin")),
                    register=_str(e.get("register")),
                    equivalent=_str(e.get("equivalent")),
                )
            )

        spans = split_at(a.spans, [b for it in items for b in (it.start, it.end)])
        glosses = [w for w in words if isinstance(w, dict) and isinstance(w.get("text"), str)]
        j = 0
        tokens: list[Token] = []
        for s in spans:
            gloss = ipa = None
            if s.kind in _GLOSSED:
                for k in range(j, min(j + 3, len(glosses))):
                    if glosses[k]["text"] == s.text:
                        gloss, ipa = _str(glosses[k].get("gloss")), _str(glosses[k].get("ipa"))
                        j = k + 1
                        break
            tokens.append(
                Token(
                    text=s.text,
                    kind=s.kind,
                    pinyin=join_range(a.marks, s.start, s.end),
                    pinyin_numbered=join_range(a.nums, s.start, s.end),
                    gloss=gloss,
                    ipa=ipa,
                )
            )

        exprs = []
        for it in sorted(items, key=lambda it: it.start):
            ts, te = token_range(spans, it.start, it.end)
            full = depth == Depth.full
            exprs.append(
                Expression(
                    kind=it.kind,
                    text=a.text[it.start : it.end],
                    token_start=ts,
                    token_end=te,
                    pinyin=it.pinyin,
                    meaning=it.meaning,
                    confidence=round(it.confidence, 2),
                    source=it.source,
                    literal=it.literal if full else None,
                    origin=it.origin if full else None,
                    register=it.register if full else None,
                    equivalent=it.equivalent,
                )
            )
        return tokens, exprs

    # ---------------------------------------------------------------- streamed screen

    def _prepare(self, req: AnnotateLinesRequest) -> tuple[list[str], list[Lang], list[Analysis], list[str]]:
        """Texts, languages, analyses and fast cache keys of the request's lines."""
        tgt = req.target_lang
        texts = [normalize(line.text) or line.text for line in req.lines]
        if req.source_lang == SourceLang.auto:
            overall = detect(" ".join(texts))
            langs = [detect(t, fallback=overall) for t in texts]
        else:
            langs = [Lang(req.source_lang.value)] * len(texts)
        analyses = [self.analyze(t, lg) for t, lg in zip(texts, langs, strict=True)]
        keys = [
            cache_key(PROMPT_VERSION, self.llm.model, "fast", lg, tgt, fold(t)[0])
            for t, lg in zip(texts, langs, strict=True)
        ]
        return texts, langs, analyses, keys

    def _hint(self, a: Analysis) -> str | None:
        facts = [f"{m.text} = {m.entry.meaning[:80]}" for m in a.matches[:3]]
        return "; ".join(facts) or None

    def _to_explain(self, a: Analysis, tgt: Lang) -> tuple[list[str], list[str]]:
        """The words of a line that get a meaning (those of the tokens its `line` event carries; none if it
        is already in the target language) and the expressions the dictionaries explain in another one."""
        words = []
        if a.lang != tgt:
            tokens, _ = self._build(a, tgt, [], [], True, Depth.fast)
            words = [t.text for t in tokens if t.kind in _GLOSSED]
        foreign = {
            same(text): text
            for m in a.matches
            if m.entry.notes_lang != tgt.value and (text := " ".join(a.text[m.start : m.end].split()))
        }
        return words, list(foreign.values())

    def _start_session(
        self,
        req: AnnotateLinesRequest,
        todo: dict[str, int],
        explain: dict[str, _Wanted],
        texts: list[str],
        langs: list[Lang],
        analyses: list[Analysis],
    ) -> _Session:
        """One streamed call that translates `todo` ({stream key: index of a line with it}), in that order,
        and explains what `explain` asks ({stream key: of one such line})."""
        loop = asyncio.get_running_loop()
        session = _Session(
            {key: loop.create_future() for key in todo}, {key: loop.create_future() for key in explain}
        )
        indexes = dict(todo)
        for key, wanted in explain.items():
            indexes.setdefault(key, wanted.index)
        # numbers the text on screen cannot guess, so a line reading "3|..." cannot answer for another
        base = secrets.randbelow(800) + 100
        by_number = {base + n: (key, i) for n, (key, i) in enumerate(indexes.items())}
        tgt = req.target_lang.value
        ctx = req.context.model_dump(exclude_none=True) if req.context else None
        source = ", ".join(dict.fromkeys(lang_name(langs[i].value) for i in indexes.values()))

        def one_line(i: int) -> str:
            return " ".join(texts[i].split())

        def streamed(numbers: list[int]) -> tuple[str, str]:
            lines, words, expressions, translating = [], [], [], False
            for n in numbers:
                key, i = by_number[n]
                hint = self._hint(analyses[i])
                lines.append([n, one_line(i), hint] if hint else [n, one_line(i)])
                translating = translating or (key in todo and not session.lines[key].done())
                if key in explain and not session.glosses[key].done():
                    if explain[key].words:
                        words.append([n, explain[key].words])
                    if explain[key].expressions:
                        expressions.append([n, explain[key].expressions])
            payload = stream_payload(lines, source, tgt, ctx)
            if not (words or expressions):
                return SYSTEM_STREAM, payload
            system = SYSTEM_STREAM_GLOSS if translating else SYSTEM_GLOSS
            if expressions:
                system += SYSTEM_EXPRESSIONS
            return system, stream_payload_glosses(payload, words, expressions)

        def whole(numbers: list[int]) -> tuple[str, str]:
            lines = [
                {
                    "id": str(n),
                    "text": one_line(by_number[n][1]),
                    "candidates": self._candidates(analyses[by_number[n][1]]),
                }
                for n in numbers
            ]
            return SYSTEM_LINES, lines_payload(lines, langs[by_number[numbers[0]][1]].value, tgt, ctx)

        async def deliver(n: int, translation: str) -> None:
            key = by_number[n][0]
            session.lines[key].set_result(translation)
            self._store(key, {"translation": translation})

        meanings: dict[str, list[str | None]] = {}  # by key, as far as its rows have come
        explanations: dict[str, dict[str, str]] = {key: {} for key in explain}

        def found(key: str) -> dict | None:
            pairs = [
                [w, m]
                for w, m in zip(explain[key].words, meanings.get(key, []), strict=False)
                if m is not None
            ]
            texts_found = [list(x) for x in explanations[key].items()]
            return {"words": pairs, "expressions": texts_found} if pairs or texts_found else None

        def deliver_glosses(n: int, row: str) -> bool:
            key = by_number.get(n, (None, 0))[0]
            if key not in explain or session.glosses[key].done():
                return False
            wanted = explain[key]
            asked = {same(x) for x in wanted.expressions}
            if isinstance(row, Explanation):
                if (pair := parse_explanation(row)) and same(pair[0]) in asked:
                    explanations[key][same(pair[0])] = pair[1]
            else:
                fitted = fit(wanted.words, parse_row(row))
                if any(m is not None for m in fitted):
                    meanings[key] = fitted
            if (wanted.words and key not in meanings) or len(explanations[key]) < len(asked):
                # A line with a piece missing is sent only when the call ends: the piece may still come.
                return False
            session.glosses[key].set_result(found(key))
            keep(key)
            return True

        def keep(key: str) -> None:
            """Cache what there is, with what was asked: a piece still missing is not asked for again."""
            wanted, value = explain[key], found(key)
            if value and (not wanted.words or worth_keeping(meanings.get(key, []))):
                self._store(wanted.cache_key, value | {"asked": wanted.expressions})

        def finished(numbers: frozenset[int]) -> None:
            """Only after a normal end: of a call cut short, the rest was simply not written yet."""
            for n in numbers:
                key = by_number[n][0]
                if key in explain and not session.glosses[key].done():
                    keep(key)

        def translated() -> None:
            """Lines still missing are given up now, not when the word meanings are over."""
            for key, future in session.lines.items():
                if not future.done():
                    future.set_result("")
                    if self._sessions.get(key) is session:
                        del self._sessions[key]
                    if key in explain:  # no translation, no word meanings
                        lose(key)

        def lose(key: str) -> None:
            if not session.glosses[key].done():
                session.glosses[key].set_result(found(key))
            if self._gloss_sessions.get(key) is session:
                del self._gloss_sessions[key]

        def landed(task: asyncio.Task) -> None:
            if not task.cancelled() and (error := task.exception()):
                log.error("line stream failed: %s", describe_error(error))
            translated()
            for key in explain:
                lose(key)
            self._land(session)

        numbers = [n for n, (key, _) in by_number.items() if key in todo]
        glosses = None
        if explain:
            words = {n: explain[key].words for n, (key, _) in by_number.items() if key in explain}
            glosses = Glosses(words, deliver_glosses, translated, finished)
        session.task = asyncio.create_task(self.streamer.run(Job(streamed, whole), numbers, deliver, glosses))
        self._sessions.update(dict.fromkeys(todo, session))
        self._gloss_sessions.update(dict.fromkeys(explain, session))
        session.task.add_done_callback(landed)
        return session

    async def stream_lines(
        self, req: AnnotateLinesRequest
    ) -> AsyncGenerator[LineAnnotation | LineGlosses, None]:
        """Every input line once, as soon as its translation is known: cached ones first. With
        `req.glosses`, also the meanings of a translated line's words and expressions, some time after it."""
        started = time.perf_counter()
        tgt = req.target_lang
        texts, langs, analyses, fast_keys = self._prepare(req)

        def key_of(version: str, i: int) -> str:
            return cache_key(version, self.llm.model, langs[i], tgt, fold(texts[i])[0])

        keys = [key_of(STREAM_PROMPT_VERSION, i) for i in range(len(texts))]
        where: dict[str, list[int]] = {}  # stream key -> the lines that share it
        for i, key in enumerate(keys):
            where.setdefault(key, []).append(i)

        asked: dict[str, tuple[list[str], list[str]]] = {}  # stream key -> words and expressions to explain
        if req.glosses:
            for key, indexes in where.items():
                if any(to_explain := self._to_explain(analyses[indexes[0]], tgt)):
                    asked[key] = to_explain

        async def cached(key: str) -> str | None:
            fast, own = await asyncio.gather(self._cached(fast_keys[where[key][0]]), self._cached(key))
            hit = fast or own
            return (hit["translation"].strip() or None) if hit else None

        async def cached_glosses(key: str) -> dict | None:
            """Only if they still fit: the key ignores some differences between texts."""
            hit = await self._cached(key_of(GLOSS_PROMPT_VERSION, where[key][0]))
            words, expressions = asked[key]
            if not hit or (words and not worth_keeping(fit(words, hit["words"]))):
                return None
            covered = {same(x) for x in hit.get("asked", [])}
            return hit if all(same(x) in covered for x in expressions) else None

        found, found_glosses = await asyncio.gather(
            asyncio.gather(*(cached(k) for k in where)),
            asyncio.gather(*(cached_glosses(k) for k in asked)),
        )
        known = {k: t for k, t in zip(where, found, strict=True) if t is not None}
        explained = {k: g for k, g in zip(asked, found_glosses, strict=True) if g is not None}
        sent: set[int] = set()
        unexplained: set[int] = set()  # lines sent translated whose meanings are still to be sent

        def line(i: int, translation: str) -> LineAnnotation:
            tokens, exprs = self._build(analyses[i], tgt, [], [], True, Depth.fast)  # dictionaries only
            sent.add(i)
            if translation and keys[i] in asked:
                unexplained.add(i)
            elapsed = time.perf_counter() - started
            if self.metrics and len(sent) == 1:
                self.metrics.observe("monet_lines_stream_first_line_seconds", elapsed)
            if self.metrics and len(sent) == len(req.lines):
                self.metrics.observe("monet_lines_stream_last_line_seconds", elapsed)
            return LineAnnotation(
                id=req.lines[i].id,
                text=texts[i],
                source_lang=langs[i],
                translation=translation,
                tokens=tokens,
                expressions=exprs,
            )

        def due_glosses() -> list[LineGlosses]:
            out = []
            for i in sorted(unexplained):
                if keys[i] not in explained:
                    continue
                unexplained.discard(i)
                if not (value := explained[keys[i]]):
                    continue
                tokens, _ = self._build(analyses[i], tgt, [], [], True, Depth.fast)
                glossed = [t.text for t in tokens if t.kind in _GLOSSED]
                meanings = iter(fit(glossed, value["words"]))
                row = [next(meanings) if t.kind in _GLOSSED else None for t in tokens]
                told = dict(value["expressions"])
                matches = sorted(analyses[i].matches, key=lambda m: m.start)  # as the line's expressions
                exprs, news = [], any(row)
                for m in matches:
                    if m.entry.notes_lang == tgt.value:  # the dictionary already says it in this language
                        exprs.append(m.entry.meaning)
                    else:
                        exprs.append(told.get(same(" ".join(texts[i][m.start : m.end].split()))))
                        news = news or exprs[-1] is not None
                if news:
                    out.append(LineGlosses(id=req.lines[i].id, glosses=row, expressions=exprs))
            return out

        # No await from here to the waiter counts: claim every missing line or join whoever has it
        waiting: dict[asyncio.Future, list[tuple[str, str]]] = {}  # -> [(stream key, key in its result)]
        explaining: dict[asyncio.Future, str] = {}  # -> stream key
        joined: dict[_Flight | _Session, None] = {}
        todo: dict[str, int] = {}
        explain: dict[str, _Wanted] = {}
        budget = MAX_GLOSSED_WORDS
        for key, indexes in where.items():
            if key in asked and key not in explained:
                words, expressions = asked[key]
                cost = len(words) + EXPRESSION_COST * len(expressions)
                if session := self._gloss_sessions.get(key):
                    joined[session] = None
                    explaining[session.glosses[key]] = key
                elif cost <= budget:
                    budget -= cost
                    cache_at = key_of(GLOSS_PROMPT_VERSION, indexes[0])
                    explain[key] = _Wanted(indexes[0], cache_at, words, expressions)
            if key in known:
                continue
            fast_key = fast_keys[indexes[0]]
            if flight := self._flights.get(fast_key):  # annotate_lines is already asking for it
                joined[flight] = None
                waiting.setdefault(flight.task, []).append((key, fast_key))
            elif session := self._sessions.get(key):
                joined[session] = None
                waiting.setdefault(session.lines[key], []).append((key, key))
            else:
                todo[key] = indexes[0]
        self._count("stream", "hit", sum(len(where[k]) for k in known))
        self._count("stream", "miss", len(todo))
        self._count("stream", "shared", len(req.lines) - len(todo) - sum(len(where[k]) for k in known))
        if todo or explain:
            session = self._start_session(req, todo, explain, texts, langs, analyses)
            joined[session] = None
            for key in todo:
                waiting.setdefault(session.lines[key], []).append((key, key))
            for key in explain:
                explaining[session.glosses[key]] = key
        for f in joined:
            f.waiters += 1

        try:
            try:
                for key, translation in known.items():
                    for i in where[key]:
                        yield line(i, translation)
                for event in due_glosses():
                    yield event
                while True:
                    # nothing to wait for on lines that could not be translated
                    lost = {keys[i] for i in sent} - {keys[i] for i in unexplained}
                    explaining = {f: k for f, k in explaining.items() if k not in lost}
                    if not waiting and not explaining:
                        break
                    done, _ = await asyncio.wait([*waiting, *explaining], return_when=asyncio.FIRST_COMPLETED)
                    for future in [f for f in waiting if f in done]:  # in request order
                        for key, result_key in waiting.pop(future):
                            result = future.result()
                            if isinstance(result, dict):  # an annotate_lines call
                                result = result.get(result_key, {}).get("translation", "").strip()
                            for i in where[key]:
                                yield line(i, result)
                    for future in [f for f in explaining if f in done]:
                        explained[explaining.pop(future)] = future.result()
                    for event in due_glosses():
                        yield event
            except Exception as e:
                if not sent:
                    raise  # nothing on the wire yet: an ordinary error response
                log.error("line stream broke off: %s", describe_error(e))
                for i in range(len(req.lines)):
                    if i not in sent:
                        yield line(i, "")
        finally:
            for f in joined:
                self._release(f)

    # ---------------------------------------------------------------- public API

    async def annotate(self, req: AnnotateRequest) -> Annotation:
        text = normalize(req.text)
        if not text:
            raise EmptyTextError("text is empty after normalization")
        tgt = req.target_lang
        if req.depth == Depth.fast:
            lines = await self.annotate_lines(
                AnnotateLinesRequest(
                    lines=[{"id": "0", "text": text[:500]}],
                    source_lang=req.source_lang,
                    target_lang=tgt,
                    context=req.context,
                )
            )
            ln = lines.lines[0]
            key = cache_key(PROMPT_VERSION, self.llm.model, "fast", ln.source_lang, tgt, ln.text)
            return Annotation(
                id=key,
                text=ln.text,
                source_lang=ln.source_lang,
                target_lang=tgt,
                depth=Depth.fast,
                translation=ln.translation,
                tokens=ln.tokens,
                expressions=ln.expressions,
                note=None if ln.translation else DEGRADED_NOTE[tgt],
                cached=False,
            )

        lang = detect(text) if req.source_lang == SourceLang.auto else Lang(req.source_lang.value)
        a = self.analyze(text, lang)
        ctx = req.context.model_dump(exclude_none=True) if req.context else None
        key = cache_key(
            PROMPT_VERSION,
            self.llm.model,
            "full",
            lang,
            tgt,
            text,
            json.dumps(ctx or {}, sort_keys=True, ensure_ascii=False),
        )
        payload = full_payload(
            text,
            lang.value,
            tgt.value,
            [s.text for s in a.spans if s.kind in _GLOSSED],
            self._candidates(a),
            ctx,
        )
        out, cached = await self._call(key, SYSTEM_FULL, payload)
        failed = out is None or not isinstance(out.get("translation"), str)
        out = out or {}
        tokens, exprs = self._build(
            a, tgt, out.get("expressions") or [], out.get("words") or [], failed, Depth.full
        )
        return Annotation(
            id=key,
            text=text,
            source_lang=lang,
            target_lang=tgt,
            depth=Depth.full,
            translation="" if failed else out["translation"].strip(),
            tokens=tokens,
            expressions=exprs,
            note=DEGRADED_NOTE[tgt] if failed else _str(out.get("note")),
            cached=cached,
        )

    async def annotate_lines(
        self, req: AnnotateLinesRequest, chunk_size: int | None = None
    ) -> AnnotateLinesResponse:
        chunk_size = max(1, chunk_size or self.lines_per_call)
        tgt = req.target_lang
        texts, langs, analyses, keys = self._prepare(req)

        outs: list[dict | None] = list(await asyncio.gather(*(self._cached(k) for k in keys)))
        misses = [i for i, o in enumerate(outs) if o is None]
        self._count("fast", "hit", len(outs) - len(misses))
        first: dict[str, int] = {}  # one line stands for all that share its key
        for i in misses:
            first.setdefault(keys[i], i)
        self._count("fast", "shared", len(misses) - len(first))
        todo = list(first.values())
        ctx = req.context.model_dump(exclude_none=True) if req.context else {}
        chunks = [todo[c : c + chunk_size] for c in range(0, len(todo), chunk_size)]
        if len(chunks) > 1 and "surrounding" not in ctx:
            # a chunk only sees its own lines; give it the rest of the screen once (never twice)
            ctx["screen"] = "\n".join(texts)[:1200]
        gate = asyncio.Semaphore(self.lines_concurrency)
        answers: dict[str, dict] = {}

        async def ask(chunk: list[int]) -> dict[str, dict]:
            payload = lines_payload(
                [
                    {"id": str(i), "text": texts[i], "candidates": self._candidates(analyses[i])}
                    for i in chunk
                ],
                langs[chunk[0]].value,
                tgt.value,
                ctx,
            )
            try:
                with depth_scope("fast"):
                    out = await self.llm.complete_json(SYSTEM_LINES, payload)
            except LLMError as e:
                log.warning("llm failed for %d lines: %s", len(chunk), e)
                return {}
            by_id = {str(x.get("id")): x for x in out.get("lines", []) if isinstance(x, dict)}
            good = {}
            for i in chunk:
                got = by_id.get(str(i))
                if got and isinstance(got.get("translation"), str):
                    good[keys[i]] = got
            for k, v in good.items():
                self._store(k, v)
            return good

        async def run_chunk(chunk: list[int]) -> None:
            queued = gate.locked()
            # held while waiting, and only now are the lines claimed: a queued chunk blocks nobody else
            async with gate:
                if queued:  # someone else may have translated these meanwhile
                    found = await asyncio.gather(*(self._cached(keys[i]) for i in chunk))
                    hits = {keys[i]: o for i, o in zip(chunk, found, strict=True) if o is not None}
                    answers.update(hits)
                    self._count("fast", "hit", len(hits))
                    chunk = [i for i in chunk if keys[i] not in hits]
                mine = [i for i in chunk if keys[i] not in self._flights]
                flights = list(dict.fromkeys(self._flights[keys[i]] for i in chunk if i not in mine))
                self._count("fast", "shared", len(chunk) - len(mine))
                self._count("fast", "miss", len(mine))
                if mine:
                    flights.append(self._take_off([keys[i] for i in mine], ask(mine)))
                if flights:
                    answers.update(await self._wait(flights))

        await asyncio.gather(*(run_chunk(c) for c in chunks))
        for i in misses:
            outs[i] = answers.get(keys[i])

        result = []
        for i, line in enumerate(req.lines):
            o = outs[i]
            tokens, exprs = self._build(
                analyses[i], tgt, (o or {}).get("expressions") or [], [], o is None, Depth.fast
            )
            result.append(
                LineAnnotation(
                    id=line.id,
                    text=texts[i],
                    source_lang=langs[i],
                    translation=(o or {}).get("translation", "").strip(),
                    tokens=tokens,
                    expressions=exprs,
                )
            )
        return AnnotateLinesResponse(target_lang=tgt, lines=result)
