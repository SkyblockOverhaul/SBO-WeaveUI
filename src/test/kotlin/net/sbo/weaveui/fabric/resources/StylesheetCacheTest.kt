package net.sbo.weaveui.fabric.resources

import net.sbo.weaveui.core.css.Origin
import net.sbo.weaveui.core.css.Stylesheet
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class StylesheetCacheTest {
    private var text: String? = "p { color: red }"
    private var reads = 0
    private val cache = StylesheetCache {
        reads++
        text
    }

    @Test
    fun repeatedOpensReadOncePerLocationAndOrigin() {
        val locations = listOf("a:config.css", "a:tracker.css", "b:config.css")
        fun open() = locations.map { checkNotNull(cache.load(it, Origin.AUTHOR, false)) }
        val first = open()
        repeat(10) { first.zip(open()).forEach { (a, b) -> assertSame(a, b) } }
        assertEquals(3, reads)
        assertNotSame(first.first(), cache.load(locations.first(), Origin.USER_AGENT, false))
        assertEquals(4, reads)
    }

    @Test
    fun reloadRechecksTextAndRetriesMissingResources() {
        fun load() = cache.load("a:test.css", Origin.AUTHOR, false)
        val original = checkNotNull(load())
        cache.invalidate()
        assertSame(original, load())
        cache.invalidate()
        text = null
        assertNull(load())
        text = "p { color: blue }"
        val updated = checkNotNull(load())
        assertNotSame(original, updated)
        assertSame(updated, load())
        assertEquals(4, reads)
    }

    @Test
    fun warmupCannotMaskPackOverrides() {
        val ua = Stylesheets.UA_LOCATION
        val bundled = checkNotNull(text)
        val sheet = Stylesheet.parse(bundled, ua, Origin.USER_AGENT)
        cache.primeUserAgent(bundled, sheet)
        fun load() = checkNotNull(cache.load(ua, Origin.USER_AGENT, false))
        assertSame(sheet, load())
        assertEquals(1, reads)
        cache.invalidate()
        cache.primeUserAgent(bundled, sheet)
        text = "p { color: blue }"
        val override = load()
        assertNotSame(sheet, override)
        cache.primeUserAgent(bundled, sheet)
        assertSame(override, load())
        assertEquals(2, reads)
    }

    @Test
    fun hotReloadSeesEditsWithoutInvalidation() {
        fun load() = checkNotNull(cache.load("a:test.css", Origin.AUTHOR, true))
        val original = load()
        assertSame(original, load())
        text = "p { color: blue }"
        assertNotSame(original, load())
        assertEquals(3, reads)
    }
}
