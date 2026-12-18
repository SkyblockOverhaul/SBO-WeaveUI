package net.sbo.weaveui.fabric.resources

import net.minecraft.client.Minecraft
import net.minecraft.resources.Identifier
import net.sbo.weaveui.core.Log
import net.sbo.weaveui.core.Warmup
import net.sbo.weaveui.core.css.Origin
import net.sbo.weaveui.core.css.Stylesheet
import net.sbo.weaveui.fabric.WeaveUIHud
import net.sbo.weaveui.fabric.WeaveUIScreen
import java.util.Collections
import java.util.WeakHashMap

/** Loads `.css` files from resource packs / mod resources and keeps track of open screens for reloading. */
object Stylesheets {
    const val UA_LOCATION = "weaveui:css/ua.css"

    private val openScreens: MutableSet<WeaveUIScreen> = Collections.newSetFromMap(WeakHashMap())

    /** Mounted HUDs; weak, so a HUD dropped without [WeaveUIHud.unmount] doesn't stay alive. */
    private val huds: MutableSet<WeaveUIHud> = Collections.newSetFromMap(WeakHashMap())

    /** Reads `assets/<namespace>/<path>` for a location like `"mymod:ui/main.css"`. */
    fun readText(location: String): String? {
        HotReload.readOverride(location)?.let { return it }
        val id = Identifier.tryParse(location) ?: run {
            Log.warn("WeaveUI: invalid stylesheet location '$location' (expected 'modid:path/file.css')")
            return null
        }
        val resource = Minecraft.getInstance().resourceManager.getResource(id)
        if (resource.isEmpty) {
            Log.warn("WeaveUI: stylesheet '$location' not found (looked for assets/${id.namespace}/${id.path})")
            return null
        }
        return resource.get().open().use { it.readBytes().toString(Charsets.UTF_8) }
    }

    fun load(location: String, origin: Origin = Origin.AUTHOR): Stylesheet? {
        Warmup.await() // Never join the warm-up thread while holding the cache lock.
        return cache.load(location, origin, HotReload.enabled)
    }

    private val cache = StylesheetCache(::readText)

    internal fun primeUserAgent(text: String, sheet: Stylesheet) = cache.primeUserAgent(text, sheet)

    /** The user-agent stylesheet followed by the given author stylesheets. */
    fun loadAll(locations: List<String>): List<Stylesheet> = buildList {
        load(UA_LOCATION, Origin.USER_AGENT)?.let { add(it) }
        for (l in locations) load(l)?.let { add(it) }
    }

    fun watch(screen: WeaveUIScreen) {
        openScreens += screen
    }

    fun unwatch(screen: WeaveUIScreen) {
        openScreens -= screen
    }

    internal fun watch(hud: WeaveUIHud) {
        huds += hud
    }

    internal fun unwatch(hud: WeaveUIHud) {
        huds -= hud
    }

    internal fun invalidate() = cache.invalidate()

    /** Re-reads the stylesheets of every open WeaveUI screen and every mounted HUD. */
    fun reloadAll() {
        cache.invalidate()
        Log.resetOnce()
        openScreens.toList().forEach { it.applyStylesheets() }
        huds.toList().forEach { it.applyStylesheets() }
    }
}

/** Only a successful resource read can validate a sheet for the current pack generation. */
internal class StylesheetCache(private val read: (String) -> String?) {
    private data class Key(val location: String, val origin: Origin)
    private data class CachedSheet(val text: String, val sheet: Stylesheet, val generation: Long)

    private var generation = 0L
    private val entries = object : LinkedHashMap<Key, CachedSheet>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, CachedSheet>?) = size > 64
    }

    @Synchronized
    fun primeUserAgent(text: String, sheet: Stylesheet) {
        entries.putIfAbsent(Key(Stylesheets.UA_LOCATION, Origin.USER_AGENT), CachedSheet(text, sheet, -1))
    }

    @Synchronized
    fun invalidate() {
        generation++
    }

    @Synchronized
    fun load(location: String, origin: Origin, hotReload: Boolean): Stylesheet? {
        val key = Key(location, origin)
        val previous = entries[key]
        if (!hotReload && previous?.generation == generation) return previous.sheet

        val text = read(location) ?: return null
        val sheet = if (previous?.text == text) previous.sheet else Stylesheet.parse(text, location, origin)
        entries[key] = CachedSheet(text, sheet, generation)
        return sheet
    }
}
