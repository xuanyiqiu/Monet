package dev.monet.app.feature.lens.capture

private val SCHEME = Regex("""(?i)^\s*[a-z][a-z0-9+.-]*://\S+\s*$""")
private val WWW = Regex("""(?i)^\s*www\.[a-z0-9-]\S*\s*$""")
private val IP_PORT = Regex("""^\s*\d{1,3}(\.\d{1,3}){3}(:\d+)?(/\S*)?\s*$""")
private val DOMAIN = Regex("""(?i)^\s*[a-z0-9_-]+(\.[a-z0-9_-]+)*\.[a-z]{2,10}(:\d+)?(/\S*)?\s*$""")

/** Whole-line text that reads as a web address, not one embedded in prose (scheme, www., IP:port or a bare domain with a TLD, optionally with a path). */
fun looksLikeUrl(text: String): Boolean {
    val t = text.trim()
    if (t.isEmpty()) return false
    return SCHEME.matches(t) || WWW.matches(t) || IP_PORT.matches(t) || DOMAIN.matches(t)
}

/** Max length of an English label that still counts as toolbar chrome inside the top band. */
const val CHROME_MAX_CHARS = 40

fun containsCjk(text: String): Boolean = text.any { isCjk(it) }

/**
 * Whether [line] is browser or system chrome rather than page content: a line that is entirely a URL (anywhere on screen), or a short
 * non-CJK label lying entirely inside the top band ([topBandPx]: status bar plus app toolbar).
 * CJK text is never dropped for position alone, so a title near the top of a scrolled page stays.
 */
fun isChromeLine(line: ScreenLine, topBandPx: Int): Boolean {
    if (looksLikeUrl(line.text)) return true
    val text = line.text.trim()
    return line.bottom <= topBandPx && !containsCjk(text) && text.length <= CHROME_MAX_CHARS
}

fun dropChrome(lines: List<ScreenLine>, topBandPx: Int): List<ScreenLine> = lines.filterNot { isChromeLine(it, topBandPx) }
