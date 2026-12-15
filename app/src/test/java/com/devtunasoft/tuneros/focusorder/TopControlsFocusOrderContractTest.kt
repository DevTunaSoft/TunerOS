package com.devtunasoft.tuneros.focusorder

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source-contract regression for the declared top-controls D-pad focus order
 * in MainActivity (task t_w2tvfocusord69924).
 *
 * Background (emulator-5554, API 35, origin/main a0b9883): with the sources
 * panel hidden, DPAD_DOWN from the focused "Show sources" button landed on
 * "Hide channels with no EPG", skipping the "Search channels" field that sits
 * directly between them in the layout. The same skip occurred from
 * "Load guide" (panel visible) into Hide. Search was reachable via DPAD_UP.
 * Focus-search geometry is not a contract, so the edges into and out of
 * Search are now declared explicitly with nextFocus* ids.
 *
 * This JVM contract test reads the committed source as text (same pattern as
 * the perm07 source contracts): no android.jar stubs, device state, media,
 * URLs or credentials. It fails if the declared order is removed or rewired.
 */
class TopControlsFocusOrderContractTest {

    private fun source(): String {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (true) {
            val marker = File(dir, "app/src/main/AndroidManifest.xml")
            if (marker.isFile) break
            dir = dir.parentFile ?: error("Cannot locate app module from ${System.getProperty("user.dir")}")
        }
        return File(dir, "app/src/main/java/com/devtunasoft/tuneros/MainActivity.kt").readText()
    }

    private fun compact(text: String): String = text.replace(Regex("\\s+"), " ")

    @Test
    fun `declared DOWN order sources to search to hide without EPG`() {
        val src = compact(source())
        // Views involved in the declared order must carry generated ids so
        // nextFocus* resolution works.
        assertTrue("sourcesButton id", src.contains("sourcesButton.id = View.generateViewId()"))
        assertTrue("search id", src.contains("search.id = View.generateViewId()"))
        assertTrue("hideNoGuide id", src.contains("hideNoGuide.id = View.generateViewId()"))
        assertTrue("loadGuideButton id", src.contains("loadGuideButton.id = View.generateViewId()"))
        // Declared edges: DOWN sources -> search, DOWN search -> hide,
        // DOWN loadGuide (final panel step) -> search, UP search -> sources.
        assertTrue("sources down to search", src.contains("sourcesButton.nextFocusDownId = search.id"))
        assertTrue("search down to hide", src.contains("search.nextFocusDownId = hideNoGuide.id"))
        assertTrue("load guide down to search", src.contains("loadGuideButton.nextFocusDownId = search.id"))
        assertTrue("search up to sources", src.contains("search.nextFocusUpId = sourcesButton.id"))
    }

    @Test
    fun `panel visibility keeps sources DOWN edge consistent`() {
        val src = compact(source())
        // setSourcesVisible must clear the direct sources->search edge while
        // the panel is visible (natural panel traversal applies instead) and
        // restore it while hidden, so DPAD_DOWN never bypasses the panel
        // fields nor skips Search when the panel is hidden.
        assertTrue(
            "setSourcesVisible corrects edge",
            src.contains("sourcesButton.nextFocusDownId = if (visible) View.NO_ID else search.id"),
        )
    }
}
