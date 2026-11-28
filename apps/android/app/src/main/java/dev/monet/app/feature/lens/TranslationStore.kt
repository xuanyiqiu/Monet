package dev.monet.app.feature.lens

import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.SourceLang
import dev.monet.app.feature.lens.capture.matchKey

/** Translations of the lines read off the screen, kept for the life of the reading. */
class TranslationStore(
    private val clock: () -> Long,
    private val retryAfterMs: Long = RETRY_AFTER_MS,
    private val capacity: Int = 600,
) {
    private class Entry(val value: ChipText, val at: Long)

    private val entries = LinkedHashMap<String, Entry>()

    /** Same line up to case, spacing and punctuation (OCR jitter), in one language pair. */
    fun key(text: String, target: Lang, source: SourceLang): String = "${target.name}|${source.name}|${matchKey(text)}"

    fun get(text: String, target: Lang, source: SourceLang): ChipText? = entries[key(text, target, source)]?.value

    fun put(text: String, target: Lang, source: SourceLang, value: ChipText) {
        val k = key(text, target, source)
        entries.remove(k)
        // A blank translation is a degraded answer: it counts as a failure (and is retried after the throttle).
        val stored = if (value is ChipText.Text && value.value.isBlank()) ChipText.Unavailable(null) else value
        entries[k] = Entry(stored, clock())
        while (entries.size > capacity) entries.remove(entries.keys.first())
    }

    fun forget(text: String, target: Lang, source: SourceLang) {
        entries.remove(key(text, target, source))
    }

    /**
     * Whether [text] should go into the next request: it was never asked for, or it failed at least
     * [retryAfterMs] ago. Lines already loading or translated are left alone.
     */
    fun needsRequest(text: String, target: Lang, source: SourceLang): Boolean {
        val entry = entries[key(text, target, source)] ?: return true
        return entry.value is ChipText.Unavailable && clock() - entry.at >= retryAfterMs
    }

    companion object {
        const val RETRY_AFTER_MS = 30_000L
    }
}
