package dev.monet.app.feature.settings

import dev.monet.app.R
import dev.monet.app.core.network.Lang
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PreviewSampleTest {
    @Test
    fun `the sample is translated into the target language from another one`() {
        assertEquals(R.string.settings_preview_es, previewSample(Lang.ES).translation)
        assertEquals(R.string.settings_preview_en, previewSample(Lang.EN).translation)
        assertEquals(R.string.settings_preview_zh, previewSample(Lang.ZH).translation)
        Lang.entries.forEach { assertNotEquals(previewSample(it).source, previewSample(it).translation) }
    }
}
