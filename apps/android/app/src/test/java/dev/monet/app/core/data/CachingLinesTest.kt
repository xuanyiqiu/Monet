package dev.monet.app.core.data

import dev.monet.app.core.network.AnnotateLinesRequest
import dev.monet.app.core.network.AnnotateLinesResponse
import dev.monet.app.core.network.ApiException
import dev.monet.app.core.network.FakeMonetApi
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.LineAnnotation
import dev.monet.app.core.network.LineInput
import dev.monet.app.core.network.MonetApi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CachingLinesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val fake = FakeMonetApi(latencyMs = 0)
    private val sent = mutableListOf<List<String>>()
    private val counting = object : MonetApi by fake {
        override suspend fun annotateLines(request: AnnotateLinesRequest): AnnotateLinesResponse {
            sent += request.lines.map { it.id }
            return AnnotateLinesResponse(
                request.targetLang,
                request.lines.map { LineAnnotation(it.id, it.text, Lang.ZH, "T:" + it.text, emptyList(), emptyList()) },
            )
        }
    }

    private fun request(vararg lines: Pair<String, String>) = AnnotateLinesRequest(
        lines = lines.map { LineInput(it.first, it.second) },
        targetLang = Lang.EN,
    )

    @Test
    fun `only the misses are requested and the answer keeps order and ids`() = runBlocking {
        val api = CachingMonetApi(counting, AnnotationCache(tmp.root))
        api.annotateLines(request("a" to "你好吗", "b" to "今天天气不错"))
        sent.clear()

        val result = api.annotateLines(request("x1" to "我很好", "x2" to "你好吗", "x3" to "今天天气不错", "x4" to "再见"))

        assertEquals(listOf(listOf("x1", "x4")), sent)
        assertEquals(listOf("x1", "x2", "x3", "x4"), result.lines.map { it.id })
        assertEquals(listOf("我很好", "你好吗", "今天天气不错", "再见"), result.lines.map { it.text })
        assertTrue(result.lines.all { it.translation.isNotEmpty() })
    }

    @Test
    fun `a fully cached request sends nothing`() = runBlocking {
        val api = CachingMonetApi(counting, AnnotationCache(tmp.root))
        api.annotateLines(request("a" to "你好吗"))
        sent.clear()

        val result = api.annotateLines(request("z" to "你好吗"))

        assertTrue(sent.isEmpty())
        assertEquals(listOf("z"), result.lines.map { it.id })
    }

    @Test
    fun `whitespace differences hit the same entry`() = runBlocking {
        val api = CachingMonetApi(counting, AnnotationCache(tmp.root))
        api.annotateLines(request("a" to "Hola  como estas"))
        sent.clear()
        api.annotateLines(request("b" to " Hola como   estas "))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `offline without cached lines rethrows`() = runBlocking {
        val offline = object : MonetApi by fake {
            override suspend fun annotateLines(request: AnnotateLinesRequest): AnnotateLinesResponse =
                throw ApiException(problem = null)
        }
        val api = CachingMonetApi(offline, AnnotationCache(tmp.root))
        try {
            api.annotateLines(request("a" to "你好"))
            fail("expected ApiException")
        } catch (e: ApiException) {
            assertTrue(e.isOffline)
        }
    }

    @Test
    fun `a different source language is a different entry`() = runBlocking {
        val api = CachingMonetApi(counting, AnnotationCache(tmp.root))
        api.annotateLines(request("a" to "你好吗"))
        sent.clear()
        api.annotateLines(request("b" to "你好吗").copy(sourceLang = dev.monet.app.core.network.SourceLang.ZH))
        assertEquals(listOf(listOf("b")), sent)
    }
}
