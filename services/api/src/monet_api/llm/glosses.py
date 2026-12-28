"""Word meanings out of the model's `word=meaning;...` rows, kept with their words rather than their
positions, so that they can be fitted to whatever tokens a text has. And the explanations of expressions,
out of its `expression|explanation` rows."""

import re
from difflib import SequenceMatcher

from monet_api.nlp.text import fold

MAX_MEANING = 60
MAX_EXPLANATION = 160
_AFTER_EXPRESSION = re.compile(r"[|｜]|=>|→")
_PAIRS = re.compile(r"[;；]")
_EQUALS = re.compile(r"[=＝]")
_WRAPPING = " \t\r`*\"'“”‘’"


class Explanation(str):
    """A row explaining an expression, told apart from a row of word meanings."""


def same(word: str) -> str:
    """What two ways of writing a word or an expression have in common."""
    return fold(word)[0].lower()


def parse_row(row: str) -> list[tuple[str, str]]:
    """(word, meaning) pairs of one row. A piece with no `=` is the rest of a meaning that had a `;`."""
    pairs: list[list[str]] = []
    for piece in _PAIRS.split(row):
        parts = _EQUALS.split(piece, maxsplit=1)
        if len(parts) == 2:
            pairs.append([parts[0].strip(_WRAPPING), parts[1]])
        elif pairs and piece.strip():
            pairs[-1][1] += f";{piece}"
    return [(w, m) for w, raw in pairs if w and (m := raw.strip(_WRAPPING)[:MAX_MEANING].rstrip())]


def parse_explanation(row: str) -> tuple[str, str] | None:
    """(expression, explanation) of one row."""
    parts = _AFTER_EXPRESSION.split(row, maxsplit=1)
    if len(parts) != 2:
        return None
    expression, text = parts[0].strip(_WRAPPING), parts[1].strip(_WRAPPING)[:MAX_EXPLANATION].rstrip()
    return (expression, text) if expression and text else None


def fit(words: list[str], pairs: list) -> list[str | None]:
    """The meaning of each of `words`, or None. Both are matched by text and in order, so a word that is
    missing, extra or written otherwise costs its own meaning and moves no other."""
    out: list[str | None] = [None] * len(words)
    matcher = SequenceMatcher(None, [same(w) for w in words], [same(w) for w, _ in pairs], autojunk=False)
    for i, j, size in matcher.get_matching_blocks():
        for k in range(size):
            out[i + k] = pairs[j + k][1]
    return out


def is_meanings(row: str, words: list[str]) -> bool:
    """Whether a row is the meanings of a line with these words rather than a translation that has a `=`.
    A pair counts when it names one of the words and its meaning is not one of them too (`x = y` is text):
    most of the words, or two or more that are at least half of the pairs."""
    pairs = parse_row(row)
    own = {same(w) for w in words}
    found = sum(m is not None for m in fit(words, [(w, m) for w, m in pairs if same(m) not in own]))
    return found > 0 and (2 * found > len(words) or (found >= 2 and 2 * found >= len(pairs)))


def worth_keeping(meanings: list[str | None]) -> bool:
    """Enough of a line to be cached: at least half of its words."""
    return 2 * sum(m is not None for m in meanings) >= len(meanings) > 0
