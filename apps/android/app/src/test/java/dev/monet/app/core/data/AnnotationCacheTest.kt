package dev.monet.app.core.data

import dev.monet.app.core.network.AnnotateRequest
import dev.monet.app.core.network.Annotation
import dev.monet.app.core.network.ApiException
import dev.monet.app.core.network.Depth
import dev.monet.app.core.network.FakeMonetApi
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.MonetApi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AnnotationCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    private val sampleText = "他这样做简直是画蛇添足。"

    private val request = AnnotateRequest(text = sampleText, targetLang = Lang.EN, depth = Depth.FULL)

    private suspend fun sample(): Annotation = FakeMonetApi(latencyMs = 0).annotate(request)

    @Test
    fun `put then get returns the annotation marked cached`() = runBlocking {
        val cache = AnnotationCache(tmp.root)
        val annotation = sample()
        cache.put(sampleText, annotation)

        val hit = cache.get(sampleText, Lang.EN, Depth.FULL)

        assertNotNull(hit)
        assertEquals(annotation.translation, hit!!.annotation.translation)
        assertTrue(hit.annotation.cached)
        assertNull(cache.get(sampleText, Lang.ES, Depth.FULL))
    }

    @Test
    fun `annotation without translation is not stored`() = runBlocking {
        val cache = AnnotationCache(tmp.root)
        cache.put(sampleText, sample().copy(translation = ""))

        assertNull(cache.get(sampleText, Lang.EN, Depth.FULL))
    }

    @Test
    fun `oldest entry is evicted past maxEntries`() = runBlocking {
        var tick = 0
        val times = longArrayOf(1_000_000L, 2_000_000L, 3_000_000L)
        val cache = AnnotationCache(tmp.root, maxEntries = 2, clock = { times[tick++ % times.size] })
        val annotation = sample()

        cache.put("a", annotation)
        cache.put("b", annotation)
        cache.put("c", annotation)

        assertNull(cache.get("a", Lang.EN, Depth.FULL))
        assertNotNull(cache.get("b", Lang.EN, Depth.FULL))
        assertNotNull(cache.get("c", Lang.EN, Depth.FULL))
    }

    @Test
    fun `cache key ignores surrounding spaces but not target or depth`() {
        assertEquals(cacheKey(" abc ", Lang.ZH, Depth.FAST), cacheKey("abc", Lang.ZH, Depth.FAST))
        assertNotEquals(cacheKey("abc", Lang.ZH, Depth.FAST), cacheKey("abc", Lang.EN, Depth.FAST))
        assertNotEquals(cacheKey("abc", Lang.ZH, Depth.FAST), cacheKey("abc", Lang.ZH, Depth.FULL))
    }

    @Test
    fun `caching api answers a repeated request from the cache`() = runBlocking {
        var calls = 0
        val delegate = FakeMonetApi(latencyMs = 0)
        val counting = object : MonetApi by delegate {
            override suspend fun annotate(request: AnnotateRequest): Annotation {
                calls++
                return delegate.annotate(request)
            }
        }
        val api = CachingMonetApi(counting, AnnotationCache(tmp.root))

        val first = api.annotate(request)
        val second = api.annotate(request)

        assertEquals(1, calls)
        assertEquals(first.translation, second.translation)
        assertTrue(first.translation.isNotEmpty())
    }

    @Test
    fun `stale entry answers when the server goes offline`() = runBlocking {
        var now = 1_000_000L
        val cache = AnnotationCache(tmp.root, clock = { now })
        var calls = 0
        val failing = FakeMonetApi(latencyMs = 0)
        val delegate = object : MonetApi by failing {
            override suspend fun annotate(request: AnnotateRequest): Annotation {
                calls++
                if (calls > 1) throw ApiException(problem = null)
                return failing.annotate(request)
            }
        }
        val api = CachingMonetApi(delegate, cache, freshForMs = 500)

        val first = api.annotate(request)
        now += 10_000
        val second = api.annotate(request)

        assertEquals(first.translation, second.translation)
        assertTrue(second.translation.isNotEmpty())
    }

    @Test
    fun `offline delegate without a stored answer rethrows ApiException`() = runBlocking {
        val offline = object : MonetApi by FakeMonetApi(latencyMs = 0) {
            override suspend fun annotate(request: AnnotateRequest): Annotation =
                throw ApiException(problem = null)
        }
        val api = CachingMonetApi(offline, AnnotationCache(tmp.root))

        try {
            api.annotate(request)
            fail("expected ApiException")
        } catch (e: ApiException) {
            assertTrue(e.isOffline)
        }
    }

    /** A file as 0.3.2 wrote it, for a screen line (`fast`) or a full explanation. */
    private fun oldFile(text: String, depth: Depth, keyText: String = text): java.io.File {
        val wire = depth.name.lowercase()
        return java.io.File(tmp.root, "annotations/${cacheKey(keyText, Lang.EN, depth)}.json").apply {
            parentFile!!.mkdirs()
            writeText(
                """{"id":"u0","text":"$text","source_lang":"zh","target_lang":"en","depth":"$wire",""" +
                    """"translation":"T","tokens":[],"expressions":[],"cached":false}""",
            )
        }
    }

    @Test
    fun `line entries of 0_3_2 are removed once and full explanations kept`() = runBlocking {
        val line = oldFile("屏幕上的一行", Depth.FAST, keyText = "AUTO|屏幕上的一行")
        val full = oldFile("画蛇添足", Depth.FULL)
        val dir = line.parentFile!!
        val half = java.io.File(dir, "abc.json.tmp").apply { writeText("屏幕上的") }
        val done = java.io.File(tmp.root, "annotations.lines-removed")
        val cache = AnnotationCache(dir)

        cache.removeLineEntries(done)

        assertTrue(!line.exists() && !half.exists())
        assertNotNull(cache.get("画蛇添足", Lang.EN, Depth.FULL))
        assertTrue(full.exists() && done.exists())

        // What select mode stores from now on stays, also across a sign-out.
        cache.clear()
        val later = oldFile("新的", Depth.FAST)
        AnnotationCache(dir).removeLineEntries(done)
        assertTrue(later.exists())
    }

    @Test
    fun `a fresh install only marks the removal as done`() = runBlocking {
        val done = java.io.File(tmp.root, "annotations.lines-removed")
        AnnotationCache(java.io.File(tmp.root, "annotations")).removeLineEntries(done)
        assertTrue(done.exists())
    }

    @Test
    fun `going over the limit drops a tenth at once, counting files already there`() = runBlocking {
        var tick = 0L
        val annotation = sample()
        val before = AnnotationCache(tmp.root, maxEntries = 20, clock = { ++tick * 1_000 })
        repeat(15) { before.put("t$it", annotation) }
        val cache = AnnotationCache(tmp.root, maxEntries = 20, clock = { ++tick * 1_000 })
        repeat(6) { cache.put("u$it", annotation) }

        assertEquals(18, tmp.root.listFiles()!!.size)
        assertNull(cache.get("t2", Lang.EN, Depth.FULL))
        assertNotNull(cache.get("t3", Lang.EN, Depth.FULL))

        // Writing an entry again is not a new one.
        repeat(5) { cache.put("u5", annotation) }
        assertEquals(18, tmp.root.listFiles()!!.size)
    }
}
