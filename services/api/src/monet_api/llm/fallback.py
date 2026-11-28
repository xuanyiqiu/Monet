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
    - Hedging: if the current attempt is still running after the depth's hedge threshold, the next *healthy*
      provider is started in parallel and whichever answers first wins (the other is cancelled). When no
      other healthy provider is left, one duplicate request goes to the best provider. At most
      `max_inflight` attempts run at once.
    - Deadline: an overall per-depth time limit; at the deadline in-flight attempts are cancelled and an
      LLMError is raised (callers degrade gracefully).
    """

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
        self._clock = clock
        self._cooldown: dict[str, float] = {}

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

    def _order(self, depth: str = "full") -> list[LLMProvider]:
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
        ready = [p for p in base if self._ready(p)]
        cooling = sorted((p for p in base if p not in ready), key=lambda p: self._cooldown[self.key(p)])
        return ready + cooling

    async def _attempt(self, provider: LLMProvider, system: str, user: str, depth: str) -> dict:
        started = time.perf_counter()
        outcome = "ok"
        try:
            return await provider.complete_json(system, user)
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
        loop = asyncio.get_running_loop()
        t_end = loop.time() + deadline_s if deadline_s is not None else None

        errors: list[str] = []
        owner: dict[asyncio.Task, LLMProvider] = {}
        pending: set[asyncio.Task] = set()
        todo = list(order)  # not launched yet, in preference order
        dup_left = 1
        last_launch = loop.time()

        def launch(provider: LLMProvider) -> None:
            nonlocal last_launch
            task = asyncio.create_task(self._attempt(provider, system, user, depth))
            owner[task] = provider
            pending.add(task)
            last_launch = loop.time()

        def hedge_target() -> tuple[LLMProvider, str] | None:
            """A healthy provider for a parallel attempt: next unused one, else one duplicate of the best."""
            if hedge_s is None or len(pending) >= self.max_inflight:
                return None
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
                        for task in pending:  # hung models: stop sending them traffic for a while
                            self._cool(owner[task], self.unhealthy_cooldown_s)
                            log.warning("provider %s deadline exceeded", owner[task].model)
                        errors.append(f"deadline of {deadline_s:g}s exceeded")
                        raise LLMError("all providers failed: " + " | ".join(e[:120] for e in errors))
                    target = hedge_target()
                    if target is None:
                        continue
                    provider, kind = target
                    slow = owner[next(iter(pending))].model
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
                        return task.result()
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
                    and len(pending) < self.max_inflight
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
