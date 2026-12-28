package dev.monet.app.core.data.lines

import dev.monet.app.core.network.ExpressionKind
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.LineAnnotation
import dev.monet.app.core.network.Token
import dev.monet.app.core.network.TokenKind

/** The word-by-word breakdown of a line, as the card draws it. */
data class LineDetails(
    val lang: Lang,
    val tokens: List<Token>,
    val expressions: List<LineExpression>,
)

/** What the card keeps of an expression; [tokenStart] and [tokenEnd] are as in the API. */
data class LineExpression(
    val kind: ExpressionKind,
    val text: String,
    val meaning: String,
    val tokenStart: Int,
    val tokenEnd: Int,
    /** What it means here in the target language; [meaning] is the dictionary's, in any language. */
    val explanation: String? = null,
)

/**
 * [LineDetails] as one string, which is how both tiers of [LineIndex] keep it: a fraction of the size
 * of the JSON or of the objects, and only unpacked when the card shows it.
 *
 * Layout: `version, glossed flag, language` GS `token RS token...` GS `expression RS expression...`,
 * fields split by US. A token is its kind's letter and text, then pinyin, numbered pinyin, IPA and
 * gloss, with the empty tail left off. An expression is kind, text, dictionary meaning, first and end
 * token and the explanation.
 */
data class PackedDetails(val encoded: String) {
    /** The meanings have arrived (some words may still have none). */
    val glossed: Boolean get() = encoded.getOrNull(1) == GLOSSED

    /** Null when the string is not one [of] wrote. */
    fun unpack(): LineDetails? = runCatching {
        val (head, words, found) = encoded.split(GROUP)
        require(head[0] == VERSION)
        LineDetails(
            lang = Lang.valueOf(head.substring(2)),
            tokens = words.records().map { record ->
                val fields = record.substring(1).split(FIELD)
                fun at(i: Int) = fields.getOrNull(i)?.ifEmpty { null }
                Token(fields[0], KINDS.getValue(record[0]), at(1), at(2), at(3), at(4))
            },
            expressions = found.records().map { record ->
                val f = record.split(FIELD)
                LineExpression(ExpressionKind.valueOf(f[0]), f[1], f[2], f[3].toInt(), f[4].toInt(), f.getOrNull(5)?.ifEmpty { null })
            },
        )
    }.getOrNull()

    /**
     * The same with these meanings, one per token; null when they are not for these tokens.
     * [explanations] go one per expression and are left out when their number does not match.
     */
    fun withGlosses(glosses: List<String?>, explanations: List<String?> = emptyList()): PackedDetails? {
        val details = unpack() ?: return null
        if (glosses.size != details.tokens.size) return null
        val explained = if (explanations.size != details.expressions.size) {
            details.expressions
        } else {
            details.expressions.mapIndexed { i, e -> e.copy(explanation = explanations[i]) }
        }
        val tokens = details.tokens.mapIndexed { i, t -> t.copy(gloss = glosses[i]) }
        return pack(details.copy(tokens = tokens, expressions = explained), glossed = true)
    }

    /**
     * These details, for a line answered again: the meanings [old] had stay until new ones arrive,
     * provided the words are the same.
     */
    fun keepingGlosses(old: PackedDetails?): PackedDetails {
        if (glossed || old?.glossed != true) return this
        val mine = unpack() ?: return this
        val before = old.unpack() ?: return this
        if (mine.tokens.map { it.text } != before.tokens.map { it.text }) return this
        val sameExpressions = mine.expressions.map { it.text } == before.expressions.map { it.text }
        val explanations = if (sameExpressions) before.expressions.map { it.explanation } else emptyList()
        return withGlosses(before.tokens.map { it.gloss }, explanations) ?: this
    }

    companion object {
        private const val VERSION = '1'
        private const val GLOSSED = 'g'
        private const val GROUP = '\u001D'
        private const val RECORD = '\u001E'
        private const val FIELD = '\u001F'
        private val KINDS = mapOf(
            'w' to TokenKind.WORD,
            'p' to TokenKind.PUNCT,
            's' to TokenKind.SPACE,
            'n' to TokenKind.NUMBER,
            'y' to TokenKind.SYMBOL,
        )
        private val LETTERS = KINDS.entries.associate { it.value to it.key }

        /** Null when the answer has no words to break down. */
        fun of(line: LineAnnotation): PackedDetails? {
            if (line.tokens.isEmpty()) return null
            val expressions = line.expressions.map { LineExpression(it.kind, it.text, it.meaning, it.tokenStart, it.tokenEnd) }
            return pack(
                LineDetails(line.sourceLang, line.tokens, expressions),
                glossed = line.tokens.any { !it.gloss.isNullOrBlank() },
            )
        }

        private fun pack(details: LineDetails, glossed: Boolean): PackedDetails {
            val out = StringBuilder()
            out.append(VERSION).append(if (glossed) GLOSSED else '-').append(details.lang.name).append(GROUP)
            details.tokens.forEachIndexed { i, t ->
                if (i > 0) out.append(RECORD)
                val fields = listOf(t.text, t.pinyin, t.pinyinNumbered, t.ipa, t.gloss).map { clean(it) }
                out.append(LETTERS.getValue(t.kind))
                fields.subList(0, fields.indexOfLast { it.isNotEmpty() }.coerceAtLeast(0) + 1).joinTo(out, FIELD.toString())
            }
            out.append(GROUP)
            details.expressions.forEachIndexed { i, e ->
                if (i > 0) out.append(RECORD)
                listOf(e.kind.name, clean(e.text), clean(e.meaning), e.tokenStart, e.tokenEnd, clean(e.explanation))
                    .joinTo(out, FIELD.toString())
            }
            return PackedDetails(out.toString())
        }

        private fun clean(value: String?): String = value.orEmpty().filterNot { it == GROUP || it == RECORD || it == FIELD }

        private fun String.records(): List<String> = if (isEmpty()) emptyList() else split(RECORD)
    }
}
