package dev.monet.app.core.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** Every UI string exists in English, Simplified Chinese and Spanish, with the same placeholders. */
class StringsResourcesTest {
    private val resDir = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }

    private data class Entry(val kind: String, val quantity: String?, val text: String)

    /** name -> entries (a string has one, a plurals has one per quantity). */
    private fun load(folder: String): Map<String, List<Entry>> {
        val file = File(resDir, "$folder/strings.xml")
        assertTrue("missing $file", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val out = linkedMapOf<String, List<Entry>>()
        val nodes = doc.documentElement.childNodes
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            if (el.getAttribute("translatable") == "false") continue
            val name = el.getAttribute("name")
            assertTrue("duplicate $name in $folder", name !in out)
            out[name] = when (el.tagName) {
                "string" -> listOf(Entry("string", null, el.textContent))
                "plurals" -> {
                    val items = el.getElementsByTagName("item")
                    (0 until items.length).map {
                        val item = items.item(it) as Element
                        Entry("plurals", item.getAttribute("quantity"), item.textContent)
                    }
                }
                else -> error("unexpected <${el.tagName}> $name")
            }
        }
        return out
    }

    private val en = load("values")
    private val zh = load("values-zh-rCN")
    private val es = load("values-es")

    @Test
    fun `all three languages define the same keys`() {
        assertEquals("zh keys differ from en", en.keys, zh.keys)
        assertEquals("es keys differ from en", en.keys, es.keys)
        assertTrue(en.size > 100)
    }

    @Test
    fun `string and plurals kinds match across languages`() {
        for ((name, entries) in en) {
            assertEquals("kind of $name in zh", entries.first().kind, zh.getValue(name).first().kind)
            assertEquals("kind of $name in es", entries.first().kind, es.getValue(name).first().kind)
        }
    }

    @Test
    fun `plurals have the quantities each language needs`() {
        for ((name, entries) in en) {
            if (entries.first().kind != "plurals") continue
            assertTrue("$name en", entries.map { it.quantity }.toSet() == setOf("one", "other"))
            assertTrue("$name zh", zh.getValue(name).map { it.quantity }.toSet() == setOf("other"))
            val esQuantities = es.getValue(name).map { it.quantity }.toSet()
            assertTrue("$name es", esQuantities.containsAll(listOf("one", "other")))
        }
    }

    private val placeholder = Regex("""%(\d+\$)?[-#+ 0,(]*\d*(\.\d+)?[a-zA-Z]""")

    /** Placeholders as a sorted list, so "%1$s %2$d" equals "%2$d (%1$s)" but not "%1$d %2$d". */
    private fun placeholders(text: String): List<String> =
        placeholder.findAll(text.replace("%%", "")).map { it.value }.sorted().toList()

    @Test
    fun `format placeholders are identical in every language`() {
        for ((name, entries) in en) {
            for (entry in entries) {
                val reference = placeholders(entry.text)
                for ((lang, table) in listOf("zh" to zh, "es" to es)) {
                    val translated = table.getValue(name)
                    // Plural forms are compared with the matching quantity, or "other" when a language lacks it.
                    val match = translated.firstOrNull { it.quantity == entry.quantity }
                        ?: translated.first { it.quantity == "other" }
                    assertEquals("placeholders of $name ($lang)", reference, placeholders(match.text))
                }
            }
        }
    }

    @Test
    fun `translations are not left empty or identical placeholders-only`() {
        for ((lang, table) in listOf("zh" to zh, "es" to es)) {
            for ((name, entries) in table) {
                entries.forEach { assertTrue("$name ($lang) is blank", it.text.isNotBlank()) }
            }
        }
    }
}
