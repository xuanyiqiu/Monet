package dev.monet.app.feature.lens.capture

private val SCHEME = Regex("""(?i)^\s*[a-z][a-z0-9+.-]*://\S+\s*$""")
private val WWW = Regex("""(?i)^\s*www\.[a-z0-9-]\S*\s*$""")
private val IP_PORT = Regex("""^\s*\d{1,3}(\.\d{1,3}){3}(:\d+)?(/\S*)?\s*$""")
private val DOMAIN = Regex("""(?i)^\s*[a-z0-9_-]+(\.[a-z0-9_-]+)*\.[a-z]{2,10}(:\d+)?(/\S*)?\s*$""")

private val LOCALHOST = Regex("""(?i)^localhost(:\d{1,5}(/\S*)?|/\S*)$""")

/** Labels a browser prints before the address. */
private val SECURITY_LABEL = Regex("""(?i)^\s*(not secure|不安全)\s+""")

/** Toolbar icons that OCR glues to the end of an address without a space. */
private const val TRAILING_ICONS = "+⋮︙⁝|·•☆★↻⟳×"

/**
 * Whole-line text that reads as a web address, not one embedded in prose (scheme, www., localhost, IP:port or a bare domain with a
 * TLD, optionally with a path). OCR reads the icons around an address bar as short extra tokens (a lock, "+", a tab count, "⋮");
 * up to those, the line must be the address and nothing else.
 */
fun looksLikeUrl(text: String): Boolean {
    val tokens = text.replace(SECURITY_LABEL, "").split(' ', '\t', '\n').filter { it.isNotEmpty() }
    val first = tokens.indexOfFirst { !isIconNoise(it) }
    val last = tokens.indexOfLast { !isIconNoise(it) }
    if (first < 0 || first != last) return false
    val address = tokens[first].trimStart { !it.isLetterOrDigit() }.trimEnd { it in TRAILING_ICONS }
    if (!SCHEME.matches(address) && !WWW.matches(address) && !IP_PORT.matches(address) && !LOCALHOST.matches(address) && !DOMAIN.matches(address)) {
        return false
    }
    // A lone Chinese character may be a misread icon, but also a word ("用 Node.js"): then only an unmistakable address counts.
    val besideCjk = tokens.any { token -> token.any { isCjk(it) && it.isLetter() } }
    return !besideCjk || '/' in address || ':' in address || address.startsWith("www.", ignoreCase = true)
}

/** A token short enough to be an icon read as text: symbols only, a single letter or digit, or a tab count. */
private fun isIconNoise(token: String): Boolean {
    val alphanumerics = token.count { it.isLetterOrDigit() }
    return alphanumerics == 0 || (alphanumerics == 1 && token.length <= 3) || (token.length <= 3 && token.all { it.isDigit() })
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
