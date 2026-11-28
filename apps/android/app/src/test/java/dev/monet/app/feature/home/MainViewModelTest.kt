package dev.monet.app.feature.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MainViewModelTest {
    @Test
    fun `back from each screen goes to its parent and home exits`() {
        assertNull(Screen.Home.parent())
        assertEquals(Screen.Home, Screen.Settings.parent())
        assertEquals(Screen.Home, Screen.Library.parent())
        assertEquals(Screen.Library, Screen.Reader("doc").parent())
    }

    @Test
    fun `navigation walks down and back up the stack`() {
        val vm = MainViewModel()
        vm.open(Screen.Library)
        vm.open(Screen.Reader("d1"))
        assertEquals(Screen.Reader("d1"), vm.screen.value)
        assertTrue(vm.back())
        assertEquals(Screen.Library, vm.screen.value)
        assertTrue(vm.back())
        assertEquals(Screen.Home, vm.screen.value)
        assertFalse(vm.back())
    }

    @Test
    fun `explain ignores blank text and keeps the latest otherwise`() {
        val vm = MainViewModel()
        vm.explain("   ")
        assertNull(vm.sheetText.value)
        vm.explain(" 你好 ")
        assertEquals("你好", vm.sheetText.value)
        vm.dismiss()
        assertNull(vm.sheetText.value)
    }

    @Test
    fun `notebook and review sit under home and notebook`() {
        assertEquals(Screen.Home, Screen.Notebook.parent())
        assertEquals(Screen.Notebook, Screen.Review.parent())
        val vm = MainViewModel()
        vm.open(Screen.Notebook)
        vm.open(Screen.Review)
        assertTrue(vm.back())
        assertEquals(Screen.Notebook, vm.screen.value)
        assertTrue(vm.back())
        assertEquals(Screen.Home, vm.screen.value)
    }

    @Test
    fun `a saved annotation opens the sheet with its stored data until dismissed or replaced`() {
        val a = kotlinx.coroutines.runBlocking {
            dev.monet.app.core.network.FakeMonetApi(latencyMs = 0).annotate(
                dev.monet.app.core.network.AnnotateRequest(text = "你好", targetLang = dev.monet.app.core.network.Lang.EN),
            )
        }
        val vm = MainViewModel()
        vm.explainSaved(a)
        assertEquals("你好", vm.sheetText.value)
        assertEquals(a, vm.sheetAnnotation.value)
        vm.explain("再见")
        assertNull(vm.sheetAnnotation.value)
        vm.explainSaved(a)
        vm.dismiss()
        assertNull(vm.sheetAnnotation.value)
        assertNull(vm.sheetText.value)
    }

    private fun annotation(text: String) = kotlinx.coroutines.runBlocking {
        dev.monet.app.core.network.FakeMonetApi(latencyMs = 0).annotate(
            dev.monet.app.core.network.AnnotateRequest(text = text, targetLang = dev.monet.app.core.network.Lang.EN),
        ).copy(translation = "ok $text")
    }

    @Test
    fun `a loaded result becomes the last result`() {
        val vm = MainViewModel()
        assertNull(vm.lastResult.value)
        val a = annotation("你好")
        vm.rememberResult(a)
        assertEquals(a, vm.lastResult.value)
    }

    @Test
    fun `opening a saved annotation does not change the last result`() {
        val vm = MainViewModel()
        val a = annotation("你好")
        vm.rememberResult(a)
        vm.explainSaved(annotation("再见"))
        assertEquals(a, vm.lastResult.value)
    }

    @Test
    fun `a new explain request or dismiss keeps the last result`() {
        val vm = MainViewModel()
        val a = annotation("你好")
        vm.rememberResult(a)
        vm.explain("new text")
        assertEquals(a, vm.lastResult.value)
        vm.dismiss()
        assertEquals(a, vm.lastResult.value)
    }

    @Test
    fun `a degraded result never replaces a good last result`() {
        val vm = MainViewModel()
        val good = annotation("你好")
        vm.rememberResult(good)
        vm.rememberResult(good.copy(translation = ""))
        assertEquals(good, vm.lastResult.value)
        val empty = MainViewModel()
        empty.rememberResult(good.copy(translation = "  "))
        assertNull(empty.lastResult.value)
    }

    @Test
    fun `a second result replaces the first`() {
        val vm = MainViewModel()
        val b = annotation("再见")
        vm.rememberResult(annotation("你好"))
        vm.rememberResult(b)
        assertEquals(b, vm.lastResult.value)
    }

    @Test
    fun `reopening the last result shows it without a fetch`() {
        val vm = MainViewModel()
        val a = annotation("你好")
        vm.rememberResult(a)
        vm.openLastResult()
        assertEquals(a, vm.sheetAnnotation.value)
        assertEquals("你好", vm.sheetText.value)
        assertEquals(a, vm.lastResult.value)
    }

    @Test
    fun `meaning falls back to the note when the translation is empty`() {
        val a = annotation("你好").copy(translation = " hello ")
        assertEquals("hello", lastResultMeaning(a))
        assertEquals("offline", lastResultMeaning(a.copy(translation = " ", note = "offline")))
        assertEquals("", lastResultMeaning(a.copy(translation = "", note = null)))
    }

    @Test
    fun `clearing the last result forgets it`() {
        val vm = MainViewModel()
        vm.rememberResult(annotation("你好"))
        vm.clearLastResult()
        assertNull(vm.lastResult.value)
    }

    @Test
    fun `initial signed out state does not clear the last result`() {
        val vm = MainViewModel()
        vm.rememberResult(annotation("你好"))
        vm.onAuthState(dev.monet.app.core.auth.AuthState.Loading)
        vm.onAuthState(dev.monet.app.core.auth.AuthState.SignedOut)
        assertEquals("你好", vm.lastResult.value?.text)
    }

    @Test
    fun `signing out clears and a replayed signed out state after recreation does not`() {
        val vm = MainViewModel()
        vm.onAuthState(dev.monet.app.core.auth.AuthState.SignedIn)
        vm.rememberResult(annotation("你好"))
        vm.onAuthState(dev.monet.app.core.auth.AuthState.SignedOut)
        assertNull(vm.lastResult.value)
        vm.rememberResult(annotation("再见"))
        vm.onAuthState(dev.monet.app.core.auth.AuthState.SignedOut)
        assertEquals("再见", vm.lastResult.value?.text)
    }

    @Test
    fun `a request started before sign-out cannot repopulate the last result`() {
        val vm = MainViewModel()
        val report = vm.resultReporter()
        vm.clearLastResult()
        report(annotation("你好"))
        assertNull(vm.lastResult.value)
        vm.resultReporter()(annotation("再见"))
        assertEquals("再见", vm.lastResult.value?.text)
    }
}
