"""Annotation pipeline: normalize → detect language → tokenize → pinyin → lexicon → LLM → merge.

Dictionary facts ground the model; the model confirms candidates in context, adds what the lexicons
missed and writes everything in the target language. If the model fails we still return tokens, pinyin
and dictionary hits (degraded mode) instead of an error.

A line is asked for once: answers are cached, and callers that want one that is already being translated
wait for that call instead of making another (see `_Flight`).
"""

import asyncio
import json
import logging
from collections.abc import Coroutine
from dataclasses import dataclass

from monet_api.cache import Cache, cache_key
from monet_api.llm.base import LLMError, LLMProvider, depth_scope
from monet_api.llm.prompts import PROMPT_VERSION, SYSTEM_FULL, SYSTEM_LINES, full_payload, lines_payload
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
    SourceLang,
    Token,
    TokenKind,
)

log = logging.getLogger(__name__)

DEGRADED_NOTE = {
    Lang.zh: "翻译服务暂时不可用，目前只显示词典结果。",
    Lang.es: "La traducción no está disponible ahora mismo; se muestran solo resultados del diccionario.",
    Lang.en: "Translation is temporarily unavailable; showing dictionary results only.",
}
_GLOSSED = (TokenKind.word, TokenKind.number)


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
    ) -> None:
        self.lines_per_call = lines_per_call
        self.lines_concurrency = max(1, lines_concurrency)
        self.lexicon = lexicon
        self.tokenizer = tokenizer
        self.llm = llm
        self.cache = cache
        self.metrics = metrics
        self._flights: dict[str, _Flight] = {}  # by cache key; empty when nothing is being translated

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

    def _count(self, depth: str, result: str, n: int = 1) -> None:
        if self.metrics and n:
            self.metrics.inc("monet_translation_cache_total", n, depth=depth, result=result)

    def _take_off(self, keys: list[str], call: Coroutine[None, None, dict[str, dict]]) -> _Flight:
        flight = _Flight(keys, asyncio.create_task(call))
        self._flights.update(dict.fromkeys(keys, flight))
        flight.task.add_done_callback(lambda _: self._land(flight))
        return flight

    def _land(self, flight: _Flight) -> None:
        for key in flight.keys:
            if self._flights.get(key) is flight:
                del self._flights[key]

    async def _wait(self, flights: list[_Flight]) -> dict[str, dict]:
        """Wait for calls, ours or not. Cancelling the caller cancels only those nobody else waits for."""
        for f in flights:
            f.waiters += 1
        try:
            await asyncio.wait([f.task for f in flights])  # does not cancel the tasks when cancelled
        finally:
            for f in flights:
                f.waiters -= 1
                if not f.waiters and not f.task.done():
                    self._land(f)  # first, so that nobody joins a call that is being cancelled
                    f.task.cancel()
        return {k: v for f in flights for k, v in f.task.result().items()}

    async def _ask_full(self, key: str, system: str, payload: str) -> dict[str, dict]:
        try:
            with depth_scope("full"):
                out = await self.llm.complete_json(system, payload)
        except LLMError as e:
            log.warning("llm failed: %s", e)
            return {}
        if isinstance(out.get("translation"), str):
            await self.cache.set(key, out)
        return {key: out}

    async def _call(self, key: str, system: str, payload: str) -> tuple[dict | None, bool]:
        """Returns (model output or None if failed, cached?)."""
        if (hit := await self.cache.get(key)) is not None:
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

        outs: list[dict | None] = list(await asyncio.gather(*(self.cache.get(k) for k in keys)))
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
            await asyncio.gather(*(self.cache.set(k, v) for k, v in good.items()))
            return good

        async def run_chunk(chunk: list[int]) -> None:
            queued = gate.locked()
            # held while waiting, and only now are the lines claimed: a queued chunk blocks nobody else
            async with gate:
                if queued:  # someone else may have translated these meanwhile
                    found = await asyncio.gather(*(self.cache.get(keys[i]) for i in chunk))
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
