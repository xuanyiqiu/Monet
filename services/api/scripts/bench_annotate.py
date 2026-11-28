"""Latency bench for the annotate endpoints. Usage: python scripts/bench_annotate.py [base_url]

Sends fixed requests (3 full, 3 fast, 1 repeated full for a cache hit, 1 lines batch) with sentences made
unique per run (full-width digit suffix) so caches do not hide latency. Needs a running API.
"""

import statistics
import sys
import time

import httpx

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8000"
HEADERS = {"Authorization": "Bearer dev:bench"}
_FULLWIDTH = str.maketrans("0123456789", "０１２３４５６７８９")
RUN = str(int(time.time()) % 100000).translate(_FULLWIDTH)

SENTENCES = [
    "家人们谁懂啊，老板又在画大饼",
    "我直接蚌埠住了",
    "这个周末打算躺平，哪儿也不去",
    "他说话总是拐弯抹角，让人摸不着头脑",
    "今天的会议开得很顺利，大家都很满意",
    "这家店的奶茶真的绝绝子",
]
LINES = ["今天又内卷了", "我选择躺平", "老板在画大饼", "这个价格太离谱", "家人们谁懂啊", "下班后去吃火锅"]


def unique(i: int) -> str:
    return f"{SENTENCES[i]}（{RUN}{str(i).translate(_FULLWIDTH)}）"


def annotate(text: str, depth: str) -> dict:
    return {"path": "/v1/annotate", "json": {"text": text, "target_lang": "en", "depth": depth}}


def build() -> list[tuple[str, dict]]:
    reqs = [(f"full #{i + 1}", annotate(unique(i), "full")) for i in range(3)]
    reqs += [(f"fast #{i + 1}", annotate(unique(i + 3), "fast")) for i in range(3)]
    reqs.append(("full repeat (cache)", annotate(unique(0), "full")))
    lines = [{"id": str(i), "text": f"{t}（{RUN}）"} for i, t in enumerate(LINES)]
    reqs.append(("lines x6", {"path": "/v1/annotate/lines", "json": {"lines": lines, "target_lang": "en"}}))
    return reqs


def main() -> None:
    rows = []
    with httpx.Client(base_url=BASE, headers=HEADERS, timeout=60) as c:
        for name, req in build():
            t = time.perf_counter()
            try:
                status = c.post(req["path"], json=req["json"]).status_code
            except httpx.HTTPError as e:
                status = type(e).__name__
            rows.append((name, status, time.perf_counter() - t))
    print(f"{'request':<22}{'status':>8}{'seconds':>10}")
    for name, status, secs in rows:
        print(f"{name:<22}{status!s:>8}{secs:>10.2f}")
    times = [s for _, _, s in rows]
    print(f"p50 {statistics.median(times):.2f}s   max {max(times):.2f}s   n={len(times)}")


if __name__ == "__main__":
    main()
