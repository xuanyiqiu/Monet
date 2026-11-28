package dev.monet.app.feature.lens

import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.SourceLang
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationStoreTest {
    private var now = 0L
    private val store = TranslationStore({ now })
    private val en = Lang.EN
    private val auto = SourceLang.AUTO

    @Test
    fun `ocr variants differing in spacing and punctuation share an entry`() {
        store.put("Hola, ¿cómo estás?", en, auto, ChipText.Text("Hi, how are you?"))
        assertEquals(ChipText.Text("Hi, how are you?"), store.get("Hola ¿cómo  estás", en, auto))
        assertEquals(ChipText.Text("Hi, how are you?"), store.get(" hola, ¿cómo estás? ", en, auto))
    }

    @Test
    fun `a blank translation is stored as a failure and retried after the throttle`() {
        store.put("你好", en, auto, ChipText.Text(""))
        assertEquals(ChipText.Unavailable(null), store.get("你好", en, auto))
        assertFalse(store.needsRequest("你好", en, auto))
        now = 30_000
        assertTrue(store.needsRequest("你好", en, auto))
    }

    @Test
    fun `a different target language misses`() {
        store.put("你好世界", en, auto, ChipText.Text("Hello world"))
        assertNull(store.get("你好世界", Lang.ES, auto))
    }

    @Test
    fun `unavailable lines are retried at most once per 30 seconds`() {
        store.put("你好", en, auto, ChipText.Unavailable(null))
        assertFalse(store.needsRequest("你好", en, auto))
        now = 29_999
        assertFalse(store.needsRequest("你好", en, auto))
        now = 30_000
        assertTrue(store.needsRequest("你好", en, auto))
        store.put("你好", en, auto, ChipText.Unavailable(null))
        now = 40_000
        assertFalse(store.needsRequest("你好", en, auto))
    }

    @Test
    fun `loading and translated lines are not requested again, unknown ones are`() {
        store.put("a b", en, auto, ChipText.Loading)
        store.put("c d", en, auto, ChipText.Text("x"))
        assertFalse(store.needsRequest("a b", en, auto))
        assertFalse(store.needsRequest("c d", en, auto))
        assertTrue(store.needsRequest("e f", en, auto))
    }

    @Test
    fun `forget makes a line requestable at once`() {
        store.put("你好", en, auto, ChipText.Unavailable(null))
        store.forget("你好", en, auto)
        assertTrue(store.needsRequest("你好", en, auto))
    }
}
