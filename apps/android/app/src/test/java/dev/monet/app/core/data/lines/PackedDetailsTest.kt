package dev.monet.app.core.data.lines

import dev.monet.app.core.network.ExpressionKind
import dev.monet.app.core.network.FakeMonetApi
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.LineAnnotation
import dev.monet.app.core.network.MonetJson
import dev.monet.app.core.network.Token
import dev.monet.app.core.network.TokenKind
import dev.monet.app.feature.detail.UnderlineStyle
import dev.monet.app.feature.detail.underlineByToken
import dev.monet.app.feature.lens.expressionText
import dev.monet.app.feature.lens.showsGlosses
import dev.monet.app.feature.lens.showsWords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PackedDetailsTest {
    private fun line(sample: dev.monet.app.core.network.Annotation) =
        LineAnnotation("0", sample.text, sample.sourceLang, sample.translation, sample.tokens, sample.expressions)

    @Test
    fun `every sample comes back as it went in`() {
        FakeMonetApi.Samples.all.forEach { sample ->
            val details = PackedDetails.of(line(sample))!!.unpack()!!
            assertEquals(sample.sourceLang, details.lang)
            assertEquals(sample.tokens, details.tokens)
            assertEquals(
                sample.expressions.map { LineExpression(it.kind, it.text, it.meaning, it.tokenStart, it.tokenEnd) },
                details.expressions,
            )
        }
    }

    @Test
    fun `it is far smaller than the JSON it came from`() {
        val line = line(FakeMonetApi.Samples.chengyu)
        val packed = PackedDetails.of(line)!!.encoded.toByteArray().size
        val json = MonetJson.encodeToString(LineAnnotation.serializer(), line).toByteArray().size
        println("chengyu sample: packed $packed bytes, JSON $json bytes, stored row ${LineDisk.sizeOf(LineValue(line.translation, null, 0, PackedDetails.of(line)))}")
        assertTrue(packed * 2 < json)
    }

    @Test
    fun `no words, no details, and separators in a text are dropped`() {
        assertNull(PackedDetails.of(LineAnnotation("0", "t", Lang.ZH, "T", emptyList(), emptyList())))
        val odd = LineAnnotation("0", "a", Lang.EN, "T", listOf(Token("a\u001Fb\u001Ec\u001D", TokenKind.WORD)), emptyList())
        assertEquals("abc", PackedDetails.of(odd)!!.unpack()!!.tokens.single().text)
    }

    @Test
    fun `a string it did not write unpacks to nothing`() {
        assertNull(PackedDetails("").unpack())
        assertNull(PackedDetails("junk").unpack())
    }

    @Test
    fun `explanations are stored with their expressions and kept over a new answer`() {
        val line = line(FakeMonetApi.Samples.meme)
        val bare = PackedDetails.of(line.copy(tokens = line.tokens.map { it.copy(gloss = null) }))!!
        val told = bare.withGlosses(List(6) { "m" }, listOf("el mejor"))!!
        assertEquals("el mejor", told.unpack()!!.expressions.single().explanation)
        assertEquals("el mejor", bare.keepingGlosses(told).unpack()!!.expressions.single().explanation)
        // A count that does not match is left out; the word meanings still count.
        val off = bare.withGlosses(List(6) { "m" }, listOf("a", "b"))!!
        assertTrue(off.glossed)
        assertNull(off.unpack()!!.expressions.single().explanation)
    }

    @Test
    fun `the dictionary's text is only shown once no explanation is coming`() {
        val expression = LineExpression(ExpressionKind.MEME, "yyds", "greatest", 0, 1)
        assertNull(expressionText(expression, awaiting = true))
        assertEquals("greatest", expressionText(expression, awaiting = false))
        assertEquals("el mejor", expressionText(expression.copy(explanation = "el mejor"), awaiting = true))
    }

    @Test
    fun `words with no reading and no meaning are not listed`() {
        val bare = listOf(Token("hola", TokenKind.WORD))
        assertFalse(showsWords(hasReadings = false, bare, awaiting = false))
        assertTrue(showsWords(hasReadings = false, bare, awaiting = true))
        assertTrue(showsWords(hasReadings = true, bare, awaiting = false))
        assertTrue(showsWords(hasReadings = false, listOf(Token("hola", TokenKind.WORD, gloss = "hi")), awaiting = false))
    }

    @Test
    fun `room for meanings is kept only while they may come`() {
        val bare = PackedDetails.of(
            line(FakeMonetApi.Samples.meme).let { l -> l.copy(tokens = l.tokens.map { it.copy(gloss = null) }) },
        )!!
        assertTrue(showsGlosses(bare, awaiting = true))
        assertFalse(showsGlosses(bare, awaiting = false))
        assertTrue(showsGlosses(bare.withGlosses(List(6) { null })!!, awaiting = false))
    }

    @Test
    fun `expressions underline their tokens and never past the end`() {
        assertEquals(
            mapOf(1 to UnderlineStyle.SEAL_WAVY, 2 to UnderlineStyle.SEAL_WAVY),
            underlineByToken(3, listOf(Triple(1, 9, ExpressionKind.MEME))),
        )
    }
}
