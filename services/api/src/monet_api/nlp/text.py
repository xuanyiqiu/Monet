import re
import unicodedata

_SPACES = re.compile(r"[ \t 　]+")


def normalize(text: str) -> str:
    """NFC, unify exotic spaces, trim. Newlines are kept (they carry layout in documents)."""
    text = unicodedata.normalize("NFC", text)
    text = _SPACES.sub(" ", text)
    return "\n".join(line.strip() for line in text.strip().splitlines())


def is_han(ch: str) -> bool:
    cp = ord(ch)
    return (
        0x4E00 <= cp <= 0x9FFF or 0x3400 <= cp <= 0x4DBF or 0xF900 <= cp <= 0xFAFF or 0x20000 <= cp <= 0x2FA1F
    )


def has_han(text: str) -> bool:
    return any(is_han(c) for c in text)


def is_punct(ch: str) -> bool:
    return unicodedata.category(ch).startswith("P")


_BLANK = " \t\u00a0\u3000"
# the same mark in its full-width and half-width forms
_HALF_WIDTH = str.maketrans("，．。｡：；！？（）", ",...:;!?()")
_IDEOGRAPHIC_STOPS = "。｡"
_STOPS = _IDEOGRAPHIC_STOPS + ".．"


def fold(text: str) -> tuple[str, list[int]]:
    """`text` without the differences that cannot change a translation, for comparing lines.

    Ignored: spaces between Chinese characters, repeated or outer spaces, the width of a punctuation
    mark and one trailing full stop. Kept: ？ ！ ellipses, digits, case, spaces next to anything that is
    not a Chinese character, and punctuation between digits. Also returns, for each character of the
    result, its index in `text`.
    """
    pos: list[int] = []
    gap: int | None = None  # first blank of the current run
    for i, ch in enumerate(text):
        if ch in _BLANK:
            gap = i if gap is None else gap
            continue
        if gap is not None and pos and not (is_han(text[pos[-1]]) and is_han(ch)):
            pos.append(gap)
        gap = None
        pos.append(i)

    if len(pos) > 1:
        last, before = text[pos[-1]], text[pos[-2]]
        # "。。。" and "..." are ellipses; "1." may be an ordinal
        if before not in _STOPS and (last in _IDEOGRAPHIC_STOPS or (last in _STOPS and not before.isdigit())):
            pos.pop()
            if len(pos) > 1 and text[pos[-1]] in _BLANK:
                pos.pop()

    out = []
    for n, i in enumerate(pos):
        ch = text[i]
        if ch in _BLANK:
            ch = " "
        elif not (0 < n < len(pos) - 1 and text[pos[n - 1]].isdigit() and text[pos[n + 1]].isdigit()):
            ch = ch.translate(_HALF_WIDTH)
        out.append(ch)
    return "".join(out), pos
