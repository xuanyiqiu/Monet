package dev.monet.app.core.data

import dev.monet.app.core.network.AnnotateRequest
import dev.monet.app.core.network.Annotation
import dev.monet.app.core.network.ApiException
import dev.monet.app.core.network.Depth
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.MonetApi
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
        synchronized(this@AnnotationCache) {
            temp.writeText(MonetJson.encodeToString(Annotation.serializer(), annotation))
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

    /**
     * Once per install: removes what versions up to 0.3.2 kept here for screen lines, which holds the
     * text read off the screen and is never read again. Their file names say nothing, but they were all
     * of fast depth, so every fast entry goes (a few from select mode with them) and full ones stay.
     * [done] marks that it has run; it lives outside [dir], which [clear] empties.
     */
    suspend fun removeLineEntries(done: File) = withContext(Dispatchers.IO) {
        if (done.exists()) return@withContext
        synchronized(this@AnnotationCache) {
            val removed = (dir.listFiles() ?: emptyArray()).filterNot(::isFullEntry).map { it.delete() || !it.exists() }
            count = null
            // Left unmarked if a file would not go, so the next start tries again.
            if (removed.all { it }) {
                done.parentFile?.mkdirs()
                done.createNewFile()
            }
        }
    }

    private fun isFullEntry(file: File): Boolean = file.name.endsWith(".json") &&
        runCatching { MonetJson.decodeFromString(Annotation.serializer(), file.readText()).depth == Depth.FULL }.getOrDefault(false)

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
 * Puts [cache] in front of [delegate] for `annotate`: a fresh entry answers without a request, and a
 * stale one still answers when the server cannot be reached or has no translation to give. Screen
 * lines are cached by [dev.monet.app.core.data.lines.LineIndex] instead.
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
}
