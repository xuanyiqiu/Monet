package dev.monet.app.feature.lens.capture

import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.SourceLang

/*
 * Which units are worth starting on. On a page written in another script than the target language, a short label already
 * in the target's script is almost always interface (a toolbar, a popup, a tab) with nothing to translate.
 * Only Chinese and Latin can be told apart this way; English and Spanish are deliberately not guessed between.
 */

enum class Script { HAN, LATIN }

private val Lang.script: Script get() = if (this == Lang.ZH) Script.HAN else Script.LATIN

private val SourceLang.script: Script?
    get() = when (this) {
        SourceLang.AUTO -> null
        SourceLang.ZH -> Script.HAN
        SourceLang.EN, SourceLang.ES -> Script.LATIN
    }

/** How many times one script must outweigh the other before a page counts as written in it. */
private const val DOMINANCE = 2

/** A Latin unit this long, or a sentence of at least [SENTENCE_WORDS] words, is content. */
private const val CONTENT_WORDS = 10
private const val SENTENCE_WORDS = 4

/** The same for Chinese, counted in characters. */
private const val CONTENT_HAN = 20
private const val SENTENCE_HAN = 6

private const val SENTENCE_ENDS = ".!?。！？"
private const val CLOSERS = "\"'”’」』）)]"

private fun hanCount(text: String): Int = text.count { isCjk(it) && it.isLetter() }

/** Runs of non-CJK letters: one Latin word weighs about as much as one Chinese character. */
private fun latinWords(text: String): Int {
    var words = 0
    var inWord = false
    for (c in text) {
        val letter = c.isLetter() && !isCjk(c)
        if (letter && !inWord) words++
        inWord = letter
    }
    return words
}

/**
 * The script the page is written in, or null when unsure. An explicit [source] language wins, as long as the page has some
 * text in its script. Decide this once from as much of the page as is known; it can then be applied to parts of it.
 */
fun dominantScript(texts: List<String>, source: SourceLang): Script? {
    val han = texts.sumOf(::hanCount)
    val latin = texts.sumOf(::latinWords)
    source.script?.let { script -> return script.takeIf { (if (it == Script.HAN) han else latin) > 0 } }
    return when {
        han > DOMINANCE * latin -> Script.HAN
        latin > DOMINANCE * han -> Script.LATIN
        else -> null
    }
}

private fun isSentence(text: String): Boolean {
    val end = text.trimEnd { it.isWhitespace() || it in CLOSERS }
    // A trailing ellipsis is a truncated label ("Search or type…"), not the end of a sentence.
    return end.isNotEmpty() && end.last() in SENTENCE_ENDS && !end.endsWith("..")
}

/**
 * Whether [text] looks like interface on a page written in [page]: entirely in the script of [target] (mixed lines are never
 * interface), short, and not a sentence.
 */
fun isInterfaceText(text: String, page: Script?, target: Lang): Boolean {
    if (page == null || page == target.script) return false
    val han = hanCount(text)
    val words = latinWords(text)
    return when (target.script) {
        Script.LATIN -> han == 0 && words in 1 until CONTENT_WORDS && !(words >= SENTENCE_WORDS && isSentence(text))
        Script.HAN -> words == 0 && han in 1 until CONTENT_HAN && !(han >= SENTENCE_HAN && isSentence(text))
    }
}

/** Ids of the units the band should not start on; empty when that would leave nothing to start on. */
fun interfaceUnitIds(
    units: List<ReadingUnit>,
    target: Lang,
    source: SourceLang,
    page: Script? = dominantScript(units.map { it.text }, source),
): Set<String> {
    val ids = units.filter { isInterfaceText(it.text, page, target) }.map { it.id }.toSet()
    return if (ids.size == units.size) emptySet() else ids
}
