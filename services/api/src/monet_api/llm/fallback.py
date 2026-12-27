import asyncio
import logging
import time
from collections.abc import Callable

from monet_api.llm.base import (
    LLMError,
    LLMProvider,
    LLMRateLimited,
    LLMTruncated,
    LLMUnavailable,
    current_depth,
)

log = logging.getLogger(__name__)


class FallbackProvider:
    """Try providers in priority order; the first success wins. `model` is the primary (used in cache keys).

    - Failover: an error moves on to the next provider immediately (no retry on the same model).
    - Order per depth: `orders` maps a depth ("fast"/"full") to a list of model names, so Lens lines can
      prefer the fastest model while the explain sheet keeps the best one first.
    - Cooldown / circuit breaker: a provider that reports a rate limit (429, for `retry_after`) or is
      overloaded or unreachable (5xx, timeout: `unhealthy_cooldown_s`) is skipped until its cool-down ends.
      When everything is cooling down, the one that recovers first is tried (we never fail untried).
    - Hedging: each time the depth's hedge threshold passes without an answer, one more attempt is started
      in parallel and whichever answers first wins (the others are cancelled). It goes to the next *healthy*
      provider; when none is left, to a duplicate on the best one. For depths in `same_model_first_by_depth`
      the first hedge is instead a duplicate on the model that is slow, when that looks like one hung
      request rather than a slow model: it is healthy, and it is either the first one configured for the
      depth or has answered within the last `unhealthy_cooldown_s`. A call sends at most one duplicate, and
      at most `max_inflight` attempts (per depth: `max_inflight_by_depth`) run at once.
    - Deadline: an overall per-depth time limit; at the deadline in-flight attempts are cancelled and an
      LLMError is raised (callers degrade gracefully).
    - Unanswered attempts: an attempt cancelled (by a winner or the deadline) after running for half the
      deadline counts against its model, once per call, unless that model answered something else since the
      attempt started. Two in a row with no success between cool the model down. At the deadline, one is
      enough if the model has no success within the last `unhealthy_cooldown_s`. Attempts cancelled sooner,
      or because the caller gave up, are not counted.
    """

    SLOW_AFTER_S = 5.0  # "unanswered" threshold for a depth without a deadline

    def __init__(
        self,
        providers: list[LLMProvider],
        hedge_after_s: float | None = 5.0,
        clock=time.monotonic,
        on_hedge: Callable[[str], None] | None = None,
        *,
        orders: dict[str, list[str]] | None = None,
        hedge_by_depth: dict[str, float | None] | None = None,
        deadline_by_depth: dict[str, float | None] | None = None,
        unhealthy_cooldown_s: float = 30.0,
        max_inflight: int = 2,
        max_inflight_by_depth: dict[str, int] | None = None,
        same_model_first_by_depth: dict[str, bool] | None = None,
    ) -> None:
        self.on_hedge = on_hedge  # called with "next" or "duplicate" whenever a hedge attempt starts
        self.providers = providers
        self.name = providers[0].name
        self.model = providers[0].model
        self.hedge_after_s = hedge_after_s
        self.orders = orders or {}
        self.hedge_by_depth = hedge_by_depth or {}
        self.deadline_by_depth = deadline_by_depth or {}
        self.unhealthy_cooldown_s = unhealthy_cooldown_s
        self.max_inflight = max_inflight
        self.max_inflight_by_depth = max_inflight_by_depth or {}
        self.same_model_first_by_depth = same_model_first_by_depth or {}
        self._clock = clock
        self._cooldown: dict[str, float] = {}
        self._last_ok: dict[str, float] = {}
        self._unanswered: dict[str, int] = {}  # in a row; reset by a success

    @staticmethod
    def key(p: LLMProvider) -> str:
        """Breaker / cool-down key: one per provider and model, so a vendor-wide outage cools only its entries."""
        return f"{p.name}/{p.model}"

    def _cool(self, p: LLMProvider, seconds: float) -> None:
        """Start a cool-down; never shorten one that is already running."""
        k = self.key(p)
        self._cooldown[k] = max(self._cooldown.get(k, 0.0), self._clock() + seconds)

    def _ready(self, p: LLMProvider) -> bool:
        return self._cooldown.get(self.key(p), 0) <= self._clock()

    def _note_success(self, p: LLMProvider) -> None:
        self._last_ok[self.key(p)] = self._clock()
        self._unanswered.pop(self.key(p), None)

    def _note_unanswered(
        self, attempts: list[tuple[LLMProvider, float]], deadline_s: float | None, *, timed_out: bool
    ) -> None:
        """Judge the (provider, start time) attempts of one call that are about to be cancelled."""
        now = self._clock()
        slow_after = deadline_s / 2 if deadline_s is not None else self.SLOW_AFTER_S
        judged: set[str] = set()
        for p, started in attempts:
            k = self.key(p)
            last_ok = self._last_ok.get(k, float("-inf"))
            if k in judged or now - started < slow_after or last_ok >= started:
                continue
            judged.add(k)
            self._unanswered[k] = self._unanswered.get(k, 0) + 1
            no_recent_success = now - last_ok > self.unhealthy_cooldown_s
            if self._unanswered[k] >= 2 or (timed_out and no_recent_success):
                self._cool(p, self.unhealthy_cooldown_s)
                log.warning(
                    "provider %s not answering, skipped for %.0fs",
                    k,
                    self.unhealthy_cooldown_s,
                )

    def _worth_repeating(self, p: LLMProvider, depth: str) -> bool:
        """Whether a slow attempt on `p` is likely one hung request, so that a duplicate on `p` pays off."""
        if not self._ready(p):
            return False
        last_ok = self._last_ok.get(self.key(p), float("-inf"))
        return p is self._configured(depth)[0] or self._clock() - last_ok <= self.unhealthy_cooldown_s

    def _configured(self, depth: str) -> list[LLMProvider]:
        """The depth's model order as configured, regardless of health."""
        base = self.providers
        if names := self.orders.get(depth):
            lookup: dict[str, LLMProvider] = {}
            for p in reversed(self.providers):  # first provider wins for a bare model name
                lookup[p.model] = p
            lookup.update({self.key(p): p for p in self.providers})  # "provider/model" is exact
            base = []
            for m in names:
                if (p := lookup.get(m)) is not None and p not in base:
                    base.append(p)
            base += [p for p in self.providers if p not in base]
        return base

    def _order(self, depth: str = "full") -> list[LLMProvider]:
        """The configured order with cooling models moved to the end, the first to recover leading them."""
        base = self._configured(depth)
        ready = [p for p in base if self._ready(p)]
        cooling = sorted((p for p in base if p not in ready), key=lambda p: self._cooldown[self.key(p)])
        return ready + cooling

    async def _attempt(self, provider: LLMProvider, system: str, user: str, depth: str) -> dict:
        started = time.perf_counter()
        outcome = "ok"
        try:
            result = await provider.complete_json(system, user)
            self._note_success(provider)
            return result
        except LLMRateLimited:
            outcome = "429"
            raise
        except LLMUnavailable as e:
            outcome = e.kind
            raise
        except LLMTruncated:
            outcome = "max_tokens"
            raise
        except LLMError:
            outcome = "error"
            raise
        except asyncio.CancelledError:
            outcome = "cancelled"
            raise
        finally:
            log.info(
                "llm attempt %s/%s %s in %.0f ms",
                provider.name,
                provider.model,
                outcome,
                (time.perf_counter() - started) * 1000,
                extra={
                    "llm_model": provider.model,
                    "outcome": outcome,
                    "duration_ms": round((time.perf_counter() - started) * 1000, 1),
                    "depth": depth,
                },
            )

    async def complete_json(self, system: str, user: str) -> dict:
        depth = current_depth()
        order = self._order(depth)
        hedge_s = self.hedge_by_depth.get(depth, self.hedge_after_s)
        deadline_s = self.deadline_by_depth.get(depth)
        max_inflight = self.max_inflight_by_depth.get(depth, self.max_inflight)
        same_first = self.same_model_first_by_depth.get(depth, False)
        loop = asyncio.get_running_loop()
        t_end = loop.time() + deadline_s if deadline_s is not None else None

        errors: list[str] = []
        owner: dict[asyncio.Task, LLMProvider] = {}
        pending: set[asyncio.Task] = set()
        todo = list(order)  # not launched yet, in preference order
        dup_left = 1
        hedged = False
        started: dict[asyncio.Task, float] = {}  # in launch order
        last_launch = loop.time()

        def launch(provider: LLMProvider) -> None:
            nonlocal last_launch
            task = asyncio.create_task(self._attempt(provider, system, user, depth))
            owner[task] = provider
            started[task] = self._clock()
            pending.add(task)
            last_launch = loop.time()

        def newest_pending() -> LLMProvider:
            return next(owner[t] for t in reversed(started) if t in pending)

        def unanswered() -> list[tuple[LLMProvider, float]]:
            return [(owner[t], started[t]) for t in started if t in pending and not t.done()]

        def hedge_target() -> tuple[LLMProvider, str] | None:
            """A healthy provider for a parallel attempt (see "Hedging" in the class docstring)."""
            if hedge_s is None or len(pending) >= max_inflight:
                return None
            if same_first and not hedged and dup_left > 0 and self._worth_repeating(newest_pending(), depth):
                return newest_pending(), "duplicate"
            for p in todo:
                if self._ready(p):
                    return p, "next"
            if dup_left > 0 and self._ready(order[0]):
                return order[0], "duplicate"
            return None

        def next_todo() -> LLMProvider:
            """First provider that is healthy right now; if all are cooling, the one recovering first."""
            for p in todo:
                if self._ready(p):
                    todo.remove(p)
                    return p
            p = min(todo, key=lambda q: self._cooldown.get(self.key(q), 0))
            todo.remove(p)
            return p

        launch(next_todo())
        try:
            while pending:
                target = hedge_target()
                waits = []
                if target is not None:
                    waits.append(last_launch + hedge_s - loop.time())
                if t_end is not None:
                    waits.append(t_end - loop.time())
                done, _ = await asyncio.wait(
                    pending,
                    timeout=max(0.0, min(waits)) if waits else None,
                    return_when=asyncio.FIRST_COMPLETED,
                )
                if not done:
                    if t_end is not None and loop.time() >= t_end:
                        for task in pending:
                            log.warning("provider %s deadline exceeded", owner[task].model)
                        self._note_unanswered(unanswered(), deadline_s, timed_out=True)
                        errors.append(f"deadline of {deadline_s:g}s exceeded")
                        raise LLMError("all providers failed: " + " | ".join(e[:120] for e in errors))
                    target = hedge_target()
                    if target is None:
                        continue
                    provider, kind = target
                    slow = newest_pending().model
                    hedged = True
                    log.info(
                        "hedging: %s is slow, also trying %s (%s)",
                        slow,
                        provider.model,
                        kind,
                        extra={"llm_model": provider.model, "outcome": "hedge", "depth": depth},
                    )
                    if kind == "next":
                        todo.remove(provider)
                    else:
                        dup_left -= 1
                    if self.on_hedge:
                        self.on_hedge(kind)
                    launch(provider)
                    continue
                for task in done:
                    pending.discard(task)
                    provider = owner[task]
                    try:
                        result = task.result()
                        self._note_unanswered(unanswered(), deadline_s, timed_out=False)
                        return result
                    except LLMRateLimited as e:
                        self._cool(provider, e.retry_after)
                        log.warning(
                            "provider %s/%s rate limited for %.0fs",
                            provider.name,
                            provider.model,
                            e.retry_after,
                        )
                        errors.append(str(e))
                    except LLMUnavailable as e:
                        self._cool(provider, self.unhealthy_cooldown_s)
                        log.warning(
                            "provider %s/%s unavailable (%s), skipped for %.0fs: %s",
                            provider.name,
                            provider.model,
                            e.kind,
                            self.unhealthy_cooldown_s,
                            str(e)[:160],
                        )
                        errors.append(str(e))
                    except LLMError as e:
                        log.warning(
                            "provider %s/%s failed, trying next: %s",
                            provider.name,
                            provider.model,
                            str(e)[:160],
                        )
                        errors.append(str(e))
                if not pending and todo:
                    launch(next_todo())
                elif (
                    todo
                    and len(pending) < max_inflight
                    and hedge_s is not None
                    and any(self._ready(p) for p in todo)
                ):
                    launch(next_todo())  # a hedged attempt failed: refill the free slot now
            raise LLMError("all providers failed: " + " | ".join(e[:120] for e in errors))
        finally:
            for task in pending:
                task.cancel()
            if pending:
                await asyncio.gather(*pending, return_exceptions=True)
