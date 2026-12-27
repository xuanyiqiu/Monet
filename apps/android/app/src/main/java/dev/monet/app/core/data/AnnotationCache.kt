package dev.monet.app.core.data

import dev.monet.app.core.network.AnnotateLinesRequest
import dev.monet.app.core.network.AnnotateLinesResponse
import dev.monet.app.core.network.AnnotateRequest
import dev.monet.app.core.network.Annotation
import dev.monet.app.core.network.ApiException
import dev.monet.app.core.network.Depth
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.LineAnnotation
import dev.monet.app.core.network.MonetApi
import dev.monet.app.core.network.SourceLang
import dev.monet.app.core.network.MonetJson
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * On-device tier of the annotation cache (ADR-006): one small JSON file per explained text, the
 * oldest dropped past [maxEntries]. A repeated text is instant and still works without a network.
 */
class AnnotationCache(
    private val dir: File,
    private val maxEntries: Int = 300,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Hit(val annotation: Annotation, val ageMs: Long)

    /** Files in [dir], counted once; only going over [maxEntries] lists them again. */
    private var count: Int? = null

    suspend fun get(text: String, target: Lang, depth: Depth): Hit? = withContext(Dispatchers.IO) {
        val file = fileFor(text, target, depth)
        if (!file.isFile) return@withContext null
        try {
            val annotation = MonetJson.decodeFromString(Annotation.serializer(), file.readText())
            Hit(annotation.copy(cached = true), (clock() - file.lastModified()).coerceAtLeast(0))
        } catch (e: Exception) {
            // A half-written or outdated entry is worthless; drop it rather than fail the lookup.
            file.delete()
            null
        }
    }

    /** Stores a complete annotation. One without a translation is a degraded answer and is not kept. */
    suspend fun put(text: String, annotation: Annotation) = withContext(Dispatchers.IO) {
        if (annotation.translation.isEmpty()) return@withContext
        dir.mkdirs()
        val file = fileFor(text, annotation.targetLang, annotation.depth)
        val temp = File(dir, file.name + ".tmp")
        temp.writeText(MonetJson.encodeToString(Annotation.serializer(), annotation))
        synchronized(this@AnnotationCache) {
            val counted = count ?: entries().size
            val added = !file.isFile
            if (!temp.renameTo(file)) {
                file.delete()
                temp.renameTo(file)
            }
            file.setLastModified(clock())
            count = if (added) counted + 1 else counted
            trim()
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        synchronized(this@AnnotationCache) {
            dir.listFiles()?.forEach { it.delete() }
            count = null
        }
    }

    private fun entries(): Array<File> = dir.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray()

    /** Drops a tenth at a time, so the writes that follow do not list the files again. */
    private fun trim() {
        if ((count ?: 0) <= maxEntries) return
        val files = entries()
        val keep = maxEntries - maxEntries / 10
        files.sortedBy { it.lastModified() }.take((files.size - keep).coerceAtLeast(0)).forEach { it.delete() }
        count = minOf(files.size, keep)
    }

    private fun fileFor(text: String, target: Lang, depth: Depth): File = File(dir, cacheKey(text, target, depth) + ".json")
}

/** Stable key for a text in one target language and depth. */
fun cacheKey(text: String, target: Lang, depth: Depth): String {
    val digest = MessageDigest.getInstance("SHA-256").digest("v1|${depth.name}|${target.name}|${text.trim()}".toByteArray())
    return digest.joinToString("") { "%02x".format(it) }.take(40)
}

/**
 * Puts [cache] in front of [delegate] for `annotate` and `annotateLines`: a fresh entry answers without a request, and
 * a stale one still answers when the server cannot be reached or has no translation to give.
 */
class CachingMonetApi(
    private val delegate: MonetApi,
    private val cache: AnnotationCache,
    private val freshForMs: Long = 7L * 24 * 60 * 60 * 1000,
) : MonetApi by delegate {

    override suspend fun annotate(request: AnnotateRequest): Annotation {
        val hit = cache.get(request.text, request.targetLang, request.depth)
        if (hit != null && hit.ageMs <= freshForMs) return hit.annotation
        val fresh = try {
            delegate.annotate(request)
        } catch (e: ApiException) {
            return hit?.annotation ?: throw e
        }
        if (fresh.translation.isEmpty()) return hit?.annotation ?: fresh
        cache.put(request.text, fresh)
        return fresh
    }

    /**
     * Per-line caching: lines with a fresh entry (fast depth, same target) are answered locally and
     * only the misses go to the server, in one request. The answer keeps the request's order and ids.
     */
    override suspend fun annotateLines(request: AnnotateLinesRequest): AnnotateLinesResponse {
        val target = request.targetLang
        val lines = request.lines
        val answers = arrayOfNulls<LineAnnotation>(lines.size)
        val stale = arrayOfNulls<LineAnnotation>(lines.size)
        lines.forEachIndexed { i, line ->
            val hit = cache.get(lineCacheText(request.sourceLang, line.text), target, Depth.FAST) ?: return@forEachIndexed
            val answer = hit.annotation.toLine(line.id, line.text)
            if (hit.ageMs <= freshForMs) answers[i] = answer else stale[i] = answer
        }
        val missing = lines.indices.filter { answers[it] == null }
        if (missing.isEmpty()) return AnnotateLinesResponse(target, answers.map { it!! })

        val fresh = try {
            delegate.annotateLines(request.copy(lines = missing.map { lines[it] }))
        } catch (e: ApiException) {
            // Offline: whatever stale entries we have beat nothing, but a line with neither is an error.
            if (missing.any { stale[it] == null }) throw e
            missing.forEach { answers[it] = stale[it] }
            return AnnotateLinesResponse(target, answers.map { it!! })
        }
        val byId = fresh.lines.associateBy { it.id }
        missing.forEach { i ->
            val line = lines[i]
            val got = byId[line.id]
            if (got != null && got.translation.isNotEmpty()) {
                cache.put(lineCacheText(request.sourceLang, line.text), got.toAnnotation(target))
                answers[i] = got
            } else {
                // No translation from the server: an old one is better than a gap.
                answers[i] = stale[i] ?: got
            }
        }
        return AnnotateLinesResponse(fresh.targetLang, answers.filterNotNull())
    }
}

/** Cache text for a line: the source language is part of the key, so a forced language never reuses an auto-detected answer. */
fun lineCacheText(source: SourceLang, text: String): String = "${source.name}|${normalizeLineText(text)}"

/** Whitespace-insensitive form of a line, so OCR spacing jitter shares one cache entry. */
fun normalizeLineText(text: String): String = text.trim().replace(Regex("\\s+"), " ")

private fun LineAnnotation.toAnnotation(target: Lang) = Annotation(
    id = id,
    text = text,
    sourceLang = sourceLang,
    targetLang = target,
    depth = Depth.FAST,
    translation = translation,
    tokens = tokens,
    expressions = expressions,
    note = null,
    cached = false,
)

private fun Annotation.toLine(id: String, text: String) = LineAnnotation(
    id = id,
    text = text,
    sourceLang = sourceLang,
    translation = translation,
    tokens = tokens,
    expressions = expressions,
)
